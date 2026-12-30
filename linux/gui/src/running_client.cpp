#include "running_client.h"

#include <cstdio>
#include <mutex>
#include <utility>

#include "client.h"
#include "ocl/log.h"

namespace ocl::gui {
namespace {

std::mutex g_log_mutex;
QStringList g_log;
constexpr qsizetype kMostLines = 5000;

}  // namespace

std::string RunningClient::start(const server::Options& options) {
    stop();
    std::string error;
    server_ = server::make_server(options, error);
    if (!server_) return error;
    stop_ = false;
    thread_ = std::thread([this] { server_->run(stop_); });
    return {};
}

void RunningClient::stop() {
    stop_ = true;
    if (thread_.joinable()) thread_.join();
    server_.reset();
}

std::optional<server::Server::Status> RunningClient::status() const {
    if (!server_) return std::nullopt;
    return server_->status();
}

void collect_log() {
    log_sink() = [](const char* line) {
        std::fprintf(stderr, "%s\n", line);
        const std::lock_guard lock(g_log_mutex);
        if (g_log.size() < kMostLines) g_log.append(QString::fromUtf8(line));
    };
}

QStringList take_log() {
    const std::lock_guard lock(g_log_mutex);
    return std::exchange(g_log, {});
}

}  // namespace ocl::gui
