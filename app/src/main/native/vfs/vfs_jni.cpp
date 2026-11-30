#include "pack_reader.h"
#include "vfs_hooks.h"

#include <android/log.h>
#include <climits>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <string>
#include <vector>

#define JNI_TAG "MaaVfsJni"
#define JLOGE(...) __android_log_print(ANDROID_LOG_ERROR, JNI_TAG, __VA_ARGS__)

namespace {

std::string FromJString(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

bool FromJByteArray(JNIEnv *env, jbyteArray arr, std::string &out) {
    if (!arr) {
        out.clear();
        return false;
    }
    const jsize len = env->GetArrayLength(arr);
    if (len < 0) {
        out.clear();
        return false;
    }
    out.resize(static_cast<size_t>(len));
    if (len > 0) {
        env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte *>(out.data()));
        if (env->ExceptionCheck()) {
            out.clear();
            return false;
        }
    }
    return true;
}

jbyteArray ToJByteArray(JNIEnv *env, const uint8_t *data, size_t len) {
    if (len > static_cast<size_t>(INT32_MAX)) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(len));
    if (!out) return nullptr;
    if (len > 0) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(len),
                                reinterpret_cast<const jbyte *>(data));
    }
    return out;
}

void AppendU8(std::vector<uint8_t> &buf, uint8_t v) {
    buf.push_back(v);
}

