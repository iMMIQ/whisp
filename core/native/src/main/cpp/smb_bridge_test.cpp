// SPDX-License-Identifier: LGPL-3.0-or-later
#include <cassert>
#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <jni.h>
#include <limits>
#include <string>
#include <vector>

#include "smb_bridge.cpp"

namespace {
struct FakeSmbState {
    int connect_status = 0;
    int fstat_status = 0;
    bool open_fail = false;
    bool opendir_fail = false;
    uint32_t file_type = SMB2_TYPE_FILE;
    uint64_t file_size = 512;
    uint32_t max_read_size = 65536;
    std::string error_msg;
    int seal_value = -1;
    int last_timeout = -1;
    bool password_is_set = false;
    int close_file_calls = 0;
    int close_status = 0;
    int disconnect_calls = 0;
    int destroy_calls = 0;
    bool pread_fail = false;
    uint8_t *last_read_buf = nullptr;
    std::vector<smb2fh *> tracked_fhs;
    std::vector<smb2dirent> dir_entries;
    size_t dir_index = 0;
} g_smb;

struct FakeByteArray {
    std::vector<jbyte> data;
};
struct FakeLongArray {
    std::vector<jlong> data;
};
struct FakeEntry {
    std::string name;
    jboolean directory;
    jlong size;
    jlong modified;
};
struct FakeObjectArray {
    std::vector<FakeEntry *> items;
};

struct FakeJniState {
    bool has_exception = false;
    std::string exception_message;
    int calls_while_exception_pending = 0;
    std::vector<FakeByteArray *> byte_arrays;
    std::vector<FakeLongArray *> long_arrays;
    std::vector<FakeObjectArray *> object_arrays;
    std::vector<FakeEntry *> entries;

    void reset() {
        has_exception = false;
        exception_message.clear();
        calls_while_exception_pending = 0;
    }

