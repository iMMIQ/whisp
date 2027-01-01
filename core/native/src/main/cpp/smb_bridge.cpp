// SPDX-License-Identifier: LGPL-3.0-or-later
#include <ctype.h>
#include <fcntl.h>

#include "native_fs_bridge.hpp"

// clang-format off
#include <smb2/smb2.h>
#include <smb2/libsmb2.h>
// clang-format on

namespace {
whisp_fs::EntryClassCache g_smb_entry_cache;

struct SmbOps {
    using Ctx = smb2_context;
    using Fh = smb2fh;
    using Conn = whisp_fs::FsConnection<Ctx, Fh>;
    static constexpr const char *kOomMessage = "SMB buffer allocation failed";
    static constexpr bool kSkipIoOnBroken = true;

    static bool contains_ci(const char *haystack, const char *needle) {
        if (!haystack || !needle || !*needle)
            return false;
        const size_t nlen = strlen(needle);
        for (const char *p = haystack; *p; ++p) {
            size_t i = 0;
            while (i < nlen && p[i] &&
                   tolower(static_cast<unsigned char>(p[i])) ==
                       tolower(static_cast<unsigned char>(needle[i]))) {
                ++i;
            }
            if (i == nlen)
                return true;
        }
        return false;
    }

    static void fail(JNIEnv *env, int code, Ctx *ctx) {
        const char *err = ctx ? smb2_get_error(ctx) : nullptr;
        err = err ? err : "";
        const char *message = "SMB：连接或读取失败，请检查地址、账号、加密设置和网络";
        const bool explicit_perm_err = strstr(err, "STATUS_ACCESS_DENIED") ||
                                       strstr(err, "ACCESS_DENIED") ||
                                       contains_ci(err, "permission denied");
        if (strstr(err, "STATUS_LOGON_FAILURE") || strstr(err, "LOGON_FAILURE") ||
            strstr(err, "WRONG_PASSWORD"))
            message = "SMB：账号或密码不正确";
        else if (strstr(err, "Encryption required") || strstr(err, "no encryption"))
            message = "SMB：服务器不支持 SMB3 加密，请检查 NAS 配置或在来源设置中允许未加密共享";
        else if (code == -ETIMEDOUT || contains_ci(err, "timed out") || contains_ci(err, "timeout"))
            message = "SMB：连接超时，请检查 NAS 和网络";
        else if (code == -EACCES || explicit_perm_err ||
                 (code == -EPERM && err[0] == '\0' && ctx == nullptr))
            message = "SMB：没有共享或目录的读取权限";
        else if (strstr(err, "STATUS_BAD_NETWORK_NAME") || strstr(err, "BAD_NETWORK_NAME"))
            message = "SMB：共享名不存在";
        else if (code == -ENOENT || strstr(err, "STATUS_OBJECT_NAME_NOT_FOUND") ||
                 strstr(err, "STATUS_OBJECT_PATH_NOT_FOUND"))
            message = "SMB：目录或文件不存在";
        else if (code == -EFBIG)
            message = "SMB：目录文件过多，请选择 ASMR 子目录";
        else if (code == -EOVERFLOW)
            message = "SMB：文件体积过大，超出支持范围";
        else if (code == -EISDIR)
            message = "SMB：所选资源不是普通文件";
        else if (code == -EINVAL)
            message = "SMB：地址或参数无效";
        whisp_fs::throw_io(env, message);
    }

    static int open_file(Ctx *ctx, const char *path, Fh **out) {
        *out = smb2_open(ctx, path, O_RDONLY);
        return *out ? 0 : -EIO;
    }

    static int stat_file(Ctx *ctx, Fh *file, bool *is_regular, uint64_t *size) {
        smb2_stat_64 st{};
        const int status = smb2_fstat(ctx, file, &st);
        if (status < 0)
            return status;
        *is_regular = st.smb2_type == SMB2_TYPE_FILE;
        *size = st.smb2_size;
        return 0;
    }

