#pragma once

#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "ocl/joycon.h"
#include "ocl/video_encoder.h"

namespace ocl::server {

enum class CodecChoice { Auto, H264, H265 };

struct Config {
    uint32_t bitrate_kbps = 0;  // highest rate; 0: depends on the picture's size
    CodecChoice codec = CodecChoice::Auto;
    VideoBackend encoder = VideoBackend::Auto;
    std::string vaapi_device;
    float eye_height_m = 1.65f;
    bool wifi = true;  // let paired phones in
    uint16_t wifi_port = 47810;
    bool joycons = true;
    JoyConSettings joycon;
};

/** One setting, by its name in the file. Returns what is wrong, or nothing. Changes nothing if something is. */
std::string set_option(Config& config, std::string_view key, std::string_view value);

/** `key = value` lines, # starts a comment. Returns a message with its line number for each line that is wrong. */
std::vector<std::string> parse_config(std::string_view text, Config& config);

/** Reads the file. `missing_is_fine` for the default path, which need not exist. */
std::vector<std::string> load_config(const std::string& path, bool missing_is_fine, Config& config);

/** The file's text with `key` set to `value`. An empty value takes it out. Everything else stays, comments too. */
std::string change_config(std::string_view text, std::string_view key, std::string_view value);

/** client.conf in config_home(). Empty if no home directory is known. */
std::string config_path();

/** $XDG_CONFIG_HOME, or ~/.config. Empty if neither is known. */
std::string config_home();

/** Where the certificate and the paired phones are kept. Empty if no home directory is known. */
std::string wifi_directory();

struct Options {
    enum class Command { Run, InstallDriver, UninstallDriver, ForgetPhones, Check, Help, Version };
    Command command = Command::Run;
    std::string driver_directory;  // empty: look for it
    Config config;
    bool test_pattern = false;
    bool test_noise = false;
    uint16_t port = 0;             // 0: USB
    bool verbose = false;
};

/** Reads the configuration file and then the command line, which wins. Returns what is wrong, or nothing. */
std::vector<std::string> parse_command_line(const std::vector<std::string>& arguments, Options& options);

const char* usage();

}  // namespace ocl::server