void AppendU32Le(std::vector<uint8_t> &buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

void AppendU64Le(std::vector<uint8_t> &buf, uint64_t v) {
    for (int i = 0; i < 8; ++i) {
        buf.push_back(static_cast<uint8_t>((v >> (i * 8)) & 0xFFu));
    }
}

void AppendBytes(std::vector<uint8_t> &buf, const char *data, size_t len) {
    if (len == 0) return;
    const auto *p = reinterpret_cast<const uint8_t *>(data);
    buf.insert(buf.end(), p, p + len);
}

jlong BoxArchive(std::shared_ptr<maavfs::PackArchive> arc) {
    if (!arc) return 0;
    return reinterpret_cast<jlong>(new std::shared_ptr<maavfs::PackArchive>(std::move(arc)));
}

std::shared_ptr<maavfs::PackArchive> UnboxArchive(jlong handle) {
    if (handle == 0) return {};
    return *reinterpret_cast<const std::shared_ptr<maavfs::PackArchive> *>(handle);
}

jboolean nativeInit(JNIEnv *env, jclass,
                    jint baseApkFd,
                    jlong basePackOffset,
                    jlong basePackSize,
                    jstring jOverlayPackPath,
                    jstring jDebugDir,
                    jstring jCacheDir) {
    if (baseApkFd < 0 || basePackOffset < 0 || basePackSize <= 0) {
        return JNI_FALSE;
    }
    const bool ok = maavfs::InitVfs(
            static_cast<int>(baseApkFd),
            static_cast<uint64_t>(basePackOffset),
            static_cast<uint64_t>(basePackSize),
            FromJString(env, jOverlayPackPath),
            FromJString(env, jDebugDir),
            FromJString(env, jCacheDir));
    return ok ? JNI_TRUE : JNI_FALSE;
}

jlong nativePackOpenFd(JNIEnv *, jclass, jint fd, jlong offset, jlong size) {
    if (fd < 0 || offset < 0 || size <= 0) return 0;
    return BoxArchive(maavfs::PackArchive::OpenFromFd(
            static_cast<int>(fd),
            static_cast<uint64_t>(offset),
            static_cast<uint64_t>(size)));
}

jlong nativePackOpenFile(JNIEnv *env, jclass, jbyteArray jPathUtf8) {
    std::string path;
    if (!FromJByteArray(env, jPathUtf8, path) || path.empty()) return 0;
    if (path.find('\0') != std::string::npos) return 0;
    return BoxArchive(maavfs::PackArchive::OpenFile(path));
}

void nativePackClose(JNIEnv *, jclass, jlong handle) {
    if (handle == 0) return;
    delete reinterpret_cast<std::shared_ptr<maavfs::PackArchive> *>(handle);
}

jbyteArray nativePackVersion(JNIEnv *env, jclass, jlong handle) {
    auto arc = UnboxArchive(handle);
    if (!arc) return nullptr;
    const std::string_view v = arc->Version();
    return ToJByteArray(env, reinterpret_cast<const uint8_t *>(v.data()), v.size());
}

jbyteArray nativePackOverlayRead(JNIEnv *env, jclass,
                                 jlong baseHandle,
                                 jlong overlayHandle,
                                 jbyteArray jRelPathUtf8) {
    if (baseHandle == 0 && overlayHandle == 0) return nullptr;
    std::string rel;
    if (!FromJByteArray(env, jRelPathUtf8, rel)) return nullptr;

    maavfs::PackOverlay overlay;
    overlay.SetArchives(UnboxArchive(baseHandle), UnboxArchive(overlayHandle));
    const auto res = overlay.LookupFile(rel);
    if (!res.found || !res.archive) return nullptr;
    if (res.entry.raw_size > static_cast<uint64_t>(INT32_MAX)) return nullptr;
    if (res.entry.raw_size == 0) return env->NewByteArray(0);

    std::vector<uint8_t> buf;
    if (!res.archive->ReadFileAlloc(res.entry, buf)) return nullptr;
    return ToJByteArray(env, buf.data(), buf.size());
}

jbyteArray nativePackOverlayList(JNIEnv *env, jclass,
                                 jlong baseHandle,
                                 jlong overlayHandle,
                                 jbyteArray jRelDirUtf8) {
    if (baseHandle == 0 && overlayHandle == 0) return nullptr;
    std::string rel;
    if (!FromJByteArray(env, jRelDirUtf8, rel)) return nullptr;

    maavfs::PackOverlay overlay;
    overlay.SetArchives(UnboxArchive(baseHandle), UnboxArchive(overlayHandle));
    std::vector<maavfs::DirListItem> items;
    if (!overlay.ListDir(rel, items)) return nullptr;

    size_t total = 4;
    for (const auto &item : items) {
        total += 1 + 4 + item.name.size();
    }
    std::vector<uint8_t> buf;
    buf.reserve(total);
    AppendU32Le(buf, static_cast<uint32_t>(items.size()));
    for (const auto &item : items) {
        AppendU8(buf, item.is_dir ? 1u : 0u);
        AppendU32Le(buf, static_cast<uint32_t>(item.name.size()));
        AppendBytes(buf, item.name.data(), item.name.size());
    }
    return ToJByteArray(env, buf.data(), buf.size());
}

jbyteArray nativePackExportMeta(JNIEnv *env, jclass, jlong handle) {
    auto arc = UnboxArchive(handle);
    if (!arc) return nullptr;

    const uint32_t count = arc->EntryCount();
    size_t total = 4;
    for (uint32_t i = 0; i < count; ++i) {
        const auto &e = arc->FileEntryAt(i);
        total += 4u + e.path_len + 8u + 8u + 4u + 4u + 1u + 1u;
    }
    std::vector<uint8_t> buf;
    buf.reserve(total);
    AppendU32Le(buf, count);
    for (uint32_t i = 0; i < count; ++i) {
        const auto &e = arc->FileEntryAt(i);
        const std::string_view p = arc->GetString(e.path_off, e.path_len);
        AppendU32Le(buf, static_cast<uint32_t>(p.size()));
        AppendBytes(buf, p.data(), p.size());
        AppendU64Le(buf, e.data_offset);
        AppendU64Le(buf, e.raw_size);
        AppendU32Le(buf, e.comp_size);
        AppendU32Le(buf, e.crc32);
        AppendU8(buf, e.codec);
        AppendU8(buf, e.flags);
    }
    return ToJByteArray(env, buf.data(), buf.size());
}

jbyteArray nativePackWhiteouts(JNIEnv *env, jclass, jlong handle) {
    auto arc = UnboxArchive(handle);
    if (!arc) return nullptr;

    const uint32_t count = arc->WhiteoutCount();
    size_t total = 4;
    for (uint32_t i = 0; i < count; ++i) {
        total += 4u + arc->WhiteoutAt(i).size();
    }
    std::vector<uint8_t> buf;
    buf.reserve(total);
    AppendU32Le(buf, count);
    for (uint32_t i = 0; i < count; ++i) {
        const std::string_view w = arc->WhiteoutAt(i);
        AppendU32Le(buf, static_cast<uint32_t>(w.size()));
        AppendBytes(buf, w.data(), w.size());
    }
    return ToJByteArray(env, buf.data(), buf.size());
}

static JNINativeMethod gVfsMethods[] = {
        {"nativeInit",      "(IJJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z", reinterpret_cast<void *>(nativeInit)},
        {"packOpenFd",      "(IJJ)J",                                                       reinterpret_cast<void *>(nativePackOpenFd)},
        {"packOpenFile",    "([B)J",                                                        reinterpret_cast<void *>(nativePackOpenFile)},
        {"packClose",       "(J)V",                                                         reinterpret_cast<void *>(nativePackClose)},
        {"packVersion",     "(J)[B",                                                        reinterpret_cast<void *>(nativePackVersion)},
        {"packOverlayRead", "(JJ[B)[B",                                                     reinterpret_cast<void *>(nativePackOverlayRead)},
        {"packOverlayList", "(JJ[B)[B",                                                     reinterpret_cast<void *>(nativePackOverlayList)},
        {"packExportMeta",  "(J)[B",                                                        reinterpret_cast<void *>(nativePackExportMeta)},
        {"packWhiteouts",   "(J)[B",                                                        reinterpret_cast<void *>(nativePackWhiteouts)},
};

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass("com/aliothmoon/maameow/vfs/NativeVfsLib");
    if (!cls) {
        JLOGE("FindClass(NativeVfsLib) failed");
        return JNI_ERR;
    }
    if (env->RegisterNatives(cls, gVfsMethods,
                             static_cast<jint>(sizeof(gVfsMethods) / sizeof(gVfsMethods[0]))) < 0) {
        JLOGE("RegisterNatives(NativeVfsLib) failed");
        env->DeleteLocalRef(cls);
        return JNI_ERR;
    }
    env->DeleteLocalRef(cls);
    return JNI_VERSION_1_6;
}
