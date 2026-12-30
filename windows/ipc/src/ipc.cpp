#include "ocl/ipc.h"

#include <windows.h>
#include <sddl.h>

#include <algorithm>
#include <cstring>
#include <mutex>
#include <utility>
#include <vector>

#include "message.h"
#include "ocl/clock.h"

/**
 * The Windows side of ipc.h: a named pipe that carries whole messages, and a file mapping without a file. Each message
 * is an index, a handle that is already valid in the receiving process (or 0), and the contents.
 */
namespace ocl::ipc {
namespace {

constexpr DWORD kPipeBytes = 256 * 1024;
constexpr uint32_t kGoodbye = 0xFFFFFFFF;  // instead of an index: a pipe's client cannot shut it down otherwise

struct Header {
    uint32_t index = 0;
    uint32_t reserved = 0;
    uint64_t handle = 0;
};

struct Overlapped : OVERLAPPED {
    Overlapped() : OVERLAPPED{} { hEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr); }
    ~Overlapped() {
        if (hEvent) CloseHandle(hEvent);
    }
    Overlapped(const Overlapped&) = delete;
    Overlapped& operator=(const Overlapped&) = delete;
};

Fd owned(HANDLE handle) { return Fd(handle == INVALID_HANDLE_VALUE ? nullptr : handle); }

uint64_t deadline_after(std::chrono::milliseconds timeout) {
    return now_ns() + static_cast<uint64_t>(std::max<int64_t>(timeout.count(), 0)) * 1'000'000;
}

DWORD remaining_ms(uint64_t deadline) {
    const uint64_t now = now_ns();
    return now >= deadline ? 0 : static_cast<DWORD>((deadline - now + 999'999) / 1'000'000);
}

/** The user a process belongs to, as text such as S-1-5-21-…; empty if it cannot be told. */
std::string user_of(HANDLE process) {
    HANDLE raw = nullptr;
    if (!OpenProcessToken(process, TOKEN_QUERY, &raw)) return {};
    const Fd token(raw);
    DWORD size = 0;
    GetTokenInformation(raw, TokenUser, nullptr, 0, &size);
    std::vector<uint8_t> buffer(size);
    char* text = nullptr;
    if (size == 0 || !GetTokenInformation(raw, TokenUser, buffer.data(), size, &size) ||
        !ConvertSidToStringSidA(reinterpret_cast<const TOKEN_USER*>(buffer.data())->User.Sid, &text)) {
        return {};
    }
    const std::string user = text;
    LocalFree(text);
    return user;
}

const std::string& own_user() {
    static const std::string user = user_of(GetCurrentProcess());
    return user;
}

bool own_process(DWORD id) {
    const Fd process(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, id));
    return process && !own_user().empty() && user_of(process.get()) == own_user();
}

std::string pipe_path(const std::string& name) { return "\\\\.\\pipe\\" + name; }

/** One end that waits for a client. Only this user may connect. `first` fails if somebody else has the name. */
Fd make_pipe(const std::string& name, bool first) {
    SECURITY_ATTRIBUTES security{sizeof security, nullptr, FALSE};
    const std::string rights = "D:P(A;;GA;;;" + own_user() + ")";
    if (own_user().empty() || !ConvertStringSecurityDescriptorToSecurityDescriptorA(
                                  rights.c_str(), SDDL_REVISION_1, &security.lpSecurityDescriptor, nullptr)) {
        return {};
    }
    const HANDLE pipe = CreateNamedPipeA(
        pipe_path(name).c_str(),
        PIPE_ACCESS_DUPLEX | FILE_FLAG_OVERLAPPED | (first ? FILE_FLAG_FIRST_PIPE_INSTANCE : 0),
        PIPE_TYPE_MESSAGE | PIPE_READMODE_MESSAGE | PIPE_WAIT | PIPE_REJECT_REMOTE_CLIENTS, PIPE_UNLIMITED_INSTANCES,
        kPipeBytes, kPipeBytes, 0, &security);
    const DWORD error = GetLastError();
    LocalFree(security.lpSecurityDescriptor);
    SetLastError(error);
    return owned(pipe);
}

/** Waits for an operation that has begun, and takes it back if it lasts too long. */
bool finish(HANDLE pipe, Overlapped& operation, BOOL done, DWORD& size, uint64_t deadline) {
    if (!done && GetLastError() != ERROR_IO_PENDING) return false;
    if (!done && WaitForSingleObject(operation.hEvent, remaining_ms(deadline)) != WAIT_OBJECT_0) {
        CancelIoEx(pipe, &operation);
    }
    return GetOverlappedResult(pipe, &operation, &size, TRUE);
}

bool greet(HANDLE pipe, std::chrono::milliseconds timeout) {
    const uint64_t deadline = deadline_after(timeout);
    const Greeting mine;
    Greeting theirs;
    DWORD size = 0;
    Overlapped out, in;
    BOOL done = WriteFile(pipe, &mine, sizeof mine, nullptr, &out);
    if (!finish(pipe, out, done, size, deadline) || size != sizeof mine) return false;
    done = ReadFile(pipe, &theirs, sizeof theirs, nullptr, &in);
    return finish(pipe, in, done, size, deadline) && size == sizeof theirs && theirs.magic == kMagic &&
           theirs.version == kVersion;
}

/** The same object for the process at the other end of the pipe. 0 on failure. */
uint64_t give(HANDLE pipe, HANDLE handle) {
    ULONG other = 0;
    if (!GetNamedPipeServerProcessId(pipe, &other)) return 0;
    if (other == GetCurrentProcessId() && !GetNamedPipeClientProcessId(pipe, &other)) return 0;
    const Fd process(OpenProcess(PROCESS_DUP_HANDLE, FALSE, other));
    HANDLE copy = nullptr;
    // For reading only: the driver is the one who writes.
    if (!process || !DuplicateHandle(GetCurrentProcess(), handle, process.get(), &copy, FILE_MAP_READ, FALSE, 0)) return 0;
    return reinterpret_cast<uint64_t>(copy);
}

}  // namespace

Fd& Fd::operator=(Fd&& other) noexcept {
    if (this != &other) {
        if (fd_) CloseHandle(fd_);
        fd_ = other.release();
    }
    return *this;
}

Fd::~Fd() {
    if (fd_) CloseHandle(fd_);
}

std::unique_ptr<FrameMemory> FrameMemory::create(uint32_t width, uint32_t height) {
    if (width == 0 || height == 0 || width > kMaxFrameSide || height > kMaxFrameSide) return nullptr;
    const FrameBuffers layout = layout_for(width, height);
    const uint64_t total = layout.slot_bytes * kFrameSlots;
    Fd fd(CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, static_cast<DWORD>(total >> 32),
                             static_cast<DWORD>(total), nullptr));
    void* base = fd ? MapViewOfFile(fd.get(), FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, static_cast<size_t>(total)) : nullptr;
    if (!base) return nullptr;
    return std::unique_ptr<FrameMemory>(new FrameMemory(layout, std::move(fd), static_cast<uint8_t*>(base)));
}

