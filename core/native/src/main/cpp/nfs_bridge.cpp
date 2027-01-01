// SPDX-License-Identifier: LGPL-3.0-or-later
#include <fcntl.h>
#include <sys/stat.h>

// clang-format off
#include <nfsc/libnfs.h>
#include <nfsc/libnfs-raw.h>
// clang-format on

#include "native_fs_bridge.hpp"

namespace {
whisp_fs::EntryClassCache g_entry_cache;
[[maybe_unused]] jclass &g_entry_class = g_entry_cache.cls;
[[maybe_unused]] jmethodID &g_entry_ctor = g_entry_cache.ctor;

struct NfsOps {
    using Ctx = nfs_context;
    using Fh = nfsfh;
    using Conn = whisp_fs::FsConnection<Ctx, Fh>;
    static constexpr const char *kOomMessage = "NFS buffer allocation failed";
    static constexpr bool kSkipIoOnBroken = false;

    static void fail(JNIEnv *env, int code, Ctx *ctx) {
        const char *err = ctx ? nfs_get_error(ctx) : nullptr;
        err = err ? err : "";
        const char *message = "NFS：读取失败，请检查连接或重新扫描";
        const bool explicit_perm_err = strstr(err, "NFS3ERR_PERM") || strstr(err, "NFS4ERR_PERM") ||
                                       strstr(err, "NFS3ERR_ACCES") ||
                                       strstr(err, "NFS4ERR_ACCES") || strstr(err, "EPERM") ||
                                       strstr(err, "EACCES") || strstr(err, "Permission denied") ||
                                       strstr(err, "Access denied");
        const bool connect_err =
            strstr(err, "Timed out") || strstr(err, "timeout") ||
            strstr(err, "Failed to resolve") || strstr(err, "Unable to connect") ||
            strstr(err, "Connection refused") || strstr(err, "Host is unreachable");
        if (code == -EACCES ||
            (code == -EPERM && (err[0] == '\0' ? ctx == nullptr : explicit_perm_err)))
            message = "NFS：访问被拒绝，请检查 NAS 授权、UID/GID 与非特权端口设置";
        else if (code == -ENOENT)
            message = "NFS：目录或文件不存在";
        else if (code == -ETIMEDOUT || code == -ECONNREFUSED || code == -EHOSTUNREACH ||
                 code == -ENETUNREACH || connect_err)
            message = "NFS：连接失败，请检查地址和协议版本";
        else if (code == -EINVAL || code == -EPROTONOSUPPORT)
            message = "NFS：协议或目录配置无效";
        else if (code == -EFBIG)
            message = "NFS：目录文件过多，请选择 ASMR 子目录";
        else if (code == -EOVERFLOW)
            message = "NFS：文件体积过大，超出支持范围";
        else if (code == -EISDIR)
            message = "NFS：所选资源不是普通文件";
        whisp_fs::throw_io(env, message);
    }

    static int open_file(Ctx *ctx, const char *path, Fh **out) {
        return nfs_open(ctx, path, O_RDONLY, out);
    }

    static int stat_file(Ctx *ctx, Fh *file, bool *is_regular, uint64_t *size) {
        nfs_stat_64 st{};
        const int status = nfs_fstat64(ctx, file, &st);
        if (status < 0)
            return status;
        *is_regular = S_ISREG(st.nfs_mode);
        *size = st.nfs_size;
        return 0;
    }

    static uint32_t clamp_read(Ctx *, jint length) { return static_cast<uint32_t>(length); }

    static int pread_file(Ctx *ctx, Fh *file, uint8_t *buf, uint32_t count, uint64_t pos) {
        return nfs_pread(ctx, file, buf, static_cast<size_t>(count), pos);
    }

    static void disable_reconnect(Ctx *ctx) {
        nfs_set_autoreconnect(ctx, 0);
        nfs_set_timeout(ctx, 1000);
        if (struct rpc_context *rpc = nfs_get_rpc_context(ctx)) {
            rpc_set_resiliency(rpc, 0, 1000, 0);
        }
    }

    static void prepare_close(Ctx *ctx) { disable_reconnect(ctx); }

    static int close_file(Ctx *ctx, Fh *file) { return nfs_close(ctx, file); }