    void cleanup() {
        for (auto *p : byte_arrays)
            delete p;
        for (auto *p : long_arrays)
            delete p;
        for (auto *p : object_arrays)
            delete p;
        for (auto *p : entries)
            delete p;
        byte_arrays.clear();
        long_arrays.clear();
        object_arrays.clear();
        entries.clear();
    }
} g_jni;

void check_no_exc() {
    if (g_jni.has_exception)
        g_jni.calls_while_exception_pending++;
}

jboolean jni_exc_check(JNIEnv *) { return g_jni.has_exception ? JNI_TRUE : JNI_FALSE; }
jclass jni_find_class(JNIEnv *, const char *name) {
    check_no_exc();
    return reinterpret_cast<jclass>(const_cast<char *>(name));
}
jobject jni_new_global_ref(JNIEnv *, jobject obj) {
    check_no_exc();
    return obj;
}
void jni_del_global_ref(JNIEnv *, jobject) { check_no_exc(); }
JNIEnv *g_vm_env = nullptr;
jint jvm_get_env(JavaVM *, void **penv, jint) {
    *penv = g_vm_env;
    return g_vm_env ? JNI_OK : JNI_EDETACHED;
}
jint jni_throw_new(JNIEnv *, jclass, const char *msg) {
    check_no_exc();
    g_jni.has_exception = true;
    g_jni.exception_message = msg ? msg : "";
    return 0;
}
jsize jni_get_array_len(JNIEnv *, jarray array) {
    check_no_exc();
    return static_cast<jsize>(reinterpret_cast<FakeByteArray *>(array)->data.size());
}
void jni_get_ba_region(JNIEnv *, jbyteArray array, jsize start, jsize len, jbyte *buf) {
    check_no_exc();
    auto *ba = reinterpret_cast<FakeByteArray *>(array);
    std::memcpy(buf, ba->data.data() + start, static_cast<size_t>(len));
}
void jni_set_ba_region(JNIEnv *, jbyteArray array, jsize start, jsize len, const jbyte *buf) {
    check_no_exc();
    auto *ba = reinterpret_cast<FakeByteArray *>(array);
    std::memcpy(ba->data.data() + start, buf, static_cast<size_t>(len));
}
jbyteArray jni_new_ba(JNIEnv *, jsize len) {
    check_no_exc();
    auto *ba = new FakeByteArray{std::vector<jbyte>(static_cast<size_t>(len))};
    g_jni.byte_arrays.push_back(ba);
    return reinterpret_cast<jbyteArray>(ba);
}
jlongArray jni_new_la(JNIEnv *, jsize len) {
    check_no_exc();
    auto *la = new FakeLongArray{std::vector<jlong>(static_cast<size_t>(len))};
    g_jni.long_arrays.push_back(la);
    return reinterpret_cast<jlongArray>(la);
}
void jni_set_la_region(JNIEnv *, jlongArray array, jsize start, jsize len, const jlong *buf) {
    check_no_exc();
    auto *la = reinterpret_cast<FakeLongArray *>(array);
    std::memcpy(la->data.data() + start, buf, static_cast<size_t>(len) * sizeof(jlong));
}
jmethodID jni_get_mid(JNIEnv *, jclass, const char *, const char *) {
    check_no_exc();
    return reinterpret_cast<jmethodID>(1);
}
jobjectArray jni_new_oa(JNIEnv *, jsize len, jclass, jobject) {
    check_no_exc();
    auto *oa = new FakeObjectArray{std::vector<FakeEntry *>(static_cast<size_t>(len), nullptr)};
    g_jni.object_arrays.push_back(oa);
    return reinterpret_cast<jobjectArray>(oa);
}
jobject jni_new_obj_v(JNIEnv *, jclass, jmethodID, va_list args) {
    check_no_exc();
    auto *name_arr = reinterpret_cast<FakeByteArray *>(va_arg(args, jobject));
    const jboolean dir = static_cast<jboolean>(va_arg(args, int));
    const jlong size = va_arg(args, jlong);
    const jlong modified = va_arg(args, jlong);
    auto *entry = new FakeEntry{
        std::string(reinterpret_cast<const char *>(name_arr->data.data()), name_arr->data.size()),
        dir, size, modified};
    g_jni.entries.push_back(entry);
    return reinterpret_cast<jobject>(entry);
}
jobject jni_new_obj(JNIEnv *env, jclass cls, jmethodID method, ...) {
    va_list args;
    va_start(args, method);
    auto res = jni_new_obj_v(env, cls, method, args);
    va_end(args);
    return res;
}
void jni_set_oa_elem(JNIEnv *, jobjectArray array, jsize index, jobject val) {
    check_no_exc();
    reinterpret_cast<FakeObjectArray *>(array)->items[static_cast<size_t>(index)] =
        reinterpret_cast<FakeEntry *>(val);
}
void jni_del_local_ref(JNIEnv *, jobject) {}
void *jni_direct_addr(JNIEnv *, jobject buf) {
    check_no_exc();
    auto *ba = reinterpret_cast<FakeByteArray *>(buf);
    return ba ? ba->data.data() : nullptr;
}
jlong jni_direct_cap(JNIEnv *, jobject buf) {
    check_no_exc();
    auto *ba = reinterpret_cast<FakeByteArray *>(buf);
    return ba ? static_cast<jlong>(ba->data.size()) : -1;
}
jbyteArray make_bytes(const std::string &v) {
    auto *ba = new FakeByteArray{std::vector<jbyte>(v.begin(), v.end())};
    g_jni.byte_arrays.push_back(ba);
    return reinterpret_cast<jbyteArray>(ba);
}
} // namespace

