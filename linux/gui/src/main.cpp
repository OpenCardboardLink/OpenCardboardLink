#include <signal.h>

#include <QApplication>
#include <QTimer>
#include <atomic>
#include <cstdio>
#include <cstdlib>

#include "window.h"

using namespace ocl;

namespace {

std::atomic<bool> g_stop{false};

}  // namespace

int main(int argc, char** argv) {
    gui::collect_log();
    QApplication app(argc, argv);
    QApplication::setApplicationName("OpenCardboardLink");
    QApplication::setDesktopFileName("org.opencardboardlink.Client");
    server::Options options;
    for (const QString& argument : QApplication::arguments().mid(1)) {
        const int port = argument.startsWith("--port=") ? argument.mid(7).toInt() : 0;
        if (argument == "--test-pattern") options.test_pattern = true;
        else if (argument == "--verbose") options.verbose = true;
        else if (port > 0 && port < 65536) options.port = static_cast<uint16_t>(port);
        else {
            std::fputs("opencardboardlink-gui [--test-pattern] [--verbose] [--port=N]\n", stderr);
            return argument == "--help" ? 0 : 2;
        }
    }

    signal(SIGPIPE, SIG_IGN);
    for (const int s : {SIGINT, SIGTERM}) signal(s, [](int) { g_stop = true; });
    QTimer timer;
    QObject::connect(&timer, &QTimer::timeout, [] {
        if (g_stop) QApplication::quit();
    });
    timer.start(200);

    gui::Window window(options);
    window.show();
    window.start();
    return QApplication::exec();
}
