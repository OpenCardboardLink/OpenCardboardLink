#pragma once

#include <cstdarg>
#include <cstdio>

#ifdef __MINGW32__
#define OCL_PRINTF gnu_printf
#else
#define OCL_PRINTF printf
#endif

namespace ocl {

/** Where log lines go. Defaults to stderr; the SteamVR driver replaces it. Set it before starting threads. */
using LogSink = void (*)(const char* line);

inline LogSink& log_sink() {
    static LogSink sink = [](const char* line) { std::fprintf(stderr, "%s\n", line); };
    return sink;
}

/** Do not log serial numbers, screen contents or anything else that identifies the user or their devices. */
[[gnu::format(OCL_PRINTF, 1, 2)]] inline void log(const char* format, ...) {
    char line[512];
    va_list args;
    va_start(args, format);
    std::vsnprintf(line, sizeof line, format, args);
    va_end(args);
    log_sink()(line);
}

}  // namespace ocl
