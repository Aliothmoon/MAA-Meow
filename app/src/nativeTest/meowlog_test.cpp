#include "meowlog.h"
#include "test_main.h"

#include <android/api-level.h>
#include <android/log.h>
#include <cstdio>
#include <cstring>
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
        // OriginOS 默认 log.tag=E，用 ERROR 避开前置过滤
        __android_log_print(ANDROID_LOG_ERROR, tag, "hooked_liblog_payload");
    }

    const std::string log_path = std::string(dir) + "/test.log";
    const std::string content = ReadAll(log_path);
    CHECK(content.find("direct_entry_payload") != std::string::npos);
    if (must_hook) {
        CHECK(content.find("hooked_liblog_payload") != std::string::npos);
    }

    unlink(log_path.c_str());
    rmdir(dir);
}

TEST_MAIN()
