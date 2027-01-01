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

// Include the production bridge directly so every JNI entry point is verified under ASan/UBSan.
#include "nfs_bridge.cpp"

namespace {
struct FakeNfsState {
    int version_status = 0;
    int mount_status = 0;
    int open_status = 0;
    int fstat_status = 0;
    std::string error_msg;
    uint64_t file_mode = S_IFREG | 0444;
    uint64_t file_size = 64;
    int pread_calls = 0;
    int pread_status = 0;
    int close_status = 0;
    int last_timeout = -1;
    int last_autoreconnect = -1;
    int last_rpc_autoreconnect = -1;
    int last_rpc_timeout = -1;
    int autoreconnect_at_close = -1;
    int timeout_at_close = -1;
    int rpc_autoreconnect_at_close = -1;
    int rpc_timeout_at_close = -1;
    int close_file_calls = 0;
    int umount_calls = 0;
    int destroy_calls = 0;
    std::vector<nfsdirent> dir_entries;
    size_t dir_index = 0;
} g_nfs;

struct FakeByteArray {
    std::vector<jbyte> data;
};

struct FakeLongArray {
    std::vector<jlong> data;
};

struct FakeEntry {
    std::string name;
    jint type;
    jlong size;
    jlong modified;
};

struct FakeObjectArray {
    std::vector<FakeEntry *> items;
};

struct FakeJniState {
    bool has_exception = false;
    std::string exception_class;
    std::string exception_message;
    int calls_while_exception_pending = 0;
    int find_class_calls = 0;
    int new_global_ref_calls = 0;
    int delete_global_ref_calls = 0;
    std::vector<FakeByteArray *> byte_arrays;
    std::vector<FakeLongArray *> long_arrays;
    std::vector<FakeObjectArray *> object_arrays;
    std::vector<FakeEntry *> entries;

