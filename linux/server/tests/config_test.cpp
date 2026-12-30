#include "config.h"

#include <unistd.h>

#include <cstdlib>
#include <filesystem>
#include <fstream>

#include "ocl/test.h"

using namespace ocl;
using namespace ocl::server;

namespace {

struct TempDir {
    std::filesystem::path path;
    TempDir() {
        char name[] = "/tmp/ocl-config-XXXXXX";
        path = mkdtemp(name);
    }
    ~TempDir() { std::filesystem::remove_all(path); }
};

}  // namespace

TEST(reads_every_setting) {
    Config c;
    const auto errors = parse_config(
        "# comment\n\n bitrate_mbps = 25.5 # for this cable\r\ncodec=h264\nencoder = vaapi\n"
        "vaapi_device = /dev/dri/renderD129\neye_height_m = 1.2\njoycons = no\njoycon_hand_speed = 1\n"
        "joycon_body_speed = 2\njoycon_stick_deadzone = 0.2\njoycon_pointing_pitch_deg = -30\njoycon_arm_model = no",
        c);
    CHECK(errors.empty());
    CHECK(c.bitrate_kbps == 25500 && c.codec == CodecChoice::H264 && c.encoder == VideoBackend::Vaapi);
    CHECK(c.vaapi_device == "/dev/dri/renderD129" && !c.joycons && !c.joycon.arm_model);
    CHECK_NEAR(c.eye_height_m, 1.2, 1e-6);
    CHECK_NEAR(c.joycon.pointing_pitch_deg, -30, 1e-6);
}

TEST(says_which_line_is_wrong) {
    Config c;
    const auto errors = parse_config(
        "bitrate_mbps = fast\n\ncolor = blue\nno equals sign\neye_height_m = 1.5\neye_height_m = 1.6\n"
        "joycon_stick_deadzone = nan\nencoder =\n",
        c);
    CHECK(errors.size() == 6);
    if (errors.size() != 6) return;
    CHECK(errors[0] == "line 1: bitrate_mbps must be auto or a number from 1 to 200");
    CHECK(errors[1] == "line 3: color is not a known setting");
    CHECK(errors[2] == "line 4: expected \"key = value\"");
    CHECK(errors[3] == "line 6: eye_height_m is set twice");
    CHECK(errors[4] == "line 7: joycon_stick_deadzone must be a number from 0 to 0.9");
    CHECK(errors[5].starts_with("line 8: encoder must be"));
    CHECK(c.bitrate_kbps == 0);
    CHECK_NEAR(c.eye_height_m, 1.5, 1e-6);
}

TEST(command_line_wins_over_the_file) {
    const TempDir dir;
    const std::string path = dir.path / "my.conf";
    std::ofstream(path) << "bitrate_mbps = 30\ncodec = h265\n";
    Options o;
    CHECK(parse_command_line(
              {"run", "--bitrate", "12", "--test-pattern", "--port=5000", "--config", path, "--no-joycons"}, o)
              .empty());
    CHECK(o.config.bitrate_kbps == 12000 && o.config.codec == CodecChoice::H265 && o.test_pattern && o.port == 5000);
    CHECK(!o.config.joycons);
    Options missing;
    CHECK(parse_command_line({"--config", dir.path / "none"}, missing).size() == 1);
}

TEST(finds_the_file_in_xdg_config_home) {
    const TempDir dir;
    std::filesystem::create_directories(dir.path / "opencardboardlink");
    setenv("XDG_CONFIG_HOME", dir.path.c_str(), 1);
    Options empty;
    CHECK(parse_command_line({}, empty).empty() && empty.command == Options::Command::Run);
    std::ofstream(dir.path / "opencardboardlink/client.conf") << "eye_height_m = x\n";
    Options o;
    const auto errors = parse_command_line({}, o);
    CHECK(errors.size() == 1 && errors[0].find("client.conf, line 1: eye_height_m") != std::string::npos);
    unsetenv("XDG_CONFIG_HOME");
}

TEST(changing_the_file_keeps_the_rest) {
    const std::string text = "# mine\ncodec = h264  # sharper\n\nbitrate_mbps=30";
    CHECK(change_config(text, "codec", "auto") == "# mine\ncodec = auto  # sharper\n\nbitrate_mbps=30\n");
    CHECK(change_config(text, "bitrate_mbps", "") == "# mine\ncodec = h264  # sharper\n\n");
    CHECK(change_config(text, "codec", "") == "# mine\n# sharper\n\nbitrate_mbps=30\n");
    CHECK(change_config("", "wifi", "no") == "wifi = no\n" && change_config("", "wifi", "").empty());
    CHECK(change_config("#codec = h265\n", "codec", "h264") == "#codec = h265\ncodec = h264\n");
    CHECK(change_config("codec = h264\ncodec = h265\n", "codec", "auto") == "codec = auto\n");  // set twice is a mistake
}

TEST(commands_and_mistakes) {
    setenv("XDG_CONFIG_HOME", "/nonexistent", 1);
    Options o;
    CHECK(parse_command_line({"install-driver", "/some/dir"}, o).empty());
    CHECK(o.command == Options::Command::InstallDriver && o.driver_directory == "/some/dir");
    for (const std::vector<std::string>& wrong : std::vector<std::vector<std::string>>{
             {"dance"}, {"--port"}, {"--port", "0"}, {"--port", "65536"}, {"--port", "1.5"}, {"--speed", "1"},
             {"--bitrate", "0"}, {"--codec", "av1"}, {"--encoders", "x"}, {"run", "extra"}}) {
        Options w;
        CHECK(!parse_command_line(wrong, w).empty());
    }
    Options h;
    CHECK(parse_command_line({"run", "--help"}, h).empty() && h.command == Options::Command::Help);
}

TEST_MAIN()
