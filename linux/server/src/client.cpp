#include "client.h"

#include <dirent.h>
#include <unistd.h>

#include <chrono>
#include <filesystem>
#include <fstream>
#include <thread>

#include "ocl/ipc.h"
#include "ocl/wifi.h"
#include "steamvr.h"

namespace ocl::server {
namespace {

constexpr const char* kUsbRules = "70-opencardboardlink-usb.rules";
constexpr const char* kJoyConRules = "71-opencardboardlink-joycon.rules";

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

}  // namespace

std::unique_ptr<Server> make_server(const Options& options, std::string& error) {
    Server::Parts parts;
    if (!options.test_pattern) {
        parts.listener = ipc::Listener::open(error);
        if (!parts.listener) return nullptr;
    }
    parts.connector = options.port != 0 ? make_loopback_connector(options.port) : make_usb_connector();
    if (!parts.connector) {
        error = "Cannot use USB on this PC";
        return nullptr;
    }
    if (options.config.wifi && !wifi_directory().empty())
        parts.wifi = make_wifi_host({.directory = wifi_directory(), .port = options.config.wifi_port,
                                     .loopback = options.port != 0});
    if (options.config.joycons) parts.joycons = make_joycons(options.config.joycon);
    parts.make_encoder = make_video_encoder;
    return std::make_unique<Server>(std::move(parts), options.config,
                                    Server::Extras{.verbose = options.verbose, .test_noise = options.test_noise, .timing = {}});
}

std::vector<Check> check_pc(const Config& config, bool client_runs) {
    using State = Check::State;
    using Fix = Check::Fix;
    std::vector<Check> checks;
    const auto report = [&](bool good, const char* what, const std::string& text, Fix fix = Fix::None) {
        checks.push_back({good ? State::Good : State::Missing, what, text, good ? Fix::None : fix});
    };
    const auto note = [&](const char* what, const std::string& text, Fix fix = Fix::None) {
        checks.push_back({State::Note, what, text, fix});
    };

    const UsbPhones phones = find_phones();
    const bool usb_rules = rules_installed(kUsbRules);
    if (phones.denied > 0) {
        report(false, "Phone",
               usb_rules ? "no permission to open it. Unplug the phone and plug it in again"
                         : "no permission to open it. Install 70-opencardboardlink-usb.rules, see linux/README.md",
               usb_rules ? Fix::None : Fix::InstallRules);
    } else if (phones.found > 0) {
        report(true, "Phone", "found, and this user may open it");
    } else {
        note("Phone", "none recognized on USB. Plug it in and turn on file transfer if it should be there");
    }
    if (phones.denied == 0 && phones.found == 0) {
        report(usb_rules, "udev USB",
               usb_rules ? "rules installed" : "70-opencardboardlink-usb.rules is not installed, see linux/README.md",
               Fix::InstallRules);
    }

    std::string error;
    const VideoSettings settings{.width = 2560, .height = 1440, .fps = 60, .bitrate_kbps = 40000,
                                 .backend = config.encoder, .vaapi_device = config.vaapi_device};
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
    else report(false, "Driver", "not registered with SteamVR. Run: opencardboardlink install-driver", Fix::InstallDriver);

    if (!client_runs) {
        const std::unique_ptr<ipc::Listener> listener = ipc::Listener::open(error);
        note("Client", listener ? "not running" : error);
    }

    const size_t paired = paired_phones(wifi_directory());
    note("Wi-Fi", !config.wifi  ? "turned off"
                  : paired == 0 ? "no phone is paired. Connect it by cable once, and choose it in the app"
                                : std::to_string(paired) + " paired, port " + std::to_string(config.wifi_port) +
                                      " (TCP and UDP) must be open in this PC's firewall");

    if (config.joycons) {
        if (!rules_installed(kJoyConRules))
            note("Joy-Cons", "71-opencardboardlink-joycon.rules is not installed, see linux/README.md", Fix::InstallRules);
        if (!client_runs) {
            if (const auto joycons = make_joycons(config.joycon)) {
                std::this_thread::sleep_for(std::chrono::seconds(3));  // it looks for them on its own thread
                note("Joy-Cons", joycons->status());
            }
        }
    }
    return checks;
}

std::vector<std::string> find_rules() {
    namespace fs = std::filesystem;
    std::error_code error;
    const fs::path program = fs::read_symlink("/proc/self/exe", error);
    const fs::path installed = program.parent_path() / "../lib/udev/rules.d", source = OCL_SOURCE_DIR;
    std::vector<std::string> found;
    for (const auto& [name, module] : {std::pair{kUsbRules, "transport"}, std::pair{kJoyConRules, "joycon"}}) {
        for (const fs::path& path : {installed / name, source / module / name}) {
            if (!fs::is_regular_file(path, error)) continue;
            found.push_back(fs::weakly_canonical(path, error).string());
            break;
        }
    }
    return found.size() == 2 ? found : std::vector<std::string>{};
}

}  // namespace ocl::server
