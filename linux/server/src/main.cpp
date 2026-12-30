#include <signal.h>

#include <atomic>
#include <cstdio>

#include "client.h"
#include "ocl/log.h"
#include "ocl/wifi.h"
#include "steamvr.h"

using namespace ocl;
using namespace ocl::server;

namespace {

std::atomic<bool> g_stop{false};
static_assert(std::atomic<bool>::is_always_lock_free);  // so that the signal handler may set it

void on_signal(int) { g_stop = true; }

/** Changes nothing on the PC or the phone. */
int status_check(const Config& config) {
    bool all_well = true;
    for (const Check& check : check_pc(config, false)) {
        const char* state = check.state == Check::State::Good ? "ok" : check.state == Check::State::Missing ? "MISSING" : "-";
        std::printf("%-8s %-10s %s\n", state, check.what.c_str(), check.text.c_str());
        all_well = all_well && check.state != Check::State::Missing;
    }
    std::fflush(stdout);
    return all_well ? 0 : 1;
}

int change_driver(const Options& options, bool add) {
    const std::string directory = options.driver_directory.empty() ? find_driver_directory() : options.driver_directory;
    if (directory.empty()) {
        log("The driver was not found next to this program. Give its directory: opencardboardlink %s DIR",
            add ? "install-driver" : "uninstall-driver");
        return 1;
    }
    const std::string problem = register_driver(directory, add);
    if (!problem.empty()) {
        log("%s", problem.c_str());
        return 1;
    }
    log("%s %s. Restart SteamVR if it is running.", add ? "SteamVR now loads" : "SteamVR no longer loads",
        directory.c_str());
    return 0;
}

int run(const Options& options) {
    struct sigaction action = {};
    action.sa_handler = on_signal;
    action.sa_flags = static_cast<int>(SA_RESETHAND);  // a second Ctrl+C ends the program at once
    sigemptyset(&action.sa_mask);
    sigaction(SIGINT, &action, nullptr);
    sigaction(SIGTERM, &action, nullptr);
    signal(SIGPIPE, SIG_IGN);

    std::string error;
    auto server = make_server(options, error);
    if (!server) {
        log("%s", error.c_str());
        return 1;
    }
    log("OpenCardboardLink %s. Press Ctrl+C to quit.", OCL_VERSION);
    server->run(g_stop);
    server.reset();
    log("Closed");
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    Options options;
    const auto errors = parse_command_line({argv + 1, argv + argc}, options);
    if (!errors.empty()) {
        for (const auto& e : errors) log("%s", e.c_str());
        log("See opencardboardlink --help");
        return 2;
    }
    switch (options.command) {
        case Options::Command::Run: return run(options);
        case Options::Command::InstallDriver: return change_driver(options, true);
        case Options::Command::UninstallDriver: return change_driver(options, false);
        case Options::Command::ForgetPhones:
            if (!forget_phones(wifi_directory())) {
                log("Cannot delete the list of phones in %s", wifi_directory().c_str());
                return 1;
            }
            log("No phone may connect over Wi-Fi any more, until it is paired again");
            return 0;
        case Options::Command::Check: return status_check(options.config);
        case Options::Command::Version: std::printf("opencardboardlink %s\n", OCL_VERSION); return 0;
        case Options::Command::Help: break;
    }
    std::fputs(usage(), stdout);
    return 0;
}