    void reset() {
        has_exception = false;
        exception_class.clear();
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

void check_no_pending_exception() {
    if (g_jni.has_exception)
        g_jni.calls_while_exception_pending++;
}

jboolean jni_exception_check(JNIEnv *) { return g_jni.has_exception ? JNI_TRUE : JNI_FALSE; }

jclass jni_find_class(JNIEnv *, const char *name) {
    check_no_pending_exception();
    g_jni.find_class_calls++;
    return reinterpret_cast<jclass>(const_cast<char *>(name));
}

jobject jni_new_global_ref(JNIEnv *, jobject obj) {
    check_no_pending_exception();
    g_jni.new_global_ref_calls++;
    return obj;
}

void jni_delete_global_ref(JNIEnv *, jobject) {
    check_no_pending_exception();
    g_jni.delete_global_ref_calls++;
}

JNIEnv *g_vm_env = nullptr;

jint jvm_get_env(JavaVM *, void **penv, jint) {
    *penv = g_vm_env;
    return g_vm_env ? JNI_OK : JNI_EDETACHED;
}

jint jni_throw_new(JNIEnv *, jclass cls, const char *msg) {
    check_no_pending_exception();
    g_jni.has_exception = true;
    g_jni.exception_class = reinterpret_cast<const char *>(cls);
    g_jni.exception_message = msg ? msg : "";
    return 0;
}

jsize jni_get_array_length(JNIEnv *, jarray array) {
    check_no_pending_exception();
    return static_cast<jsize>(reinterpret_cast<FakeByteArray *>(array)->data.size());
}

void jni_get_byte_array_region(JNIEnv *, jbyteArray array, jsize start, jsize len, jbyte *buf) {
    check_no_pending_exception();
    auto *ba = reinterpret_cast<FakeByteArray *>(array);
    std::memcpy(buf, ba->data.data() + start, static_cast<size_t>(len));
}

void jni_set_byte_array_region(JNIEnv *, jbyteArray array, jsize start, jsize len,
                               const jbyte *buf) {
    check_no_pending_exception();
    auto *ba = reinterpret_cast<FakeByteArray *>(array);
    std::memcpy(ba->data.data() + start, buf, static_cast<size_t>(len));
}

jbyteArray jni_new_byte_array(JNIEnv *, jsize len) {
    check_no_pending_exception();
    auto *ba = new FakeByteArray{std::vector<jbyte>(static_cast<size_t>(len))};
    g_jni.byte_arrays.push_back(ba);
    return reinterpret_cast<jbyteArray>(ba);
}

jlongArray jni_new_long_array(JNIEnv *, jsize len) {
    check_no_pending_exception();
    auto *la = new FakeLongArray{std::vector<jlong>(static_cast<size_t>(len))};
    g_jni.long_arrays.push_back(la);
    return reinterpret_cast<jlongArray>(la);
}

void jni_set_long_array_region(JNIEnv *, jlongArray array, jsize start, jsize len,
                               const jlong *buf) {
    check_no_pending_exception();
    auto *la = reinterpret_cast<FakeLongArray *>(array);
    std::memcpy(la->data.data() + start, buf, static_cast<size_t>(len) * sizeof(jlong));
}

jmethodID jni_get_method_id(JNIEnv *, jclass, const char *, const char *) {
    check_no_pending_exception();
    return reinterpret_cast<jmethodID>(1);
}

jobjectArray jni_new_object_array(JNIEnv *, jsize len, jclass, jobject) {
    check_no_pending_exception();
    auto *oa = new FakeObjectArray{std::vector<FakeEntry *>(static_cast<size_t>(len), nullptr)};
    g_jni.object_arrays.push_back(oa);
    return reinterpret_cast<jobjectArray>(oa);
}

jobject jni_new_object_v(JNIEnv *, jclass, jmethodID, va_list args) {
    check_no_pending_exception();
    auto *name_arr = reinterpret_cast<FakeByteArray *>(va_arg(args, jobject));
    const jint type = va_arg(args, jint);
    const jlong size = va_arg(args, jlong);
    const jlong modified = va_arg(args, jlong);
    auto *entry = new FakeEntry{
        std::string(reinterpret_cast<const char *>(name_arr->data.data()), name_arr->data.size()),
        type, size, modified};
    g_jni.entries.push_back(entry);
    return reinterpret_cast<jobject>(entry);
}

jobject jni_new_object(JNIEnv *env, jclass cls, jmethodID method, ...) {
    va_list args;
    va_start(args, method);
    auto result = jni_new_object_v(env, cls, method, args);
    va_end(args);
    return result;
}

void jni_set_object_array_element(JNIEnv *, jobjectArray array, jsize index, jobject val) {
    check_no_pending_exception();
    reinterpret_cast<FakeObjectArray *>(array)->items[static_cast<size_t>(index)] =
        reinterpret_cast<FakeEntry *>(val);
}

void jni_delete_local_ref(JNIEnv *, jobject) {}

void *jni_get_direct_buffer_address(JNIEnv *, jobject buf) {
    check_no_pending_exception();
    auto *ba = reinterpret_cast<FakeByteArray *>(buf);
    return ba ? ba->data.data() : nullptr;
}

jlong jni_get_direct_buffer_capacity(JNIEnv *, jobject buf) {
    check_no_pending_exception();
    auto *ba = reinterpret_cast<FakeByteArray *>(buf);
    return ba ? static_cast<jlong>(ba->data.size()) : -1;
}

jbyteArray make_bytes(const std::string &value) {
    auto *ba = new FakeByteArray{
        std::vector<jbyte>(value.begin(), value.end()),
    };
    g_jni.byte_arrays.push_back(ba);
    return reinterpret_cast<jbyteArray>(ba);
}
} // namespace

extern "C" {
struct nfs_context {
    int dummy;
};
struct nfsdir {
    int dummy;
};
struct nfsfh {
    int dummy;
};

struct rpc_context {
    int dummy;
};

static rpc_context g_rpc{1};

nfs_context *nfs_init_context() { return new nfs_context{1}; }
void nfs_destroy_context(nfs_context *nfs) {
    g_nfs.destroy_calls++;
    delete nfs;
}
void nfs_set_timeout(nfs_context *, int timeout) { g_nfs.last_timeout = timeout; }
void nfs_set_retrans(nfs_context *, int) {}
void nfs_set_autoreconnect(nfs_context *, int val) { g_nfs.last_autoreconnect = val; }
rpc_context *nfs_get_rpc_context(nfs_context *) { return &g_rpc; }
void rpc_set_resiliency(rpc_context *, int num_tcp_reconnect, int timeout_msecs, int) {
    g_nfs.last_rpc_autoreconnect = num_tcp_reconnect;
    g_nfs.last_rpc_timeout = timeout_msecs;
}
void nfs_set_uid(nfs_context *, int) {}
void nfs_set_gid(nfs_context *, int) {}
void nfs_set_auxiliary_gids(nfs_context *, uint32_t, uint32_t *) {}
void nfs_set_nfsport(nfs_context *, int) {}
void nfs_set_mountport(nfs_context *, int) {}
void nfs_set_readonly(nfs_context *, int) {}
void nfs_set_auto_traverse_mounts(nfs_context *, int) {}
void nfs_set_readmax(nfs_context *, size_t) {}
int nfs_set_version(nfs_context *, int) { return g_nfs.version_status; }
int nfs_mount(nfs_context *, const char *, const char *) { return g_nfs.mount_status; }
int nfs_umount(nfs_context *) {
    g_nfs.umount_calls++;
    return 0;
}
int nfs_opendir(nfs_context *, const char *, nfsdir **dir) {
    g_nfs.dir_index = 0;
    *dir = new nfsdir{1};
    return 0;
}
nfsdirent *nfs_readdir(nfs_context *, nfsdir *) {
    if (g_nfs.dir_index >= g_nfs.dir_entries.size())
        return nullptr;
    return &g_nfs.dir_entries[g_nfs.dir_index++];
}
void nfs_closedir(nfs_context *, nfsdir *dir) { delete dir; }
int nfs_open(nfs_context *, const char *, int, nfsfh **fh) {
    if (g_nfs.open_status < 0)
        return g_nfs.open_status;
    *fh = new nfsfh{1};
    return 0;
}
int nfs_fstat64(nfs_context *, nfsfh *, nfs_stat_64 *st) {
    st->nfs_mode = g_nfs.file_mode;
    st->nfs_size = g_nfs.file_size;
    return g_nfs.fstat_status;
}
int nfs_pread(nfs_context *, nfsfh *, void *buf, size_t count, uint64_t offset) {
    g_nfs.pread_calls++;
    if (g_nfs.pread_status < 0)
        return g_nfs.pread_status;
    auto *out = static_cast<uint8_t *>(buf);
    for (size_t i = 0; i < count; ++i)
        out[i] = static_cast<uint8_t>((offset + i) & 0xff);
    return static_cast<int>(count);
}
int nfs_close(nfs_context *, nfsfh *fh) {
    g_nfs.close_file_calls++;
    g_nfs.autoreconnect_at_close = g_nfs.last_autoreconnect;
    g_nfs.timeout_at_close = g_nfs.last_timeout;
    g_nfs.rpc_autoreconnect_at_close = g_nfs.last_rpc_autoreconnect;
    g_nfs.rpc_timeout_at_close = g_nfs.last_rpc_timeout;
    delete fh;
    return g_nfs.close_status;
}
char *nfs_get_error(nfs_context *) { return const_cast<char *>(g_nfs.error_msg.c_str()); }
}

int main() {
    JNINativeInterface_ table{};
    table.ExceptionCheck = jni_exception_check;
    table.FindClass = jni_find_class;
    table.ThrowNew = jni_throw_new;
    table.GetArrayLength = jni_get_array_length;
    table.GetByteArrayRegion = jni_get_byte_array_region;
    table.SetByteArrayRegion = jni_set_byte_array_region;
    table.NewByteArray = jni_new_byte_array;
    table.NewLongArray = jni_new_long_array;
    table.SetLongArrayRegion = jni_set_long_array_region;
    table.GetMethodID = jni_get_method_id;
    table.NewObjectArray = jni_new_object_array;
    table.NewObject = jni_new_object;
    table.NewObjectV = jni_new_object_v;
    table.SetObjectArrayElement = jni_set_object_array_element;
    table.DeleteLocalRef = jni_delete_local_ref;
    table.NewGlobalRef = jni_new_global_ref;
    table.DeleteGlobalRef = jni_delete_global_ref;
    table.GetDirectBufferAddress = jni_get_direct_buffer_address;
    table.GetDirectBufferCapacity = jni_get_direct_buffer_capacity;

    JNIEnv env{&table};
    g_vm_env = &env;
    JNIInvokeInterface_ vm_table{};
    vm_table.GetEnv = jvm_get_env;
    JavaVM vm{&vm_table};

    // JNI_OnLoad caches NfsNativeEntry class/ctor for entries().
    assert(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6);
    assert(g_entry_class != nullptr);
    assert(g_entry_ctor != nullptr);
    assert(g_jni.new_global_ref_calls == 1);

    // Embedded NUL in host fails without issuing a second JNI call under pending exception.
    g_jni.reset();
    std::string bad_host("nas\0bad", 7);
    auto ptr = Java_app_whisp_data_NfsNative_connect(&env, nullptr, make_bytes(bad_host),
                                                     make_bytes("/export"), 4, 1000, 1000, 2049, 0);
    assert(ptr == 0);
    assert(g_jni.has_exception);
    assert(g_jni.calls_while_exception_pending == 0);

    // Invalid NFS version maps to protocol config error.
    g_jni.reset();
    g_nfs.version_status = -1;
    g_nfs.error_msg = "Unsupported NFS version";
    ptr = Java_app_whisp_data_NfsNative_connect(&env, nullptr, make_bytes("nas.example"),
                                                make_bytes("/media"), 99, 65534, 65534, 2049, 0);
    assert(ptr == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("协议") != std::string::npos);
    g_nfs.version_status = 0;

    // Generic libnfs -1 error (DNS failure) maps to connection failure.
    g_jni.reset();
    g_nfs.mount_status = -1;
    g_nfs.error_msg = "Failed to resolve host";
    ptr = Java_app_whisp_data_NfsNative_connect(&env, nullptr, make_bytes("bad.example"),
                                                make_bytes("/media"), 4, 65534, 65534, 2049, 0);
    assert(ptr == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("连接失败") != std::string::npos);

    // Explicit NFS permission error reports access denied.
    g_jni.reset();
    g_nfs.mount_status = -EPERM;
    g_nfs.error_msg = "mount failed with NFS3ERR_PERM";
    ptr = Java_app_whisp_data_NfsNative_connect(&env, nullptr, make_bytes("nas.example"),
                                                make_bytes("/media"), 3, 65534, 65534, 2049, 0);
    assert(ptr == 0);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("访问被拒绝") != std::string::npos);
    g_nfs.mount_status = 0;
    g_nfs.error_msg.clear();

