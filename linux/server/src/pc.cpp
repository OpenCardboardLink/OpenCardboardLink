#include "pc.h"

#include <dirent.h>
#include <signal.h>
#include <spawn.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fstream>

extern char** environ;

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

bool executable(const std::string& path) {
    std::error_code error;
    return std::filesystem::is_regular_file(path, error) && access(path.c_str(), X_OK) == 0;
}

void (*g_stop)() = nullptr;

}  // namespace

std::filesystem::path program_path() {
    std::error_code error;
    const auto path = std::filesystem::read_symlink("/proc/self/exe", error);
    return error ? std::filesystem::path{} : path;
}

std::string config_home() {
    if (const char* xdg = std::getenv("XDG_CONFIG_HOME"); xdg && xdg[0] == '/') return xdg;
    if (const char* home = std::getenv("HOME"); home && home[0] == '/') return std::string(home) + "/.config";
    return {};
}

std::string run_program(const std::vector<std::string>& arguments, const std::string& library_path) {
    std::vector<std::string> environment;
    std::string libraries = library_path;
    for (char** e = environ; *e; ++e) {
        if (std::strncmp(*e, "LD_LIBRARY_PATH=", 16) == 0) {
            if ((*e)[16] != '\0') libraries += ":" + std::string(*e + 16);
        } else {
            environment.emplace_back(*e);
        }
    }
    environment.push_back("LD_LIBRARY_PATH=" + libraries);
    std::vector<char*> argv, envp;
    for (const auto& a : arguments) argv.push_back(const_cast<char*>(a.c_str()));
    for (auto& e : environment) envp.push_back(e.data());
    argv.push_back(nullptr);
    envp.push_back(nullptr);

    pid_t pid = 0;
    if (const int error = posix_spawn(&pid, argv[0], nullptr, nullptr, argv.data(), envp.data()); error != 0) {
        return "cannot run " + arguments[0] + ": " + std::strerror(error);
    }
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return "lost track of " + arguments[0];
    }
    if (WIFEXITED(status) && WEXITSTATUS(status) == 0) return {};
    return arguments[0] + (WIFEXITED(status) ? " failed with exit code " + std::to_string(WEXITSTATUS(status))
                                             : std::string(" crashed"));
}

std::string find_vrpathreg(const std::string& runtime) {
    for (const char* name : {"/bin/linux64/vrpathreg", "/bin/vrpathreg.sh"}) {
        if (executable(runtime + name)) return runtime + name;
    }
    return {};
}

std::vector<Check> check_usb() {
    using State = Check::State;
    using Fix = Check::Fix;
    std::vector<Check> checks;
    const auto report = [&](bool good, const char* what, const std::string& text, Fix fix = Fix::None) {
        checks.push_back({good ? State::Good : State::Missing, what, text, good ? Fix::None : fix});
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
        checks.push_back({State::Note, "Phone", "none recognized on USB. Plug it in and turn on file transfer if it should be there"});
    }
    if (phones.denied == 0 && phones.found == 0) {
        report(usb_rules, "udev USB",
               usb_rules ? "rules installed" : "70-opencardboardlink-usb.rules is not installed, see linux/README.md",
               Fix::InstallRules);
    }
    return checks;
}

std::vector<Check> check_joycon_access() {
    if (rules_installed(kJoyConRules)) return {};
    return {{Check::State::Note, "Joy-Cons", "71-opencardboardlink-joycon.rules is not installed, see linux/README.md",
             Check::Fix::InstallRules}};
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

std::vector<std::string> report_command() {
    std::error_code error;
    const std::string script = OCL_SOURCE_DIR "/report.sh";
    if (!std::filesystem::is_regular_file(script, error)) return {};
    return {"/bin/sh", script};
}

void prepare_program(void (*stop)()) {
    g_stop = stop;
    struct sigaction action = {};
    action.sa_handler = [](int) { g_stop(); };
    action.sa_flags = static_cast<int>(SA_RESETHAND);  // a second Ctrl+C ends the program at once
    sigemptyset(&action.sa_mask);
    sigaction(SIGINT, &action, nullptr);
    sigaction(SIGTERM, &action, nullptr);
    signal(SIGPIPE, SIG_IGN);
}

}  // namespace ocl::server