std::unique_ptr<FrameMemory> FrameMemory::map(const FrameBuffers& layout, Fd fd) {
    if (!fd || !sane(layout)) return nullptr;
    // Fails if the memory is smaller than that. It cannot shrink later.
    void* base = MapViewOfFile(fd.get(), FILE_MAP_READ, 0, 0, static_cast<size_t>(layout.slot_bytes * kFrameSlots));
    if (!base) return nullptr;
    return std::unique_ptr<FrameMemory>(new FrameMemory(layout, std::move(fd), static_cast<uint8_t*>(base)));
}

FrameMemory::~FrameMemory() { UnmapViewOfFile(base_); }

template <class Out, class In>
struct Channel<Out, In>::Pipe {
    explicit Pipe(Fd fd) : handle(std::move(fd)), closing(CreateEventW(nullptr, TRUE, FALSE, nullptr)) {}
    ~Pipe() {
        // The buffers below must not go before the kernel is done with them.
        DWORD size;
        CancelIoEx(handle.get(), nullptr);
        if (writes) GetOverlappedResult(handle.get(), &write, &size, TRUE);
        if (reads) GetOverlappedResult(handle.get(), &read, &size, TRUE);
    }

    /** With `mutex` held. False if the pipe is full: then the message before last still waits for room. */
    bool put(const Header& header, const void* data, size_t bytes) {
        DWORD size = 0;
        if (writes && !GetOverlappedResult(handle.get(), &write, &size, FALSE) && GetLastError() == ERROR_IO_INCOMPLETE) {
            return false;
        }
        writes = false;
        std::memcpy(out, &header, sizeof header);
        if (bytes > 0) std::memcpy(out + sizeof header, data, bytes);
        ResetEvent(write.hEvent);
        if (!WriteFile(handle.get(), out, static_cast<DWORD>(sizeof header + bytes), nullptr, &write) &&
            GetLastError() != ERROR_IO_PENDING) {
            return false;
        }
        writes = true;
        return true;
    }

    const Fd handle, closing;
    std::mutex mutex;  // guards what follows, for writing
    Overlapped write;
    bool writes = false;
    alignas(8) uint8_t out[sizeof(Header) + LargestOf<Out>::value];

    // Only receive().
    Overlapped read;
    bool reads = false;
    alignas(8) uint8_t in[sizeof(Header) + LargestOf<In>::value];
};

template <class Out, class In>
Channel<Out, In>::Channel(Fd socket) : pipe_(std::make_unique<Pipe>(std::move(socket))) {}

template <class Out, class In>
Channel<Out, In>::~Channel() = default;

template <class Out, class In>
bool Channel<Out, In>::send(const Out& message, NativeFd fd) {
    if (closed_) return false;
    Header header;
    header.index = static_cast<uint32_t>(message.index());
    if (fd && (header.handle = give(pipe_->handle.get(), fd)) == 0) return false;
    const std::lock_guard lock(pipe_->mutex);
    return std::visit([&](const auto& m) { return pipe_->put(header, &m, sizeof m); }, message);
}

