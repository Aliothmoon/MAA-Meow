#include "meowlog.h"
#include "test_main.h"

#include <android/api-level.h>
#include <android/log.h>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <sstream>
#include <string>
#include <sys/system_properties.h>
#include <unistd.h>

namespace {

std::string GetProp(const char *key) {
    char buf[PROP_VALUE_MAX] = {};
    int n = __system_property_get(key, buf);
    return n > 0 ? std::string(buf, static_cast<size_t>(n)) : std::string();
}

const char *CompiledAbi() {
#if defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__arm__)
    return "armeabi-v7a";
#elif defined(__x86_64__)
    return "x86_64";
#elif defined(__i386__)
    return "x86";
#else
    return "";
#endif
}

using SetMinFn = int32_t (*)(int32_t);
using GetMinFn = int32_t (*)();
using IsLoggableFn = int (*)(int, const char *, int);

template<typename T>
T Sym(const char *name) {
    return reinterpret_cast<T>(dlsym(RTLD_DEFAULT, name));
}

std::string ReadAll(const std::string &path) {
    std::ifstream in(path);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

}  // namespace

TEST(HookRespectsNativeBridgeAndDirectWriteWorks) {
    char dir[] = "/data/local/tmp/meowlog_test_XXXXXX";
    CHECK(mkdtemp(dir) != nullptr);

    const auto set_min = Sym<SetMinFn>("__android_log_set_minimum_priority");
    const auto get_min = Sym<GetMinFn>("__android_log_get_minimum_priority");
    const auto is_loggable = Sym<IsLoggableFn>("__android_log_is_loggable");
    const bool blocked = is_loggable && !is_loggable(ANDROID_LOG_INFO, "MeowLog", ANDROID_LOG_VERBOSE);

    const bool ok = meowlog::InitPath(dir, "test", "log", 64 * 1024, 2,
                                      ANDROID_LOG_INFO, 0, true);
    CHECK(ok);

    const int api = android_get_device_api_level();
    const std::string primary_abi = GetProp("ro.product.cpu.abi");
    const std::string bridge = GetProp("ro.dalvik.vm.native.bridge");
    const bool has_bridge = !bridge.empty() && bridge != "0";
    const bool is_native_abi = !primary_abi.empty() && primary_abi == CompiledAbi();

    const bool must_hook = (api >= 30) && (!has_bridge || is_native_abi);
    const bool must_skip = (api < 30) || (has_bridge && !is_native_abi);
    if (must_hook) CHECK(meowlog::IsLiblogHooked());
    if (must_skip) CHECK(!meowlog::IsLiblogHooked());

    const char *tag = "MeowTest";
    const char *direct_msg = "direct_entry_payload";
    meowlog::WriteEntry(LOG_ID_MAIN, ANDROID_LOG_WARN,
                        tag, std::strlen(tag), direct_msg, std::strlen(direct_msg));

    if (must_hook) {
        CHECK(set_min && get_min);
        CHECK(get_min() == (blocked ? ANDROID_LOG_INFO : ANDROID_LOG_DEFAULT));
        // OriginOS 默认 log.tag=E，INFO 也得进文件
        __android_log_print(ANDROID_LOG_INFO, tag, "hooked_liblog_payload");
        meowlog::SetMinPriority(ANDROID_LOG_WARN);
        __android_log_print(ANDROID_LOG_INFO, tag, "below_min_payload");
        __android_log_print(ANDROID_LOG_WARN, tag, "raised_min_payload");
        meowlog::SetMinPriority(ANDROID_LOG_DEBUG);
        __android_log_print(ANDROID_LOG_DEBUG, tag, "lowered_min_payload");
        // 模拟 log.tag=E，普通机型也走一遍下调分支
        set_min(ANDROID_LOG_ERROR);
        meowlog::SetMinPriority(ANDROID_LOG_VERBOSE);
        __android_log_print(ANDROID_LOG_VERBOSE, tag, "forced_lowered_payload");
        CHECK(get_min() == ANDROID_LOG_VERBOSE);
        meowlog::SetMinPriority(ANDROID_LOG_WARN);
        CHECK(get_min() == ANDROID_LOG_WARN);
    }

    const std::string log_path = std::string(dir) + "/test.log";
    const std::string content = ReadAll(log_path);
    CHECK(content.find("direct_entry_payload") != std::string::npos);
    if (must_hook) {
        CHECK(content.find("hooked_liblog_payload") != std::string::npos);
        CHECK(content.find("below_min_payload") == std::string::npos);
        CHECK(content.find("raised_min_payload") != std::string::npos);
        CHECK(content.find("lowered_min_payload") != std::string::npos);
        CHECK(content.find("forced_lowered_payload") != std::string::npos);
    }

    unlink(log_path.c_str());
    rmdir(dir);
}

TEST_MAIN()