extern "C" {
struct smb2_context {
    int dummy;
};
struct smb2dir {
    int dummy;
};
struct smb2fh {
    int dummy;
};

smb2_context *smb2_init_context() { return new smb2_context{1}; }
void smb2_destroy_context(smb2_context *s) {
    g_smb.destroy_calls++;
    for (auto *fh : g_smb.tracked_fhs)
        delete fh;
    g_smb.tracked_fhs.clear();
    delete s;
}
void smb2_set_timeout(smb2_context *, int seconds) { g_smb.last_timeout = seconds; }
void smb2_set_security_mode(smb2_context *, uint16_t) {}
void smb2_set_seal(smb2_context *, int val) { g_smb.seal_value = val; }
void smb2_set_authentication(smb2_context *, int) {}
void smb2_set_user(smb2_context *, const char *) {}
void smb2_set_password(smb2_context *, const char *password) {
    g_smb.password_is_set = (password != nullptr && password[0] != '\0');
}
void smb2_set_domain(smb2_context *, const char *) {}
int smb2_connect_share(smb2_context *, const char *, const char *, const char *) {
    return g_smb.connect_status;
}
int smb2_disconnect_share(smb2_context *) {
    g_smb.disconnect_calls++;
    if (g_smb.last_read_buf != nullptr) {
        volatile uint8_t probe = g_smb.last_read_buf[0];
        (void)probe;
    }
    return 0;
}
const char *smb2_get_error(smb2_context *) { return g_smb.error_msg.c_str(); }
uint32_t smb2_get_max_read_size(smb2_context *) { return g_smb.max_read_size; }
smb2dir *smb2_opendir(smb2_context *, const char *) {
    if (g_smb.opendir_fail)
        return nullptr;
    g_smb.dir_index = 0;
    return new smb2dir{1};
}
smb2dirent *smb2_readdir(smb2_context *, smb2dir *) {
    if (g_smb.dir_index >= g_smb.dir_entries.size())
        return nullptr;
    return &g_smb.dir_entries[g_smb.dir_index++];
}
void smb2_closedir(smb2_context *, smb2dir *d) { delete d; }
smb2fh *smb2_open(smb2_context *, const char *, int) {
    if (g_smb.open_fail)
        return nullptr;
    auto *fh = new smb2fh{1};
    g_smb.tracked_fhs.push_back(fh);
    return fh;
}
int smb2_fstat(smb2_context *, smb2fh *, smb2_stat_64 *st) {
    st->smb2_type = g_smb.file_type;
    st->smb2_size = g_smb.file_size;
    return g_smb.fstat_status;
}
int smb2_pread(smb2_context *, smb2fh *, uint8_t *buf, uint32_t count, uint64_t offset) {
    g_smb.last_read_buf = buf;
    if (g_smb.pread_fail) {
        g_smb.error_msg = "smb2_service failed";
        return -1;
    }
    for (uint32_t i = 0; i < count; ++i)
        buf[i] = static_cast<uint8_t>((offset + i) & 0xff);
    return static_cast<int>(count);
}
int smb2_close(smb2_context *, smb2fh *fh) {
    g_smb.close_file_calls++;
    for (auto it = g_smb.tracked_fhs.begin(); it != g_smb.tracked_fhs.end(); ++it) {
        if (*it == fh) {
            g_smb.tracked_fhs.erase(it);
            break;
        }
    }
    delete fh;
    return g_smb.close_status;
}
}

