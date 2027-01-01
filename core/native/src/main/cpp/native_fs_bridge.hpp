// SPDX-License-Identifier: LGPL-3.0-or-later
#ifndef WHISP_NATIVE_FS_BRIDGE_HPP
#define WHISP_NATIVE_FS_BRIDGE_HPP

#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

namespace whisp_fs {
constexpr size_t kMaxPathBytes = 16384;
constexpr size_t kMaxDirEntries = 100000;
constexpr jint kMaxReadBytes = 1024 * 1024;

inline void secure_zero(void *ptr, size_t len) {
    if (!ptr || len == 0)
        return;
    volatile unsigned char *p = static_cast<volatile unsigned char *>(ptr);
    while (len--)
        *p++ = 0;
}

inline void throw_exception(JNIEnv *env, const char *cls_name, const char *message) {
    if (env->ExceptionCheck())
        return;
    if (auto cls = env->FindClass(cls_name))
        env->ThrowNew(cls, message);
}

inline void throw_io(JNIEnv *env, const char *message) {
    throw_exception(env, "java/io/IOException", message);
}

inline void throw_oom(JNIEnv *env, const char *message) {
    throw_exception(env, "java/lang/OutOfMemoryError", message);
}

struct OwnedBytes {
    char *data = nullptr;
    size_t len = 0;
    bool wipe = false;