template <class Out, class In>
Status Channel<Out, In>::receive(In& message, Fd& fd, std::chrono::milliseconds timeout) {
    const uint64_t deadline = deadline_after(timeout);
    Pipe& p = *pipe_;
    if (closed_) return Status::Closed;
    if (!p.reads) {
        ResetEvent(p.read.hEvent);
        if (!ReadFile(p.handle.get(), p.in, sizeof p.in, nullptr, &p.read) && GetLastError() != ERROR_IO_PENDING) {
            return Status::Closed;
        }
        p.reads = true;
    }
    const HANDLE events[] = {p.closing.get(), p.read.hEvent};
    const DWORD ready = WaitForMultipleObjects(2, events, FALSE, remaining_ms(deadline));
    if (ready == WAIT_TIMEOUT) return Status::Timeout;  // the read goes on, and the next call finds its result
    if (ready != WAIT_OBJECT_0 + 1) return Status::Closed;
    p.reads = false;
    DWORD size = 0;
    Header header;
    // A message that is too long fails here too.
    if (!GetOverlappedResult(p.handle.get(), &p.read, &size, TRUE) || size < sizeof header) return Status::Closed;
    std::memcpy(&header, p.in, sizeof header);
    if (header.index == kGoodbye) return Status::Closed;
    Fd received(reinterpret_cast<HANDLE>(header.handle));
    if (!unpack(header.index, p.in + sizeof header, size - sizeof header, message)) return Status::Closed;
    fd = std::move(received);
    return Status::Ok;
}

template <class Out, class In>
void Channel<Out, In>::close() {
    if (closed_.exchange(true)) return;
    SetEvent(pipe_->closing.get());
    const std::lock_guard lock(pipe_->mutex);
    Header goodbye;
    goodbye.index = kGoodbye;
    pipe_->put(goodbye, nullptr, 0);  // if there is no room for it, the other end notices when the pipe is gone
}

template class Channel<ToServer, ToDriver>;
template class Channel<ToDriver, ToServer>;

std::string default_name() { return "opencardboardlink.driver." + own_user(); }

std::unique_ptr<DriverEnd> connect(const std::string& name) {
    const uint64_t deadline = deadline_after(std::chrono::seconds(1));
    Fd pipe;
    for (;;) {
        // The server at the other end may see who this is, but not act in our name.
        pipe = owned(CreateFileA(pipe_path(name).c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
                                 FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr));
        if (pipe) break;
        // Busy: the client is about to wait for the next one.
        if (GetLastError() != ERROR_PIPE_BUSY || now_ns() >= deadline) return nullptr;
        WaitNamedPipeA(pipe_path(name).c_str(), std::max<DWORD>(remaining_ms(deadline), 1));
    }
    DWORD mode = PIPE_READMODE_MESSAGE;
    ULONG server = 0;
    if (!SetNamedPipeHandleState(pipe.get(), &mode, nullptr, nullptr) ||
        !GetNamedPipeServerProcessId(pipe.get(), &server) || !own_process(server) ||
        !greet(pipe.get(), std::chrono::seconds(1))) {
        return nullptr;
    }
    return std::make_unique<DriverEnd>(std::move(pipe));
}

std::unique_ptr<Listener> Listener::open(std::string& error, const std::string& name) {
    Fd pipe = make_pipe(name, true);
    if (!pipe) {
        const DWORD code = GetLastError();
        error = code == ERROR_ACCESS_DENIED || code == ERROR_PIPE_BUSY
                    ? "another OpenCardboardLink client is already running"
                    : "cannot open the pipe for the driver: error " + std::to_string(code);
        return nullptr;
    }
    std::unique_ptr<Listener> listener(new Listener(std::move(pipe)));
    listener->name_ = name;
    return listener;
}

std::unique_ptr<ServerEnd> Listener::accept(std::chrono::milliseconds timeout) {
    const uint64_t deadline = deadline_after(timeout);
    if (!socket_) socket_ = make_pipe(name_, false);
    if (!socket_) return nullptr;
    Overlapped operation;
    DWORD size = 0;
    const BOOL done = ConnectNamedPipe(socket_.get(), &operation);
    if (!done && GetLastError() == ERROR_NO_DATA) {  // somebody came and left again
        DisconnectNamedPipe(socket_.get());
        return nullptr;
    }
    const bool connected = (!done && GetLastError() == ERROR_PIPE_CONNECTED) ||
                           finish(socket_.get(), operation, done, size, deadline);
    if (!connected) return nullptr;
    // The next one first, so that the name stays ours without a gap.
    Fd pipe = std::exchange(socket_, make_pipe(name_, false));
    if (!greet(pipe.get(), std::chrono::seconds(1))) return nullptr;
    return std::make_unique<ServerEnd>(std::move(pipe));
}

}  // namespace ocl::ipc
