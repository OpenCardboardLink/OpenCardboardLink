#include "config.h"

#include <charconv>
#include <cmath>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <optional>
#include <set>

#ifdef _WIN32
#define OCL_HARDWARE_ENCODERS "nvenc, amf, qsv"
#define OCL_CONFIG_PATH "%LOCALAPPDATA%\\opencardboardlink\\client.conf"
#else
#define OCL_HARDWARE_ENCODERS "nvenc, vaapi"
#define OCL_CONFIG_PATH "~/.config/opencardboardlink/client.conf"
#endif

namespace ocl::server {
namespace {

std::string_view trim(std::string_view s) {
    const auto first = s.find_first_not_of(" \t\r");
    if (first == std::string_view::npos) return {};
    return s.substr(first, s.find_last_not_of(" \t\r") - first + 1);
}

/** The decimal point is a point in every locale. */
std::optional<float> number(std::string_view s) {
    float value = 0;
    const auto [end, error] = std::from_chars(s.data(), s.data() + s.size(), value);
    if (error != std::errc{} || end != s.data() + s.size() || !std::isfinite(value)) return std::nullopt;
    return value;
}

std::string set_number(float& target, std::string_view value, float low, float high) {
    const auto parsed = number(value);
    if (!parsed || *parsed < low || *parsed > high) {
        char text[96];
        std::snprintf(text, sizeof text, "must be a number from %g to %g", double(low), double(high));
        return text;
    }
    target = *parsed;
    return {};
}

std::string set_switch(bool& target, std::string_view value) {
    if (value != "yes" && value != "no") return "must be yes or no";
    target = value == "yes";
    return {};
}

}  // namespace

std::string set_option(Config& config, std::string_view key, std::string_view value) {
    if (key == "bitrate_mbps") {
        if (value == "auto") {
            config.bitrate_kbps = 0;
            return {};
        }
        float mbps = 0;
        if (!set_number(mbps, value, 1, 200).empty()) return "must be auto or a number from 1 to 200";
        config.bitrate_kbps = static_cast<uint32_t>(std::lround(mbps * 1000));
    } else if (key == "codec") {
        if (value == "auto") config.codec = CodecChoice::Auto;
        else if (value == "h264") config.codec = CodecChoice::H264;
        else if (value == "h265") config.codec = CodecChoice::H265;
        else return "must be auto, h264 or h265";
    } else if (key == "encoder") {
        if (value == "auto") config.encoder = VideoBackend::Auto;
        else if (value == "nvenc") config.encoder = VideoBackend::Nvenc;
#ifdef _WIN32
        else if (value == "amf") config.encoder = VideoBackend::Amf;
        else if (value == "qsv") config.encoder = VideoBackend::Qsv;
#else
        else if (value == "vaapi") config.encoder = VideoBackend::Vaapi;
#endif
        else if (value == "software") config.encoder = VideoBackend::Software;
        else return "must be auto, " OCL_HARDWARE_ENCODERS " or software";
    } else if (key == "vaapi_device") {
        if (!value.empty() && value[0] != '/') return "must be a path such as /dev/dri/renderD128";
        config.vaapi_device = value;
    } else if (key == "eye_height_m") {
        return set_number(config.eye_height_m, value, 0, 3);
    } else if (key == "wifi") {
        return set_switch(config.wifi, value);
    } else if (key == "wifi_port") {
        float port = 0;
        if (!set_number(port, value, 1024, 65535).empty() || port != std::floor(port))
            return "must be a whole number from 1024 to 65535";
        config.wifi_port = static_cast<uint16_t>(port);
    } else if (key == "joycons") {
        return set_switch(config.joycons, value);
    } else if (key == "joycon_hand_speed") {
        return set_number(config.joycon.hand_speed, value, 0, 5);
    } else if (key == "joycon_body_speed") {
        return set_number(config.joycon.body_speed, value, 0, 5);
    } else if (key == "joycon_stick_deadzone") {
        return set_number(config.joycon.stick_deadzone, value, 0, 0.9f);
    } else if (key == "joycon_pointing_pitch_deg") {
        return set_number(config.joycon.pointing_pitch_deg, value, -90, 90);
    } else if (key == "joycon_arm_model") {
        return set_switch(config.joycon.arm_model, value);
    } else {
        return "is not a known setting";
    }
    return {};
}

std::vector<std::string> parse_config(std::string_view text, Config& config) {
    std::vector<std::string> errors;
    std::set<std::string, std::less<>> seen;
    for (int line_number = 1; !text.empty(); ++line_number) {
        const size_t end = text.find('\n');
        std::string_view line = text.substr(0, end);
        text = end == std::string_view::npos ? std::string_view{} : text.substr(end + 1);
        line = trim(line.substr(0, line.find('#')));
        if (line.empty()) continue;
        const std::string where = "line " + std::to_string(line_number) + ": ";
        const size_t equals = line.find('=');
        if (equals == std::string_view::npos) {
            errors.push_back(where + "expected \"key = value\"");
            continue;
        }
        const std::string key(trim(line.substr(0, equals)));
        if (!seen.insert(key).second) {
            errors.push_back(where + key + " is set twice");
            continue;
        }
        const std::string problem = set_option(config, key, trim(line.substr(equals + 1)));
        if (!problem.empty()) errors.push_back(where + key + " " + problem);
    }
    return errors;
}

std::vector<std::string> load_config(const std::string& path, bool missing_is_fine, Config& config) {
    std::ifstream file(path);
    if (!file) {
        if (missing_is_fine) return {};
        return {"cannot read " + path};
    }
    const std::string text{std::istreambuf_iterator<char>(file), {}};
    auto errors = parse_config(text, config);
    for (auto& e : errors) e = path + ", " + e;
    return errors;
}

std::string change_config(std::string_view text, std::string_view key, std::string_view value) {
    const std::string wanted = value.empty() ? "" : std::string(key) + " = " + std::string(value);
    std::string out;
    bool done = false;
    while (!text.empty()) {
        const size_t end = text.find('\n');
        const std::string_view line = text.substr(0, end);
        text = end == std::string_view::npos ? std::string_view{} : text.substr(end + 1);
        const std::string_view setting = line.substr(0, line.find('#'));
        const size_t equals = setting.find('=');
        if (equals == std::string_view::npos || trim(setting.substr(0, equals)) != key) {
            out.append(line) += '\n';
            continue;
        }
        const size_t comment = line.find('#');
        const std::string_view rest = comment == std::string_view::npos ? std::string_view{} : line.substr(comment);
        if (!done && !wanted.empty()) (out += wanted).append(rest.empty() ? "" : "  ").append(rest) += '\n';
        else if (!rest.empty()) out.append(rest) += '\n';
        done = true;
    }
    if (!done && !wanted.empty()) (out += wanted) += '\n';
    return out;
}

std::string config_path() {
    const std::string home = config_home();
    return home.empty() ? home : home + "/opencardboardlink/client.conf";
}

std::string wifi_directory() {
    const std::string home = config_home();
    return home.empty() ? home : home + "/opencardboardlink/wifi";
}

std::vector<std::string> parse_command_line(const std::vector<std::string>& arguments, Options& options) {
    using Command = Options::Command;
    std::vector<std::string> errors;
    std::vector<std::pair<std::string, std::string>> settings;
    std::string config_path;
    size_t i = 0;
    if (!arguments.empty() && !arguments[0].starts_with("-")) {
        const std::string& name = arguments[0];
        ++i;
        if (name == "run") options.command = Command::Run;
        else if (name == "install-driver") options.command = Command::InstallDriver;
        else if (name == "uninstall-driver") options.command = Command::UninstallDriver;
        else if (name == "forget-phones") options.command = Command::ForgetPhones;
        else if (name == "status-check") options.command = Command::Check;
        else if (name == "help") options.command = Command::Help;
        else return {"unknown command: " + name};
        const bool takes_directory =
            options.command == Command::InstallDriver || options.command == Command::UninstallDriver;
        if (takes_directory && i < arguments.size() && !arguments[i].starts_with("-"))
            options.driver_directory = arguments[i++];
    }
    for (; i < arguments.size(); ++i) {
        std::string name = arguments[i];
        if (name == "--help" || name == "-h") {
            options.command = Command::Help;
            return {};
        }
        if (name == "--version") {
            options.command = Command::Version;
            return {};
        }
        if (name == "--test-pattern") {
            options.test_pattern = true;
            continue;
        }
        if (name == "--test-noise") {
            options.test_pattern = options.test_noise = true;
            continue;
        }
        if (name == "--verbose") {
            options.verbose = true;
            continue;
        }
        if (name == "--no-wifi") {
            settings.emplace_back("wifi", "no");
            continue;
        }
        if (name == "--no-joycons") {
            settings.emplace_back("joycons", "no");
            continue;
        }
        std::string value;
        const size_t equals = name.find('=');
        const bool known = name.starts_with("--port") || name.starts_with("--bitrate") || name.starts_with("--codec") ||
                           name.starts_with("--encoder") || name.starts_with("--config");
        if (!known) {
            errors.push_back("unknown option: " + name);
            continue;
        }
        if (equals != std::string::npos) {
            value = name.substr(equals + 1);
            name.resize(equals);
        } else if (i + 1 < arguments.size()) {
            value = arguments[++i];
        } else {
            errors.push_back(name + " needs a value");
            continue;
        }
        if (name == "--port") {
            const auto port = number(value);
            if (!port || *port < 1 || *port > 65535 || *port != std::floor(*port)) {
                errors.push_back("--port must be a number from 1 to 65535");
            } else {
                options.port = static_cast<uint16_t>(*port);
            }
        } else if (name == "--bitrate") {
            settings.emplace_back("bitrate_mbps", value);
        } else if (name == "--codec" || name == "--encoder") {
            settings.emplace_back(name.substr(2), value);
        } else if (name == "--config") {
            config_path = value;
        } else {
            errors.push_back("unknown option: " + name);
        }
    }
    const std::string usual = server::config_path();
    if (!config_path.empty()) {
        for (auto& e : load_config(config_path, false, options.config)) errors.push_back(std::move(e));
    } else if (!usual.empty()) {
        for (auto& e : load_config(usual, true, options.config))
            errors.push_back(std::move(e));
    }
    for (const auto& [key, value] : settings) {
        const std::string problem = set_option(options.config, key, value);
        if (!problem.empty()) errors.push_back("--" + (key == "bitrate_mbps" ? "bitrate" : key) + " " + problem);
    }
    return errors;
}

const char* usage() {
    return R"(OpenCardboardLink PC client

  opencardboardlink [run] [options]      connect the phone and SteamVR
  opencardboardlink install-driver [DIR]     add the driver to SteamVR
  opencardboardlink uninstall-driver [DIR]   remove it
  opencardboardlink forget-phones            no longer let phones in over Wi-Fi
  opencardboardlink status-check             say what is missing on this PC

Options for run:
  --test-pattern     send a moving test picture instead of SteamVR's
  --test-noise       the same with noise in it, which uses the whole bitrate, to test the connection
  --port N           connect to 127.0.0.1:N (ocl-phone-sim, adb forward) instead of USB
  --bitrate MBIT     highest video bitrate in Mbit/s, or auto
  --codec NAME       auto, h264 or h265
  --encoder NAME     auto, )" OCL_HARDWARE_ENCODERS R"( or software
  --no-wifi          only use the cable
  --no-joycons       leave the Joy-Cons alone
  --config PATH      instead of )" OCL_CONFIG_PATH R"(
  --verbose          print measurements every 5 seconds
)";
}

}  // namespace ocl::server