    // Null context pointer in entries/open bails out before reading path array.
    g_jni.reset();
    assert(Java_app_whisp_data_NfsNative_entries(&env, nullptr, 0, make_bytes("/")) == nullptr);
    assert(g_jni.has_exception);
    assert(g_jni.calls_while_exception_pending == 0);

    g_jni.reset();
    assert(Java_app_whisp_data_NfsNative_open(&env, nullptr, 0, make_bytes("/a.mp3")) == nullptr);
    assert(g_jni.has_exception);
    assert(g_jni.calls_while_exception_pending == 0);

    // Valid connect, 64-bit timestamps in entries, open, buffered read reuse, and close.
    g_jni.reset();
    ptr = Java_app_whisp_data_NfsNative_connect(&env, nullptr, make_bytes("nas.example"),
                                                make_bytes("/media"), 4, 65534, 65534, 2049, 0);
    assert(ptr != 0);
    assert(!g_jni.has_exception);

    g_nfs.dir_entries = {
        {".", 2, 0, {0}},
        {"..", 2, 0, {0}},
        {nullptr, 1, 0, {0}},
        {"symlink.mp3", 5, 0, {0}},
        {"future.flac", 1, 1024, {4102444800LL}}, // Year 2100 (> 32-bit signed max)
    };
    const int find_calls_before_entries = g_jni.find_class_calls;
    auto *entries_obj = reinterpret_cast<FakeObjectArray *>(
        Java_app_whisp_data_NfsNative_entries(&env, nullptr, ptr, make_bytes("/")));
    assert(entries_obj != nullptr);
    assert(g_jni.find_class_calls == find_calls_before_entries);
    assert(entries_obj->items.size() == 1);
    assert(entries_obj->items[0]->name == "future.flac");
    assert(entries_obj->items[0]->modified == 4102444800LL);

