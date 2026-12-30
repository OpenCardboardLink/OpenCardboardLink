// Shows the window without a screen. Set OCL_SCREENSHOTS to a directory to get pictures of its pages.
#include <stdlib.h>
#include <unistd.h>

#include <QApplication>
#include <QElapsedTimer>
#include <QProcess>
#include <QPushButton>
#include <filesystem>
#include <fstream>
#include <iterator>

#include "ocl/test.h"
#include "window.h"

using namespace ocl;

namespace {

struct Home {
    std::filesystem::path path;
    Home() {
        char name[] = "/tmp/ocl-gui-XXXXXX";
        path = mkdtemp(name);
        setenv("XDG_CONFIG_HOME", path.c_str(), 1);
        std::filesystem::create_directories(path / "opencardboardlink");
    }
    ~Home() { std::filesystem::remove_all(path); }
    std::string config() const {
        std::ifstream file(path / "opencardboardlink/client.conf");
        return {std::istreambuf_iterator<char>(file), {}};
    }
    void write(const std::string& text) const { std::ofstream(path / "opencardboardlink/client.conf") << text; }
};

bool eventually(const std::function<bool()>& condition) {
    QElapsedTimer timer;
    timer.start();
    while (!condition()) {
        if (timer.elapsed() > 10000) return false;
        QCoreApplication::processEvents(QEventLoop::AllEvents, 50);
    }
    return true;
}

void picture(QWidget& window, const char* name) {
    QCoreApplication::processEvents();  // shows widgets that were just added
    if (const char* directory = getenv("OCL_SCREENSHOTS")) window.grab().save(QString(directory) + "/" + name + ".png");
}

server::Options without_hardware() {
    server::Options options;
    options.test_pattern = true;
    options.port = 9;  // nothing answers there
    return options;
}

}  // namespace

TEST(starts_and_stops) {
    const Home home;
    home.write("joycons = no\nwifi = no\n");
    gui::Window window(without_hardware());
    window.show();
    auto* button = window.findChild<QPushButton*>("start_stop");
    CHECK(button && button->text() == "Start");
    button->click();
    CHECK(window.running() && button->text() == "Stop");
    auto* phone = window.findChild<QLabel*>("phone");
    CHECK(eventually([&] { return phone->text().startsWith("Nothing is listening"); }));
    CHECK(window.findChild<QLabel*>("steamvr")->text() == "not used");
    picture(window, "status");
    button->click();
    CHECK(!window.running() && button->text() == "Start");
}

TEST(shows_a_phone_and_its_video) {
    const Home home;
    home.write("joycons = no\nwifi = no\nencoder = software\n");
    auto options = without_hardware();
    options.port = static_cast<uint16_t>(20000 + getpid() % 20000);
    QProcess phone;
    phone.start(OCL_PHONE_SIM, {"--port", QString::number(options.port), "--size", "640x384", "--seconds", "20"});
    CHECK(phone.waitForStarted());
    gui::Window window(options);
    window.show();
    window.start();
    auto* video = window.findChild<QLabel*>("video");
    auto* measured = window.findChild<QLabel*>("measured");
    CHECK(eventually([&] { return video->text().contains("640x384") && measured->text().contains("delay"); }));
    CHECK(window.findChild<QLabel*>("phone")->text().startsWith("connected"));
    picture(window, "streaming");
    window.stop();
    phone.kill();
    phone.waitForFinished();
}

TEST(a_mistake_in_the_file_is_shown) {
    const Home home;
    home.write("codec = av1\n");
    gui::Window window(without_hardware());
    window.start();
    CHECK(!window.running());
    bool shown = false;
    for (const auto* label : window.findChildren<QLabel*>()) shown |= label->text().contains("line 1: codec must be");
    CHECK(shown);
}

TEST(settings_change_only_what_was_changed) {
    const Home home;
    home.write("# my settings\ncodec = h264\nvaapi_device = /dev/dri/renderD129\n");
    int saved = 0;
    gui::SettingsPage page(server::config_path(), [&] { ++saved; });
    page.resize(600, 520);
    picture(page, "settings");
    page.findChild<QPushButton*>("save")->click();
    CHECK(saved == 1 && home.config() == "# my settings\ncodec = h264\nvaapi_device = /dev/dri/renderD129\n");
    page.findChildren<QComboBox*>().at(0)->setCurrentIndex(0);
    for (auto* box : page.findChildren<QCheckBox*>()) box->setChecked(false);
    for (auto* number : page.findChildren<QDoubleSpinBox*>()) number->setValue(1.5);
    page.findChild<QPushButton*>("save")->click();
    server::Config c;
    CHECK(server::load_config(server::config_path(), false, c).empty());
    CHECK(c.codec == server::CodecChoice::Auto && c.bitrate_kbps == 1500 && !c.wifi && !c.joycons && !c.joycon.arm_model);
    CHECK_NEAR(c.eye_height_m, 1.5, 1e-6);
    CHECK_NEAR(c.joycon.hand_speed, 1.5, 1e-6);
    CHECK(c.vaapi_device == "/dev/dri/renderD129" && home.config().starts_with("# my settings\n"));
}

TEST(setup_offers_what_would_help) {
    using server::Check;
    const Home home;
    gui::SetupPage page([] { return false; });
    page.resize(640, 400);
    page.show();
    page.show_checks({{Check::State::Good, "Encoder", "h264_nvenc"},
                      {Check::State::Missing, "Driver", "not registered with SteamVR", Check::Fix::InstallDriver},
                      {Check::State::Note, "Wi-Fi", "no phone is paired. Connect it by cable once, and choose it in the app"}});
    const auto buttons = [&] {
        int n = 0;
        for (const auto* b : page.findChildren<QPushButton*>()) n += b->text() == "Install";
        return n;
    };
    CHECK(buttons() == 1);
    picture(page, "setup");
    page.show_checks({{Check::State::Good, "Encoder", "h264_nvenc"}});
    CHECK(buttons() == 0);
}

int main(int argc, char** argv) {
    QApplication app(argc, argv);
    return test::run_all();
}