    OwnedBytes() = default;
    OwnedBytes(char *d, size_t l, bool w) : data(d), len(l), wipe(w) {}
    OwnedBytes(const OwnedBytes &) = delete;
    OwnedBytes &operator=(const OwnedBytes &) = delete;
    OwnedBytes(OwnedBytes &&other) noexcept : data(other.data), len(other.len), wipe(other.wipe) {
        other.data = nullptr;
        other.len = 0;
    }
    ~OwnedBytes() {
        if (data) {
            if (wipe)
                secure_zero(data, len);
            free(data);
        }
    }
    explicit operator bool() const { return data != nullptr; }
};

template <typename T> struct LocalRef {
    JNIEnv *env;
    T ref;

    LocalRef(JNIEnv *e, T r = nullptr) : env(e), ref(r) {}
    LocalRef(const LocalRef &) = delete;
    LocalRef &operator=(const LocalRef &) = delete;
    ~LocalRef() {
        if (ref)
            env->DeleteLocalRef(ref);
    }
    explicit operator bool() const { return ref != nullptr; }
};

template <typename Ops>
inline OwnedBytes copy_bytes(JNIEnv *env, jbyteArray value, bool wipe = false) {
    if (env->ExceptionCheck())
        return {};
    if (!value) {
        Ops::fail(env, -EINVAL, nullptr);
        return {};
    }
    const jsize size = env->GetArrayLength(value);
    if (size < 0 || static_cast<size_t>(size) > kMaxPathBytes) {
        Ops::fail(env, -EINVAL, nullptr);
        return {};
    }
    const size_t len = static_cast<size_t>(size);
    char *buf = static_cast<char *>(malloc(len + 1));
    if (!buf) {
        throw_oom(env, Ops::kOomMessage);
        return {};
    }
    OwnedBytes owned(buf, len, wipe);
    if (len > 0) {
        env->GetByteArrayRegion(value, 0, size, reinterpret_cast<jbyte *>(buf));
        if (env->ExceptionCheck())
            return {};
        if (memchr(buf, '\0', len) != nullptr) {
            Ops::fail(env, -EINVAL, nullptr);
            return {};
        }
    }
    buf[len] = '\0';
    return owned;
}

template <typename Ctx, typename Fh> struct FsConnection {
    Ctx *ctx;
    Fh **files;
    size_t file_count;
    size_t file_cap;
    uint8_t *read_buffer;
    size_t read_buffer_cap;
    bool transport_broken;

    bool track_file(Fh *file) {
        if (file_count == file_cap) {
            const size_t next_cap = file_cap ? file_cap * 2 : 8;
            auto *next = static_cast<Fh **>(realloc(files, next_cap * sizeof(Fh *)));
            if (!next)
                return false;
            files = next;
            file_cap = next_cap;
        }
        files[file_count++] = file;
        return true;
    }

    bool has_file(Fh *file) const {
        for (size_t i = 0; i < file_count; ++i) {
            if (files[i] == file)
                return true;
        }
        return false;
    }

    bool remove_file(Fh *file) {
        for (size_t i = 0; i < file_count; ++i) {
            if (files[i] == file) {
                files[i] = files[--file_count];
                return true;
            }
        }
        return false;
    }

    bool ensure_read_buffer(size_t required) {
        if (read_buffer_cap >= required)
            return true;
        auto *next = static_cast<uint8_t *>(realloc(read_buffer, required));
        if (!next)
            return false;
        read_buffer = next;
        read_buffer_cap = required;
        return true;
    }
};

template <typename Ops> inline typename Ops::Conn *from_pointer(JNIEnv *env, jlong pointer) {
    if (!pointer) {
        Ops::fail(env, -EBADF, nullptr);
        return nullptr;
    }
    return reinterpret_cast<typename Ops::Conn *>(static_cast<intptr_t>(pointer));
}

template <typename Meta> struct DirEntry {
    char *name;
    size_t name_len;
    Meta meta;
    uint64_t size;
    int64_t modified;
};

template <typename Meta> struct DirEntryList {
    DirEntry<Meta> *items = nullptr;
    size_t count = 0;
    size_t cap = 0;

    DirEntryList() = default;
    DirEntryList(const DirEntryList &) = delete;
    DirEntryList &operator=(const DirEntryList &) = delete;
    ~DirEntryList() {
        for (size_t i = 0; i < count; ++i)
            free(items[i].name);
        free(items);
    }

    template <typename Ops>
    bool push(JNIEnv *env, const char *name, Meta meta, uint64_t size, int64_t modified) {
        if (count >= kMaxDirEntries) {
            Ops::fail(env, -EFBIG, nullptr);
            return false;
        }
        if (size > static_cast<uint64_t>(INT64_MAX)) {
            Ops::fail(env, -EOVERFLOW, nullptr);
            return false;
        }
        if (count == cap) {
            const size_t next_cap = cap ? cap * 2 : 32;
            auto *next =
                static_cast<DirEntry<Meta> *>(realloc(items, next_cap * sizeof(DirEntry<Meta>)));
            if (!next) {
                throw_oom(env, Ops::kOomMessage);
                return false;
            }
            items = next;
            cap = next_cap;
        }
        const size_t nlen = strlen(name);
        char *dup = static_cast<char *>(malloc(nlen + 1));
        if (!dup) {
            throw_oom(env, Ops::kOomMessage);
            return false;
        }
        memcpy(dup, name, nlen + 1);
        items[count++] = DirEntry<Meta>{dup, nlen, meta, size, modified};
        return true;
    }
};

struct EntryClassCache {
    jclass cls = nullptr;
    jmethodID ctor = nullptr;

    jint on_load(JavaVM *vm, const char *class_name, const char *ctor_sig) {
        JNIEnv *env = nullptr;
        if (!vm || vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env)
            return JNI_ERR;
        LocalRef<jclass> local(env, env->FindClass(class_name));
        if (!local)
            return JNI_ERR;
        jmethodID mid = env->GetMethodID(local.ref, "<init>", ctor_sig);
        if (!mid)
            return JNI_ERR;
        auto global = reinterpret_cast<jclass>(env->NewGlobalRef(local.ref));
        if (!global)
            return JNI_ERR;
        cls = global;
        ctor = mid;
        return JNI_VERSION_1_6;
    }

    void on_unload(JavaVM *vm) {
        JNIEnv *env = nullptr;
        if (vm && vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env &&
            cls) {
            env->DeleteGlobalRef(cls);
        }
        cls = nullptr;
        ctor = nullptr;
    }

