#ifndef _WIN32
#include <netinet/tcp.h>
#endif

#include <atomic>

#include "ocl/transport.h"
#include "platform.h"

namespace ocl {
namespace {

using namespace std::chrono_literals;

class Socket : public Transport {
public:
    explicit Socket(Fd fd) : fd_(std::move(fd)) {}

    ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) override {
        const uint64_t deadline = deadline_after(timeout);
        for (;;) {
            if (closed_) return {Status::Closed, 0};
            const int64_t n = net::receive(fd_.get(), buffer);
            if (n != 0) return {n > 0 ? Status::Ok : Status::Closed, static_cast<size_t>(std::max<int64_t>(n, 0))};
            const int ready = net::wait_for(fd_.get(), POLLIN, deadline, closed_);
            if (ready <= 0) return {ready == 0 ? Status::Timeout : Status::Closed, 0};
        }
    }

    Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) override {
        const uint64_t deadline = deadline_after(timeout);
        while (!transfer.empty()) {
            if (closed_) return Status::Closed;
            const int64_t n = net::send(fd_.get(), transfer);
            if (n < 0) return Status::Closed;
            transfer = transfer.subspan(static_cast<size_t>(n));
            if (n > 0) continue;
            const int ready = net::wait_for(fd_.get(), POLLOUT, deadline, closed_);
            if (ready <= 0) return ready == 0 ? Status::Timeout : Status::Closed;
        }
        return Status::Ok;
    }

    /** Only shuts the socket down, which wakes both sides. The number stays taken until nobody can use it any more. */
    void close() override {
        closed_ = true;
        net::shut_down(fd_.get());
    }

private:
    const Fd fd_;
    std::atomic<bool> closed_{false};
};

class LoopbackConnector : public Connector {
public:
    explicit LoopbackConnector(uint16_t port) : port_(port) {}

    std::unique_ptr<Transport> try_connect(std::string& problem) override {
        problem.clear();
        Fd fd = net::open(SOCK_STREAM);
        if (!fd) return fail(problem, net::last_error());
        const int number = fd.get();
        net::set_option(number, IPPROTO_TCP, TCP_NODELAY, 1);
        // As over USB, a slow phone should be noticed by the writer and not be hidden by a long queue.
        net::set_option(number, SOL_SOCKET, SO_SNDBUF, 128 * 1024);

        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(port_);
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (connect(number, reinterpret_cast<sockaddr*>(&address), sizeof address) != 0) {
            if (net::connecting() == net::Progress::Failed) return fail(problem, net::last_error());
            const std::atomic<bool> never{false};
            const int ready = net::wait_for(number, POLLOUT, deadline_after(900ms), never);
            if (ready < 0) return fail(problem, net::last_error());
            if (ready == 0) return fail(problem, 0);
            int error = 0;
            socklen_t size = sizeof error;
            getsockopt(number, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&error), &size);
            if (error != 0) return fail(problem, error);
        }
        // With nobody listening, Linux can pick the same port for our end and connect the socket to itself.
        sockaddr_in own{};
        socklen_t size = sizeof own;
        if (getsockname(number, reinterpret_cast<sockaddr*>(&own), &size) != 0) return fail(problem, net::last_error());
        if (own.sin_port == address.sin_port) return nobody(problem);
        return std::make_unique<Socket>(std::move(fd));
    }

private:
    std::string where() const { return "127.0.0.1:" + std::to_string(port_); }

    std::unique_ptr<Transport> nobody(std::string& problem) const {
        problem = "Nothing is listening on " + where();
        return nullptr;
    }

    /** 0: no answer */
    std::unique_ptr<Transport> fail(std::string& problem, int error) const {
        // Windows keeps asking for two seconds when nobody listens, which is longer than anyone waits here.
        if (error == 0 || net::is_refused(error)) return nobody(problem);
        problem = "Cannot connect to " + where() + ": " + net::describe(error);
        return nullptr;
    }

    const uint16_t port_;
};

}  // namespace

std::unique_ptr<Connector> make_loopback_connector(uint16_t port) { return std::make_unique<LoopbackConnector>(port); }

}  // namespace ocl