    // Unload clears cached refs; fallback lookup must still work without crashing.
    JNI_OnUnload(&vm, nullptr);
    assert(g_entry_class == nullptr);
    assert(g_entry_ctor == nullptr);
    assert(g_jni.delete_global_ref_calls == 1);
    auto *entries_after_unload = reinterpret_cast<FakeObjectArray *>(
        Java_app_whisp_data_NfsNative_entries(&env, nullptr, ptr, make_bytes("/")));
    assert(entries_after_unload != nullptr);
    assert(entries_after_unload->items.size() == 1);
    assert(g_jni.find_class_calls == find_calls_before_entries + 1);

    // Oversized file must report -EOVERFLOW (not -EISDIR).
    g_jni.reset();
    g_nfs.file_mode = S_IFREG | 0444;
    g_nfs.file_size = static_cast<uint64_t>(std::numeric_limits<jlong>::max()) + 1ULL;
    assert(Java_app_whisp_data_NfsNative_open(&env, nullptr, ptr, make_bytes("/huge.bin")) ==
           nullptr);
    assert(g_jni.has_exception);
    assert(g_jni.exception_message.find("过大") != std::string::npos);

    // Normal open and repeated reads exercising reusable read_buffer.
    g_jni.reset();
    g_nfs.file_size = 512;
    auto *opened = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_NfsNative_open(&env, nullptr, ptr, make_bytes("/track.flac")));
    assert(opened != nullptr);
    assert(opened->data[1] == 512);
    const jlong file_handle = opened->data[0];

