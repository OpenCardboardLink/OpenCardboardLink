#pragma once

#include <cmath>
#include <cstdio>
#include <functional>
#include <string>
#include <utility>
#include <vector>

/**
 * A few lines in place of a test framework. In each test program:
 *   TEST(name) { CHECK(a == b); CHECK_NEAR(x, y, 1e-4); }
 *   TEST_MAIN()
 */
namespace ocl::test {

inline std::vector<std::pair<std::string, std::function<void()>>>& cases() {
    static std::vector<std::pair<std::string, std::function<void()>>> all;
    return all;
}

inline int& failures() {
    static int count = 0;
    return count;
}

struct Register {
    Register(const char* name, std::function<void()> run) { cases().emplace_back(name, std::move(run)); }
};

inline void fail(const char* file, int line, const std::string& what) {
    std::fprintf(stderr, "%s:%d: %s\n", file, line, what.c_str());
    ++failures();
}

inline int run_all() {
    for (auto& [name, run] : cases()) {
        const int before = failures();
        run();
        std::printf("%s %s\n", failures() == before ? "ok  " : "FAIL", name.c_str());
    }
    return failures() == 0 ? 0 : 1;
}

}  // namespace ocl::test

#define TEST(name)                                                        \
    static void test_##name();                                            \
    static const ocl::test::Register register_##name{#name, test_##name}; \
    static void test_##name()
#define CHECK(condition)                                                       \
    do {                                                                       \
        if (!(condition)) ocl::test::fail(__FILE__, __LINE__, "" #condition);  \
    } while (0)
#define CHECK_NEAR(a, b, tolerance)                                                                           \
    do {                                                                                                      \
        const double check_a = static_cast<double>(a), check_b = static_cast<double>(b);                      \
        if (!(std::fabs(check_a - check_b) <= (tolerance)))                                                   \
            ocl::test::fail(__FILE__, __LINE__,                                                               \
                            #a " = " + std::to_string(check_a) + ", expected " + std::to_string(check_b));    \
    } while (0)
#define TEST_MAIN() \
    int main() { return ocl::test::run_all(); }