    static void destroy_context(Ctx *ctx, bool) {
        disable_reconnect(ctx);
        nfs_umount(ctx);
        nfs_destroy_context(ctx);
    }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_app_whisp_data_NfsNative_connect(
    JNIEnv *env, jobject, jbyteArray host, jbyteArray path, jint version, jint uid, jint gid,
    jint port, jint mount_port) {
    auto server = whisp_fs::copy_bytes<NfsOps>(env, host);
    auto root = server ? whisp_fs::copy_bytes<NfsOps>(env, path) : whisp_fs::OwnedBytes{};
    if (!root)
        return 0;
    if (server.len == 0 || root.len == 0 || root.data[0] != '/' || uid < 0 || gid < 0 || port < 1 ||
        port > 65535 || mount_port < 0 || mount_port > 65535) {
        NfsOps::fail(env, -EINVAL, nullptr);
        return 0;
    }
    nfs_context *nfs = nfs_init_context();
    if (!nfs) {
        whisp_fs::throw_oom(env, NfsOps::kOomMessage);
        return 0;
    }
    nfs_set_timeout(nfs, 10000);
    nfs_set_retrans(nfs, 0);
    nfs_set_autoreconnect(nfs, 1);
    nfs_set_uid(nfs, uid);
    nfs_set_gid(nfs, gid);
    nfs_set_auxiliary_gids(nfs, 0, nullptr);
    nfs_set_nfsport(nfs, port);
    if (mount_port)
        nfs_set_mountport(nfs, mount_port);
    nfs_set_readonly(nfs, 1);
    nfs_set_auto_traverse_mounts(nfs, 0);
    nfs_set_readmax(nfs, static_cast<size_t>(whisp_fs::kMaxReadBytes));
    int status = nfs_set_version(nfs, version);
    if (status < 0)
        status = -EPROTONOSUPPORT;
    else
        status = nfs_mount(nfs, server.data, root.data);
    if (status < 0) {
        NfsOps::fail(env, status, nfs);
        nfs_destroy_context(nfs);
        return 0;
    }
    auto *result = static_cast<NfsOps::Conn *>(calloc(1, sizeof(NfsOps::Conn)));
    if (!result) {
        NfsOps::destroy_context(nfs, false);
        whisp_fs::throw_oom(env, NfsOps::kOomMessage);
        return 0;
    }
    result->ctx = nfs;
    return static_cast<jlong>(reinterpret_cast<intptr_t>(result));
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_app_whisp_data_NfsNative_entries(JNIEnv *env,
                                                                                jobject,
                                                                                jlong pointer,
                                                                                jbyteArray path) {
    auto *conn = whisp_fs::from_pointer<NfsOps>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return nullptr;
    auto relative = whisp_fs::copy_bytes<NfsOps>(env, path);
    if (!relative)
        return nullptr;
    nfsdir *dir = nullptr;
    const int status = nfs_opendir(conn->ctx, relative.data, &dir);
    if (status < 0 || !dir) {
        NfsOps::fail(env, status < 0 ? status : -EIO, conn->ctx);
        return nullptr;
    }
    whisp_fs::DirEntryList<uint32_t> entries;
    while (auto *item = nfs_readdir(conn->ctx, dir)) {
        if (!item->name || !strcmp(item->name, ".") || !strcmp(item->name, ".."))
            continue;
        if (item->type != 1 && item->type != 2)
            continue;
        if (!entries.push<NfsOps>(env, item->name, item->type, item->size,
                                  static_cast<int64_t>(item->mtime.tv_sec))) {
            nfs_closedir(conn->ctx, dir);
            return nullptr;
        }
    }
    nfs_closedir(conn->ctx, dir);
    return g_entry_cache.build_array(
        env, "app/whisp/data/NfsNativeEntry", "([BIJJ)V", entries,
        [](JNIEnv *e, jclass cls, jmethodID ctor, jbyteArray name,
           const whisp_fs::DirEntry<uint32_t> &item) {
            return e->NewObject(cls, ctor, name, static_cast<jint>(item.meta),
                                static_cast<jlong>(item.size), static_cast<jlong>(item.modified));
        });
}

extern "C" JNIEXPORT jlongArray JNICALL Java_app_whisp_data_NfsNative_open(JNIEnv *env, jobject,
                                                                           jlong pointer,
                                                                           jbyteArray path) {
    return whisp_fs::bridge_open<NfsOps>(env, pointer, path);
}

extern "C" JNIEXPORT jint JNICALL Java_app_whisp_data_NfsNative_read(JNIEnv *env, jobject,
                                                                     jlong pointer, jlong handle,
                                                                     jlong position,
                                                                     jbyteArray buffer, jint offset,
                                                                     jint length) {
    return whisp_fs::bridge_read<NfsOps>(env, pointer, handle, position, buffer, offset, length);
}

extern "C" JNIEXPORT jint JNICALL Java_app_whisp_data_NfsNative_readDirect(
    JNIEnv *env, jobject, jlong pointer, jlong handle, jlong position, jobject direct_buffer,
    jint offset, jint length) {
    return whisp_fs::bridge_read_direct<NfsOps>(env, pointer, handle, position, direct_buffer,
                                                offset, length);
}

extern "C" JNIEXPORT void JNICALL Java_app_whisp_data_NfsNative_closeFile(JNIEnv *env, jobject,
                                                                          jlong pointer,
                                                                          jlong handle) {
    whisp_fs::bridge_close_file<NfsOps>(env, pointer, handle);
}

extern "C" JNIEXPORT void JNICALL Java_app_whisp_data_NfsNative_close(JNIEnv *, jobject,
                                                                      jlong pointer) {
    whisp_fs::bridge_close<NfsOps>(pointer);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    return g_entry_cache.on_load(vm, "app/whisp/data/NfsNativeEntry", "([BIJJ)V");
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *) { g_entry_cache.on_unload(vm); }