    auto *out_buf = jni_new_byte_array(&env, 128);
    assert(Java_app_whisp_data_NfsNative_read(&env, nullptr, ptr, file_handle, 10, out_buf, 0,
                                              64) == 64);
    assert(Java_app_whisp_data_NfsNative_read(&env, nullptr, ptr, file_handle, 74, out_buf, 64,
                                              64) == 64);
    auto *raw_out = reinterpret_cast<FakeByteArray *>(out_buf);
    assert(static_cast<uint8_t>(raw_out->data[0]) == 10);
    assert(static_cast<uint8_t>(raw_out->data[64]) == 74);

    // Zero-copy DirectByteBuffer read path & bounds validation.
    auto *direct_buf = jni_new_byte_array(&env, 128);
    assert(Java_app_whisp_data_NfsNative_readDirect(&env, nullptr, ptr, file_handle, 20, direct_buf,
                                                    16, 64) == 64);
    auto *raw_direct = reinterpret_cast<FakeByteArray *>(direct_buf);
    assert(static_cast<uint8_t>(raw_direct->data[16]) == 20);
    assert(static_cast<uint8_t>(raw_direct->data[79]) == 83);
    // Out-of-bounds direct read must throw IOException without UB.
    g_jni.reset();
    assert(Java_app_whisp_data_NfsNative_readDirect(&env, nullptr, ptr, file_handle, 0, direct_buf,
                                                    96, 64) == -1);
    assert(g_jni.has_exception);
    g_jni.reset();

