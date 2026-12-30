#include "client.h"

#include <chrono>
#include <thread>

#include "ocl/ipc.h"
#include "ocl/wifi.h"
#include "pc.h"
#include "steamvr.h"

namespace ocl::server {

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

    for (Check& check : check_usb()) checks.push_back(std::move(check));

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
        for (Check& check : check_joycon_access()) checks.push_back(std::move(check));
        if (!client_runs) {
            if (const auto joycons = make_joycons(config.joycon)) {
                std::this_thread::sleep_for(std::chrono::seconds(3));  // it looks for them on its own thread
                note("Joy-Cons", joycons->status());
            }
        }
    }
    return checks;
}

}  // namespace ocl::server