int main() {
    JNINativeInterface_ table{};
    table.ExceptionCheck = jni_exc_check;
    table.FindClass = jni_find_class;
    table.ThrowNew = jni_throw_new;
    table.GetArrayLength = jni_get_array_len;
    table.GetByteArrayRegion = jni_get_ba_region;
    table.SetByteArrayRegion = jni_set_ba_region;
    table.NewByteArray = jni_new_ba;
    table.NewLongArray = jni_new_la;
    table.SetLongArrayRegion = jni_set_la_region;
    table.GetMethodID = jni_get_mid;
    table.NewObjectArray = jni_new_oa;
    table.NewObject = jni_new_obj;
    table.NewObjectV = jni_new_obj_v;
    table.SetObjectArrayElement = jni_set_oa_elem;
    table.DeleteLocalRef = jni_del_local_ref;
    table.NewGlobalRef = jni_new_global_ref;
    table.DeleteGlobalRef = jni_del_global_ref;
    table.GetDirectBufferAddress = jni_direct_addr;
    table.GetDirectBufferCapacity = jni_direct_cap;

    JNIEnv env{&table};
    g_vm_env = &env;
    JNIInvokeInterface_ vm_table{};
    vm_table.GetEnv = jvm_get_env;
    JavaVM vm{&vm_table};

    assert(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6);

    // Auth error maps to credential hint.
    g_smb.connect_status = -EACCES;
    g_smb.error_msg = "STATUS_LOGON_FAILURE";
    assert(Java_app_whisp_data_SmbNative_connect(&env, nullptr, make_bytes("nas.example:445"),
                                                 make_bytes("media"), make_bytes("u"),
                                                 make_bytes(""), make_bytes("bad"), JNI_TRUE) == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("账号或密码") != std::string::npos);
    assert(g_smb.seal_value == 1);
    assert(!g_smb.password_is_set);

    // SMB3 encryption rejection on SMB2-only server reports encryption hint.
    g_jni.reset();
    g_smb.connect_status = -EACCES;
    g_smb.error_msg = "Encryption required but the server negotiated dialect 0x0210, which has no "
                      "encryption";
    assert(Java_app_whisp_data_SmbNative_connect(&env, nullptr, make_bytes("nas.example:445"),
                                                 make_bytes("media"), make_bytes("u"),
                                                 make_bytes(""), make_bytes("pw"), JNI_TRUE) == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("加密") != std::string::npos);

    // libsmb2 transport timeout returning -1 (-EPERM) maps to timeout, not permission denied.
    g_jni.reset();
    g_smb.connect_status = -1;
    g_smb.error_msg = "Timeout expired and no connection exists\n";
    assert(Java_app_whisp_data_SmbNative_connect(&env, nullptr, make_bytes("nas.example:445"),
                                                 make_bytes("media"), make_bytes("u"),
                                                 make_bytes(""), make_bytes("pw"), JNI_FALSE) == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("超时") != std::string::npos);

    // Generic libsmb2 transport error returning -1 does not misreport permission denied.
    g_jni.reset();
    g_smb.connect_status = -1;
    g_smb.error_msg = "smb2_service failed";
    assert(Java_app_whisp_data_SmbNative_connect(&env, nullptr, make_bytes("nas.example:445"),
                                                 make_bytes("media"), make_bytes("u"),
                                                 make_bytes(""), make_bytes("pw"), JNI_FALSE) == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("权限") == std::string::npos);

    // Connect, directory listing skipping symlinks/dots, open, array & direct read.
    g_jni.reset();
    g_smb.connect_status = 0;
    g_smb.seal_value = -1;
    g_smb.error_msg.clear();
    const jlong ptr = Java_app_whisp_data_SmbNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("media"), make_bytes("u"),
        make_bytes("WORKGROUP"), make_bytes("pass"), JNI_FALSE);
    assert(ptr != 0);
    assert(g_smb.seal_value == -1);
    assert(!g_smb.password_is_set);

    smb2_stat_64 st_file{};
    st_file.smb2_type = SMB2_TYPE_FILE;
    st_file.smb2_size = 2048;
    st_file.smb2_mtime = 1700000000ULL;
    smb2_stat_64 st_link{};
    st_link.smb2_type = SMB2_TYPE_LINK;
    g_smb.dir_entries = {{".", st_file}, {"..", st_file}, {"sym", st_link}, {"01.flac", st_file}};
    auto *arr = reinterpret_cast<FakeObjectArray *>(
        Java_app_whisp_data_SmbNative_entries(&env, nullptr, ptr, make_bytes("")));
    assert(arr != nullptr);
    assert(arr->items.size() == 1);
    assert(arr->items[0]->name == "01.flac");
    assert(arr->items[0]->directory == JNI_FALSE);

    auto *opened = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_SmbNative_open(&env, nullptr, ptr, make_bytes("01.flac")));
    assert(opened != nullptr);
    const jlong fh = opened->data[0];

    auto *buf = jni_new_ba(&env, 64);
    assert(Java_app_whisp_data_SmbNative_read(&env, nullptr, ptr, fh, 5, buf, 0, 32) == 32);
    assert(static_cast<uint8_t>(reinterpret_cast<FakeByteArray *>(buf)->data[0]) == 5);

    auto *dbuf = jni_new_ba(&env, 64);
    assert(Java_app_whisp_data_SmbNative_readDirect(&env, nullptr, ptr, fh, 12, dbuf, 8, 32) == 32);
    assert(static_cast<uint8_t>(reinterpret_cast<FakeByteArray *>(dbuf)->data[8]) == 12);

    Java_app_whisp_data_SmbNative_closeFile(&env, nullptr, ptr, fh);

    // open_file timeout reports timeout error.
    g_jni.reset();
    g_smb.open_fail = true;
    g_smb.error_msg = "Timed out waiting for response";
    assert(Java_app_whisp_data_SmbNative_open(&env, nullptr, ptr, make_bytes("slow.mp3")) ==
           nullptr);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("超时") != std::string::npos);
    g_smb.open_fail = false;
    g_smb.error_msg.clear();
    g_jni.reset();

    Java_app_whisp_data_SmbNative_close(&env, nullptr, ptr);
    assert(g_smb.last_timeout == 1);
    assert(g_smb.disconnect_calls == 1);

    // After a failed smb2_pread, closeFile and close must not re-enter libsmb2 I/O or UAF buffers.
    g_jni.reset();
    g_smb.last_read_buf = nullptr;
    g_smb.pread_fail = false;
    g_smb.error_msg.clear();
    const jlong broken_ptr = Java_app_whisp_data_SmbNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("media"), make_bytes("u"),
        make_bytes("WORKGROUP"), make_bytes("pass"), JNI_FALSE);
    assert(broken_ptr != 0);
    auto *broken_open = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_SmbNative_open(&env, nullptr, broken_ptr, make_bytes("01.flac")));
    assert(broken_open != nullptr);
    const jlong broken_fh = broken_open->data[0];
    g_smb.pread_fail = true;
    auto *broken_buf = jni_new_ba(&env, 64);
    assert(Java_app_whisp_data_SmbNative_read(&env, nullptr, broken_ptr, broken_fh, 0, broken_buf,
                                              0, 32) == -1);
    assert(g_jni.has_exception);
    g_jni.reset();
    const int closes_before = g_smb.close_file_calls;
    const int disconnects_before = g_smb.disconnect_calls;
    // Once transport_broken is set, subsequent read/readDirect/open/entries must fail immediately
    // without touching libsmb2 or reallocating read_buffer.
    assert(Java_app_whisp_data_SmbNative_read(&env, nullptr, broken_ptr, broken_fh, 0, broken_buf,
                                              0, 64) == -1);
    assert(g_jni.has_exception);
    g_jni.reset();
    assert(Java_app_whisp_data_SmbNative_readDirect(&env, nullptr, broken_ptr, broken_fh, 0,
                                                    broken_buf, 0, 32) == -1);
    assert(g_jni.has_exception);
    g_jni.reset();
    assert(Java_app_whisp_data_SmbNative_open(&env, nullptr, broken_ptr, make_bytes("02.flac")) ==
           nullptr);
    assert(g_jni.has_exception);
    g_jni.reset();
    assert(Java_app_whisp_data_SmbNative_entries(&env, nullptr, broken_ptr, make_bytes("")) ==
           nullptr);
    assert(g_jni.has_exception);
    g_jni.reset();

    Java_app_whisp_data_SmbNative_closeFile(&env, nullptr, broken_ptr, broken_fh);
    Java_app_whisp_data_SmbNative_close(&env, nullptr, broken_ptr);
    assert(g_smb.close_file_calls == closes_before);
    assert(g_smb.disconnect_calls == disconnects_before);
    assert(g_smb.tracked_fhs.empty());

    // After a failed smb2_fstat in open, transport_broken must prevent smb2_close and
    // smb2_disconnect_share from re-entering libsmb2 over a dangling stack stat pointer.
    g_jni.reset();
    g_smb.pread_fail = false;
    g_smb.fstat_status = -1;
    g_smb.error_msg = "smb2_service failed";
    const jlong fstat_ptr = Java_app_whisp_data_SmbNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("media"), make_bytes("u"),
        make_bytes("WORKGROUP"), make_bytes("pass"), JNI_FALSE);
    assert(fstat_ptr != 0);
    const int closes_before_fstat = g_smb.close_file_calls;
    const int disconnects_before_fstat = g_smb.disconnect_calls;
    assert(Java_app_whisp_data_SmbNative_open(&env, nullptr, fstat_ptr, make_bytes("01.flac")) ==
           nullptr);
    assert(g_jni.has_exception);
    g_jni.reset();
    assert(g_smb.close_file_calls == closes_before_fstat);
    Java_app_whisp_data_SmbNative_close(&env, nullptr, fstat_ptr);
    assert(g_smb.disconnect_calls == disconnects_before_fstat);
    assert(g_smb.tracked_fhs.empty());
    g_smb.fstat_status = 0;

    // A failed smb2_close must mark transport_broken, throw IOException, and skip disconnect.
    g_jni.reset();
    g_smb.close_status = 0;
    g_smb.error_msg.clear();
    const jlong close_fail_ptr = Java_app_whisp_data_SmbNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("share"), make_bytes("u"),
        make_bytes("WORKGROUP"), make_bytes("pass"), JNI_FALSE);
    assert(close_fail_ptr != 0);
    auto *close_fail_open = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_SmbNative_open(&env, nullptr, close_fail_ptr, make_bytes("01.flac")));
    assert(close_fail_open != nullptr);
    const jlong close_fail_fh = close_fail_open->data[0];
    const int disconnects_before_close_fail = g_smb.disconnect_calls;
    g_smb.close_status = -1;
    g_smb.error_msg = "Timeout expired";
    Java_app_whisp_data_SmbNative_closeFile(&env, nullptr, close_fail_ptr, close_fail_fh);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("超时") != std::string::npos);
    g_jni.reset();
    g_smb.close_status = 0;
    g_smb.error_msg.clear();
    assert(Java_app_whisp_data_SmbNative_open(&env, nullptr, close_fail_ptr,
                                              make_bytes("02.flac")) == nullptr);
    assert(g_jni.has_exception);
    g_jni.reset();
    Java_app_whisp_data_SmbNative_close(&env, nullptr, close_fail_ptr);
    assert(g_smb.disconnect_calls == disconnects_before_close_fail);
    assert(g_smb.tracked_fhs.empty());

    JNI_OnUnload(&vm, nullptr);
    assert(g_jni.calls_while_exception_pending == 0);
    g_jni.cleanup();
    std::puts("smb_bridge_test passed");
    return 0;
}