    static uint32_t clamp_read(Ctx *ctx, jint length) {
        uint32_t want = static_cast<uint32_t>(length);
        const uint32_t max_read = smb2_get_max_read_size(ctx);
        if (max_read > 0 && want > max_read)
            want = max_read;
        return want;
    }

    static int pread_file(Ctx *ctx, Fh *file, uint8_t *buf, uint32_t count, uint64_t pos) {
        return smb2_pread(ctx, file, buf, count, pos);
    }

    static void prepare_close(Ctx *ctx) { smb2_set_timeout(ctx, 1); }

    static int close_file(Ctx *ctx, Fh *file) { return smb2_close(ctx, file); }

    static void destroy_context(Ctx *ctx, bool transport_broken) {
        if (!transport_broken) {
            smb2_set_timeout(ctx, 1);
            smb2_disconnect_share(ctx);
        }
        smb2_destroy_context(ctx);
    }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_app_whisp_data_SmbNative_connect(
    JNIEnv *env, jobject, jbyteArray host_port, jbyteArray share, jbyteArray user,
    jbyteArray domain, jbyteArray password, jboolean encrypt) {
    auto server = whisp_fs::copy_bytes<SmbOps>(env, host_port);
    auto share_name = server ? whisp_fs::copy_bytes<SmbOps>(env, share) : whisp_fs::OwnedBytes{};
    auto user_name = share_name ? whisp_fs::copy_bytes<SmbOps>(env, user) : whisp_fs::OwnedBytes{};
    auto domain_name =
        user_name ? whisp_fs::copy_bytes<SmbOps>(env, domain) : whisp_fs::OwnedBytes{};
    auto pass_val =
        domain_name ? whisp_fs::copy_bytes<SmbOps>(env, password, true) : whisp_fs::OwnedBytes{};
    if (!pass_val)
        return 0;
    if (server.len == 0 || share_name.len == 0) {
        SmbOps::fail(env, -EINVAL, nullptr);
        return 0;
    }
    smb2_context *smb2 = smb2_init_context();
    if (!smb2) {
        whisp_fs::throw_oom(env, SmbOps::kOomMessage);
        return 0;
    }
    smb2_set_timeout(smb2, 20);
    smb2_set_authentication(smb2, SMB2_SEC_NTLMSSP);
    smb2_set_security_mode(smb2, SMB2_NEGOTIATE_SIGNING_ENABLED);
    // Only force SMB2_SEAL_MUST when encryption is required; omitting smb2_set_seal keeps
    // libsmb2's default SMB2_SEAL_MAYBE so unencrypted shares work while encrypted shares still
    // negotiate encryption.
    if (encrypt)
        smb2_set_seal(smb2, 1);
    if (domain_name.len > 0)
        smb2_set_domain(smb2, domain_name.data);
    if (user_name.len > 0)
        smb2_set_user(smb2, user_name.data);
    if (pass_val.len > 0)
        smb2_set_password(smb2, pass_val.data);
    // Pass nullptr when user was already configured above so libsmb2 does not invoke
    // smb2_set_user() a second time and overwrite the password from NTLM_USER_FILE.
    const int status =
        smb2_connect_share(smb2, server.data, share_name.data, user_name.len > 0 ? nullptr : "");
    // Clear libsmb2's strdup'd password immediately after NTLMSSP connect completes.
    smb2_set_password(smb2, nullptr);
    if (status < 0) {
        SmbOps::fail(env, status, smb2);
        smb2_destroy_context(smb2);
        return 0;
    }
    auto *result = static_cast<SmbOps::Conn *>(calloc(1, sizeof(SmbOps::Conn)));
    if (!result) {
        SmbOps::destroy_context(smb2, false);
        whisp_fs::throw_oom(env, SmbOps::kOomMessage);
        return 0;
    }
    result->ctx = smb2;
    return static_cast<jlong>(reinterpret_cast<intptr_t>(result));
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_app_whisp_data_SmbNative_entries(JNIEnv *env,
                                                                                jobject,
                                                                                jlong pointer,
                                                                                jbyteArray path) {
    auto *conn = whisp_fs::from_pointer<SmbOps>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return nullptr;
    if (conn->transport_broken) {
        SmbOps::fail(env, -EIO, nullptr);
        return nullptr;
    }
    auto relative = whisp_fs::copy_bytes<SmbOps>(env, path);
    if (!relative)
        return nullptr;
    smb2dir *dir = smb2_opendir(conn->ctx, relative.data);
    if (!dir) {
        SmbOps::fail(env, -EIO, conn->ctx);
        return nullptr;
    }
    whisp_fs::DirEntryList<bool> entries;
    while (auto *item = smb2_readdir(conn->ctx, dir)) {
        if (!item->name || !strcmp(item->name, ".") || !strcmp(item->name, ".."))
            continue;
        if (item->st.smb2_type != SMB2_TYPE_FILE && item->st.smb2_type != SMB2_TYPE_DIRECTORY)
            continue;
        if (!entries.push<SmbOps>(env, item->name, item->st.smb2_type == SMB2_TYPE_DIRECTORY,
                                  item->st.smb2_size, static_cast<int64_t>(item->st.smb2_mtime))) {
            smb2_closedir(conn->ctx, dir);
            return nullptr;
        }
    }
    smb2_closedir(conn->ctx, dir);
    return g_smb_entry_cache.build_array(
        env, "app/whisp/data/SmbNativeEntry", "([BZJJ)V", entries,
        [](JNIEnv *e, jclass cls, jmethodID ctor, jbyteArray name,
           const whisp_fs::DirEntry<bool> &item) {
            return e->NewObject(cls, ctor, name,
                                static_cast<jboolean>(item.meta ? JNI_TRUE : JNI_FALSE),
                                static_cast<jlong>(item.size), static_cast<jlong>(item.modified));
        });
}

extern "C" JNIEXPORT jlongArray JNICALL Java_app_whisp_data_SmbNative_open(JNIEnv *env, jobject,
                                                                           jlong pointer,
                                                                           jbyteArray path) {
    return whisp_fs::bridge_open<SmbOps>(env, pointer, path);
}

extern "C" JNIEXPORT jint JNICALL Java_app_whisp_data_SmbNative_read(JNIEnv *env, jobject,
                                                                     jlong pointer, jlong handle,
                                                                     jlong position,
                                                                     jbyteArray buffer, jint offset,
                                                                     jint length) {
    return whisp_fs::bridge_read<SmbOps>(env, pointer, handle, position, buffer, offset, length);
}

extern "C" JNIEXPORT jint JNICALL Java_app_whisp_data_SmbNative_readDirect(
    JNIEnv *env, jobject, jlong pointer, jlong handle, jlong position, jobject direct_buffer,
    jint offset, jint length) {
    return whisp_fs::bridge_read_direct<SmbOps>(env, pointer, handle, position, direct_buffer,
                                                offset, length);
}

extern "C" JNIEXPORT void JNICALL Java_app_whisp_data_SmbNative_closeFile(JNIEnv *env, jobject,
                                                                          jlong pointer,
                                                                          jlong handle) {
    whisp_fs::bridge_close_file<SmbOps>(env, pointer, handle);
}

extern "C" JNIEXPORT void JNICALL Java_app_whisp_data_SmbNative_close(JNIEnv *, jobject,
                                                                      jlong pointer) {
    whisp_fs::bridge_close<SmbOps>(pointer);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    return g_smb_entry_cache.on_load(vm, "app/whisp/data/SmbNativeEntry", "([BZJJ)V");
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *) {
    g_smb_entry_cache.on_unload(vm);
}
