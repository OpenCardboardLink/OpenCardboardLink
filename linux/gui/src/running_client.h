#pragma once

#include <QStringList>
#include <atomic>
#include <memory>
#include <optional>
#include <string>
#include <thread>

#include "server.h"

namespace ocl::gui {

/** The PC client on a thread of its own. Used from the window's thread only. */
class RunningClient {
public:
    ~RunningClient() { stop(); }

    /** Returns what went wrong, or nothing. */
    std::string start(const server::Options& options);
    /** Waits until everything is closed, normally less than a second. */
    void stop();
    bool running() const { return server_ != nullptr; }
    std::optional<server::Server::Status> status() const;

private:
    std::unique_ptr<server::Server> server_;
    std::atomic<bool> stop_{false};
    std::thread thread_;
};

/** Collects the lines of ocl::log() for the window. Call once, before any thread starts. */
void collect_log();
/** The lines since the last call. */
QStringList take_log();

}  // namespace ocl::gui