    template <typename Meta, typename MakeEntry>
    jobjectArray build_array(JNIEnv *env, const char *class_name, const char *ctor_sig,
                             const DirEntryList<Meta> &list, MakeEntry make_entry) const {
        LocalRef<jclass> local_cls(env);
        jclass resolved_cls = cls;
        jmethodID resolved_ctor = ctor;
        if (!resolved_cls || !resolved_ctor) {
            local_cls.ref = env->FindClass(class_name);
            if (!local_cls)
                return nullptr;
            resolved_ctor = env->GetMethodID(local_cls.ref, "<init>", ctor_sig);
            if (!resolved_ctor)
                return nullptr;
            resolved_cls = local_cls.ref;
        }
        jobjectArray result =
            env->NewObjectArray(static_cast<jsize>(list.count), resolved_cls, nullptr);
        if (!result)
            return nullptr;
        for (size_t i = 0; i < list.count; ++i) {
            const auto &item = list.items[i];
            LocalRef<jbyteArray> name(env, env->NewByteArray(static_cast<jsize>(item.name_len)));
            if (!name)
                return nullptr;
            if (item.name_len > 0) {
                env->SetByteArrayRegion(name.ref, 0, static_cast<jsize>(item.name_len),
                                        reinterpret_cast<const jbyte *>(item.name));
                if (env->ExceptionCheck())
                    return nullptr;
            }
            LocalRef<jobject> entry(env,
                                    make_entry(env, resolved_cls, resolved_ctor, name.ref, item));
            if (!entry)
                return nullptr;
            env->SetObjectArrayElement(result, static_cast<jsize>(i), entry.ref);
            if (env->ExceptionCheck())
                return nullptr;
        }
        return result;
    }
};

template <typename Ops> inline jlongArray bridge_open(JNIEnv *env, jlong pointer, jbyteArray path) {
    auto *conn = from_pointer<Ops>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return nullptr;
    if (conn->transport_broken && Ops::kSkipIoOnBroken) {
        Ops::fail(env, -EIO, nullptr);
        return nullptr;
    }
    OwnedBytes relative = copy_bytes<Ops>(env, path);
    if (!relative)
        return nullptr;
    typename Ops::Fh *file = nullptr;
    int status = Ops::open_file(conn->ctx, relative.data, &file);
    if (status < 0 || !file) {
        Ops::fail(env, status < 0 ? status : -ENOENT, conn->ctx);
        return nullptr;
    }
    uint64_t file_size = 0;
    bool is_regular = false;
    status = Ops::stat_file(conn->ctx, file, &is_regular, &file_size);
    if (status < 0 || !is_regular || file_size > static_cast<uint64_t>(INT64_MAX)) {
        if (status < 0 && Ops::kSkipIoOnBroken)
            conn->transport_broken = true;
        const int err_code = status < 0 ? status : (!is_regular ? -EISDIR : -EOVERFLOW);
        Ops::fail(env, err_code, status < 0 ? conn->ctx : nullptr);
        if (!conn->transport_broken || !Ops::kSkipIoOnBroken)
            Ops::close_file(conn->ctx, file);
        return nullptr;
    }
    jlongArray result = env->NewLongArray(2);
    if (!result) {
        Ops::close_file(conn->ctx, file);
        return nullptr;
    }
    if (!conn->track_file(file)) {
        Ops::close_file(conn->ctx, file);
        throw_oom(env, Ops::kOomMessage);
        return nullptr;
    }
    const jlong values[] = {static_cast<jlong>(reinterpret_cast<intptr_t>(file)),
                            static_cast<jlong>(file_size)};
    env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}

template <typename Ops>
inline jint bridge_pread_checked(JNIEnv *env, typename Ops::Conn *conn, typename Ops::Fh *file,
                                 uint8_t *dst, jint length, jlong position) {
    const uint32_t want = Ops::clamp_read(conn->ctx, length);
    const int status = Ops::pread_file(conn->ctx, file, dst, want, static_cast<uint64_t>(position));
    if (status < 0) {
        conn->transport_broken = true;
        Ops::fail(env, status, conn->ctx);
        return -1;
    }
    if (static_cast<uint32_t>(status) > want) {
        conn->transport_broken = true;
        Ops::fail(env, -EIO, nullptr);
        return -1;
    }
    return status;
}

template <typename Ops>
inline jint bridge_read(JNIEnv *env, jlong pointer, jlong handle, jlong position, jbyteArray buffer,
                        jint offset, jint length) {
    auto *conn = from_pointer<Ops>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return -1;
    if (conn->transport_broken && Ops::kSkipIoOnBroken) {
        Ops::fail(env, -EIO, nullptr);
        return -1;
    }
    auto *file = reinterpret_cast<typename Ops::Fh *>(static_cast<intptr_t>(handle));
    if (!conn->has_file(file)) {
        Ops::fail(env, -EBADF, nullptr);
        return -1;
    }
    if (!buffer || position < 0 || length < 0 || length > kMaxReadBytes || offset < 0 ||
        offset > env->GetArrayLength(buffer) - length) {
        Ops::fail(env, -EINVAL, nullptr);
        return -1;
    }
    if (!length)
        return 0;
    const uint32_t want = Ops::clamp_read(conn->ctx, length);
    if (!conn->ensure_read_buffer(want)) {
        throw_oom(env, Ops::kOomMessage);
        return -1;
    }
    const jint status =
        bridge_pread_checked<Ops>(env, conn, file, conn->read_buffer, length, position);
    if (status > 0) {
        env->SetByteArrayRegion(buffer, offset, status,
                                reinterpret_cast<const jbyte *>(conn->read_buffer));
        if (env->ExceptionCheck())
            return -1;
    }
    return status;
}

template <typename Ops>
inline jint bridge_read_direct(JNIEnv *env, jlong pointer, jlong handle, jlong position,
                               jobject direct_buffer, jint offset, jint length) {
    auto *conn = from_pointer<Ops>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return -1;
    if (conn->transport_broken && Ops::kSkipIoOnBroken) {
        Ops::fail(env, -EIO, nullptr);
        return -1;
    }
    auto *file = reinterpret_cast<typename Ops::Fh *>(static_cast<intptr_t>(handle));
    if (!conn->has_file(file)) {
        Ops::fail(env, -EBADF, nullptr);
        return -1;
    }
    if (!direct_buffer || position < 0 || length < 0 || length > kMaxReadBytes || offset < 0) {
        Ops::fail(env, -EINVAL, nullptr);
        return -1;
    }
    void *addr = env->GetDirectBufferAddress(direct_buffer);
    const jlong capacity = env->GetDirectBufferCapacity(direct_buffer);
    if (!addr || capacity < 0 || static_cast<jlong>(offset) > capacity - length) {
        Ops::fail(env, -EINVAL, nullptr);
        return -1;
    }
    if (!length)
        return 0;
    return bridge_pread_checked<Ops>(env, conn, file, static_cast<uint8_t *>(addr) + offset, length,
                                     position);
}

template <typename Ops> inline void bridge_close_file(JNIEnv *env, jlong pointer, jlong handle) {
    auto *conn = from_pointer<Ops>(env, pointer);
    if (!conn || env->ExceptionCheck())
        return;
    auto *file = reinterpret_cast<typename Ops::Fh *>(static_cast<intptr_t>(handle));
    if (conn->remove_file(file)) {
        const bool was_broken = conn->transport_broken;
        if (!was_broken || !Ops::kSkipIoOnBroken) {
            if (was_broken)
                Ops::prepare_close(conn->ctx);
            const int status = Ops::close_file(conn->ctx, file);
            if (status < 0) {
                conn->transport_broken = true;
                Ops::fail(env, status, conn->ctx);
            }
        }
    }
}

template <typename Ops> inline void bridge_close(jlong pointer) {
    if (!pointer)
        return;
    auto *conn = reinterpret_cast<typename Ops::Conn *>(static_cast<intptr_t>(pointer));
    Ops::prepare_close(conn->ctx);
    if (!conn->transport_broken || !Ops::kSkipIoOnBroken) {
        for (size_t i = 0; i < conn->file_count; ++i)
            Ops::close_file(conn->ctx, conn->files[i]);
    }
    // Always destroy the native transport context BEFORE freeing read_buffer so any queued
    // in-flight iov referencing read_buffer is torn down while the allocation is still live.
    Ops::destroy_context(conn->ctx, conn->transport_broken);
    free(conn->files);
    free(conn->read_buffer);
    free(conn);
}
} // namespace whisp_fs

#endif // WHISP_NATIVE_FS_BRIDGE_HPP