    Java_app_whisp_data_NfsNative_closeFile(&env, nullptr, ptr, file_handle);
    Java_app_whisp_data_NfsNative_close(&env, nullptr, ptr);
    assert(g_nfs.last_autoreconnect == 0);
    assert(g_nfs.last_rpc_autoreconnect == 0);
    assert(g_nfs.last_rpc_timeout == 1000);
    assert(g_nfs.umount_calls == 1);
    assert(g_nfs.destroy_calls == 4);

    // After nfs_pread fails, closeFile must disable reconnect and shorten timeout BEFORE nfs_close.
    g_jni.reset();
    g_nfs.pread_status = 0;
    g_nfs.close_status = 0;
    g_nfs.last_rpc_autoreconnect = -1;
    g_nfs.last_rpc_timeout = -1;
    const jlong broken_ptr = Java_app_whisp_data_NfsNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("/export"), 4, 65534, 65534, 2049, 0);
    assert(broken_ptr != 0);
    auto *broken_open = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_NfsNative_open(&env, nullptr, broken_ptr, make_bytes("/track.flac")));
    assert(broken_open != nullptr);
    const jlong broken_fh = broken_open->data[0];
    g_nfs.pread_status = -ETIMEDOUT;
    g_nfs.error_msg = "RPC timed out";
    assert(Java_app_whisp_data_NfsNative_read(&env, nullptr, broken_ptr, broken_fh, 0, out_buf, 0,
                                              64) == -1);
    assert(g_jni.has_exception);
    g_jni.reset();
    g_nfs.pread_status = 0;
    g_nfs.autoreconnect_at_close = -1;
    g_nfs.timeout_at_close = -1;
    g_nfs.rpc_autoreconnect_at_close = -1;
    g_nfs.rpc_timeout_at_close = -1;
    Java_app_whisp_data_NfsNative_closeFile(&env, nullptr, broken_ptr, broken_fh);
    assert(!g_jni.has_exception);
    assert(g_nfs.autoreconnect_at_close == 0);
    assert(g_nfs.timeout_at_close == 1000);
    assert(g_nfs.rpc_autoreconnect_at_close == 0);
    assert(g_nfs.rpc_timeout_at_close == 1000);
    Java_app_whisp_data_NfsNative_close(&env, nullptr, broken_ptr);

    // A failed nfs_close must throw IOException so PooledFsClient evicts the broken session.
    g_jni.reset();
    g_nfs.close_status = 0;
    g_nfs.error_msg.clear();
    const jlong close_err_ptr = Java_app_whisp_data_NfsNative_connect(
        &env, nullptr, make_bytes("nas.example"), make_bytes("/export"), 4, 65534, 65534, 2049, 0);
    assert(close_err_ptr != 0);
    auto *close_err_open = reinterpret_cast<FakeLongArray *>(
        Java_app_whisp_data_NfsNative_open(&env, nullptr, close_err_ptr, make_bytes("/01.flac")));
    assert(close_err_open != nullptr);
    const jlong close_err_fh = close_err_open->data[0];
    g_nfs.close_status = -ETIMEDOUT;
    g_nfs.error_msg = "RPC timed out";
    Java_app_whisp_data_NfsNative_closeFile(&env, nullptr, close_err_ptr, close_err_fh);
    assert(g_jni.has_exception);
    g_jni.reset();
    g_nfs.close_status = 0;
    Java_app_whisp_data_NfsNative_close(&env, nullptr, close_err_ptr);

    assert(g_jni.calls_while_exception_pending == 0);

    g_jni.cleanup();
    std::puts("nfs_bridge_test passed");
    return 0;
}
