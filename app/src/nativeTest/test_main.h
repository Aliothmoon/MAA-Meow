#ifndef MAAMEOW_TEST_MAIN_H
#define MAAMEOW_TEST_MAIN_H

// 极简测试框架：TEST 注册、CHECK 失败记数，main 跑全部并以失败数为退出码

#include <cstdio>
#include <functional>
#include <vector>

namespace mtest {

struct Case {
    const char *name;
    std::function<void()> fn;
};

inline std::vector<Case> &Cases() {
    static std::vector<Case> cases;
    return cases;
}

inline int &Failures() {
    static int n = 0;
    return n;
}

struct Registrar {
    Registrar(const char *name, std::function<void()> fn) { Cases().push_back({name, std::move(fn)}); }
};

inline int RunAll() {
    int failed_cases = 0;
    for (auto &c: Cases()) {
        const int before = Failures();
        c.fn();
        const bool ok = Failures() == before;
        if (!ok) ++failed_cases;
        std::printf("[%s] %s\n", ok ? " OK " : "FAIL", c.name);
    }
    std::printf("%zu cases, %d failed\n", Cases().size(), failed_cases);
    return failed_cases;
}

} // namespace mtest

#define MT_CAT2(a, b) a##b
#define MT_CAT(a, b) MT_CAT2(a, b)
#define TEST(name)                                                         \
    static void name();                                                    \
    static mtest::Registrar MT_CAT(reg_, name)(#name, name);               \
    static void name()

#define CHECK(cond)                                                        \
    do {                                                                   \
        if (!(cond)) {                                                     \
            std::printf("  %s:%d CHECK(%s)\n", __FILE__, __LINE__, #cond); \
            ++mtest::Failures();                                           \
        }                                                                  \
    } while (0)

#define TEST_MAIN() \
    int main() { return mtest::RunAll(); }

#endif // MAAMEOW_TEST_MAIN_H
