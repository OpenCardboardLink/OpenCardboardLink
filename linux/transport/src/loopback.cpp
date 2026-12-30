#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstring>

#include "ocl/transport.h"
#include "socket.h"

namespace ocl {
namespace {

using namespace std::chrono_literals;

class Socket : public Transport {
public:
    explicit Socket(int fd) : fd_(fd) {}
    Socket(const Socket&) = delete;
    Socket& operator=(const Socket&) = delete;
    ~Socket() override { ::close(fd_); }

    ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) override {
        const uint64_t deadline = deadline_after(timeout);
        for (;;) {
            if (closed_) return {Status::Closed, 0};
            const ssize_t n = recv(fd_, buffer.data(), buffer.size(), 0);
            if (n > 0) return {Status::Ok, static_cast<size_t>(n)};
            if (n == 0 || (errno != EAGAIN && errno != EINTR)) return {Status::Closed, 0};
            const int ready = wait_for(fd_, POLLIN, deadline);
            if (ready <= 0) return {ready == 0 && !closed_ ? Status::Timeout : Status::Closed, 0};
        }
    }

    Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) override {
        const uint64_t deadline = deadline_after(timeout);
        while (!transfer.empty()) {
            if (closed_) return Status::Closed;
            const ssize_t n = send(fd_, transfer.data(), transfer.size(), MSG_NOSIGNAL);
            if (n >= 0) {
                transfer = transfer.subspan(static_cast<size_t>(n));
                continue;
            }
            if (errno != EAGAIN && errno != EINTR) return Status::Closed;
            const int ready = wait_for(fd_, POLLOUT, deadline);
            if (ready <= 0) return ready == 0 && !closed_ ? Status::Timeout : Status::Closed;
        }
        return Status::Ok;
    }

    /** Only shuts the socket down, which wakes both sides. The number stays taken until nobody can use it any more. */
    void close() override {
        closed_ = true;
        shutdown(fd_, SHUT_RDWR);
    }

private:
    const int fd_;
    std::atomic<bool> closed_{false};
};

class LoopbackConnector : public Connector {
public:
    explicit LoopbackConnector(uint16_t port) : port_(port) {}

    std::unique_ptr<Transport> try_connect(std::string& problem) override {
        problem.clear();
        const int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (fd < 0) return fail(problem, errno);
        auto result = std::make_unique<Socket>(fd);
        const int on = 1, queue = 128 * 1024;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
        // As over USB, a slow phone should be noticed by the writer and not be hidden by a long queue.
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &queue, sizeof queue);

        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(port_);
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (connect(fd, reinterpret_cast<sockaddr*>(&address), sizeof address) != 0) {
            if (errno != EINPROGRESS) return fail(problem, errno);
            const int ready = wait_for(fd, POLLOUT, deadline_after(900ms));
            if (ready <= 0) return fail(problem, ready == 0 ? ETIMEDOUT : errno);
            int error = 0;
            socklen_t size = sizeof error;
            getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size);
            if (error != 0) return fail(problem, error);
        }
        // With nobody listening, Linux can pick the same port for our end and connect the socket to itself.
        sockaddr_in own{};
        socklen_t size = sizeof own;
        if (getsockname(fd, reinterpret_cast<sockaddr*>(&own), &size) != 0 || own.sin_port == address.sin_port) {
            return fail(problem, ECONNREFUSED);
        }
        return result;
    }

private:
    std::unique_ptr<Transport> fail(std::string& problem, int error) const {
        const std::string where = "127.0.0.1:" + std::to_string(port_);
        problem = error == ECONNREFUSED ? "Nothing is listening on " + where
                                        : "Cannot connect to " + where + ": " + std::strerror(error);
        return nullptr;
    }

    const uint16_t port_;
};

}  // namespace

std::unique_ptr<Connector> make_loopback_connector(uint16_t port) { return std::make_unique<LoopbackConnector>(port); }

}  // namespace ocl
