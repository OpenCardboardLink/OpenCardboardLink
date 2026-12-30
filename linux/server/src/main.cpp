#include <dirent.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <thread>

#include "config.h"
#include "ocl/ipc.h"
#include "ocl/log.h"
#include "ocl/wifi.h"
#include "server.h"
#include "steamvr.h"

using namespace ocl;
using namespace ocl::server;

namespace {

std::atomic<bool> g_stop{false};
static_assert(std::atomic<bool>::is_always_lock_free);  // so that the signal handler may set it

void on_signal(int) { g_stop = true; }

bool any_file(const std::vector<std::string>& paths) {
    for (const auto& p : paths) {
        if (access(p.c_str(), F_OK) == 0) return true;
    }
    return false;
}

bool rules_installed(const std::string& name) {
    return any_file({"/etc/udev/rules.d/" + name, "/run/udev/rules.d/" + name, "/usr/lib/udev/rules.d/" + name,
                     "/lib/udev/rules.d/" + name, "/usr/local/lib/udev/rules.d/" + name});
}

std::string read_line(const std::string& path) {
    std::ifstream file(path);
    std::string line;
    std::getline(file, line);
    return line;
}

/** Android devices that are plugged in: an adb or accessory interface, or a Google accessory ID. */
struct UsbPhones {
    int found = 0, denied = 0;
};

UsbPhones find_phones() {
    UsbPhones phones;
    const std::string base = "/sys/bus/usb/devices/";
    DIR* directory = opendir(base.c_str());
    if (!directory) return phones;
    std::vector<std::string> names;
    while (const dirent* entry = readdir(directory)) names.emplace_back(entry->d_name);
    closedir(directory);
    for (const auto& name : names) {
        const std::string vendor = read_line(base + name + "/idVendor"),
                          product = read_line(base + name + "/idProduct");
        if (vendor.empty()) continue;
        bool phone = vendor == "18d1" && product.starts_with("2d0");
        for (const auto& interface : names) {
            if (!interface.starts_with(name + ":")) continue;
            const std::string dir = base + interface + "/";
            const std::string kind = read_line(dir + "bInterfaceClass") + read_line(dir + "bInterfaceSubClass") +
                                     read_line(dir + "bInterfaceProtocol");
            // adb, file transfer, and file transfer before Android 8 by its name
            phone = phone || kind == "ff4201" || kind == "060101" || read_line(dir + "interface") == "MTP";
        }
        if (!phone) continue;
        ++phones.found;
        const int bus = std::atoi(read_line(base + name + "/busnum").c_str());
        const int device = std::atoi(read_line(base + name + "/devnum").c_str());
        char node[64];
        std::snprintf(node, sizeof node, "/dev/bus/usb/%03d/%03d", bus, device);
        if (access(node, R_OK | W_OK) != 0) ++phones.denied;
    }
    return phones;
}

/** Changes nothing on the PC or the phone. */
int status_check(const Config& config) {
    bool all_well = true;
    const auto report = [&](bool good, const char* what, const std::string& text) {
        std::printf("%-8s %-10s %s\n", good ? "ok" : "MISSING", what, text.c_str());
        all_well = all_well && good;
    };
    const auto note = [](const char* what, const std::string& text) {
        std::printf("%-8s %-10s %s\n", "-", what, text.c_str());
    };

    const UsbPhones phones = find_phones();
    const bool usb_rules = rules_installed("70-opencardboardlink-usb.rules");
    if (phones.denied > 0) {
        report(false, "Phone",
               usb_rules ? "no permission to open it. Unplug the phone and plug it in again"
                         : "no permission to open it. Install 70-opencardboardlink-usb.rules, see linux/README.md");
    } else if (phones.found > 0) {
        report(true, "Phone", "found, and this user may open it");
    } else {
        note("Phone", "none recognized on USB. Plug it in and turn on file transfer if it should be there");
    }
    if (phones.denied == 0 && phones.found == 0) {
        report(usb_rules, "udev USB",
               usb_rules ? "rules installed" : "70-opencardboardlink-usb.rules is not installed, see linux/README.md");
    }

    std::string error;
    VideoSettings settings{.width = 2560, .height = 1440, .fps = 60, .bitrate_kbps = 40000, .backend = config.encoder,
                           .vaapi_device = config.vaapi_device};
    if (const auto encoder = make_video_encoder(settings, error)) {
        const bool software = encoder->settings().backend == VideoBackend::Software;
        report(true, "Encoder",
               std::string(encoder->name()) +
                   (software ? ", which uses the CPU and may be too slow for 2560x1440 at 60 fps" : ""));
    } else {
        report(false, "Encoder", error);
    }

    const SteamVrPaths steamvr = find_steamvr();
    if (steamvr.runtime.empty()) {
        report(false, "SteamVR",
               steamvr.file_exists ? "not found where " + steamvr.file + " says"
                                   : "not found: there is no " + steamvr.file + ". Install it and start it once");
    } else {
        report(true, "SteamVR", steamvr.runtime);
    }
    const std::string driver = find_driver_directory();
    if (driver.empty()) report(false, "Driver", "not found next to this program");
    else if (is_registered(steamvr, driver)) report(true, "Driver", "registered: " + driver);
    else report(false, "Driver", "not registered with SteamVR. Run: opencardboardlink install-driver");

    std::unique_ptr<ipc::Listener> listener = ipc::Listener::open(error);
    note("Client", listener ? "not running" : error);

    const size_t paired = paired_phones(wifi_directory());
    note("Wi-Fi", !config.wifi  ? "turned off"
                  : paired == 0 ? "no phone is paired. Connect it by cable once, and choose it in the app"
                                : std::to_string(paired) + " paired, port " + std::to_string(config.wifi_port) +
                                      " (TCP and UDP) must be open in this PC's firewall");

    if (config.joycons) {
        const bool joycon_rules = rules_installed("71-opencardboardlink-joycon.rules");
        if (!joycon_rules) note("Joy-Cons", "71-opencardboardlink-joycon.rules is not installed, see linux/README.md");
        if (const auto joycons = make_joycons(config.joycon)) {
            std::this_thread::sleep_for(std::chrono::seconds(3));  // it looks for them on its own thread
            note("Joy-Cons", joycons->status());
        }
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

    Server::Parts parts;
    if (!options.test_pattern) {
        std::string error;
        parts.listener = ipc::Listener::open(error);
        if (!parts.listener) {
            log("%s", error.c_str());
            return 1;
        }
    }
    parts.connector = options.port != 0 ? make_loopback_connector(options.port) : make_usb_connector();
    if (!parts.connector) {
        log("Cannot use USB on this PC");
        return 1;
    }
    if (options.config.wifi && !wifi_directory().empty())
        parts.wifi = make_wifi_host({.directory = wifi_directory(), .port = options.config.wifi_port,
                                     .loopback = options.port != 0});
    if (options.config.joycons) parts.joycons = make_joycons(options.config.joycon);
    parts.make_encoder = make_video_encoder;
    {
        Server server(std::move(parts), options.config,
                      {.verbose = options.verbose, .test_noise = options.test_noise, .timing = {}});
        log("OpenCardboardLink %s. Press Ctrl+C to quit.", OCL_VERSION);
        server.run(g_stop);
    }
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
