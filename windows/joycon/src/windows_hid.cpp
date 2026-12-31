#include <windows.h>
// These need windows.h first.
extern "C" {  // MinGW's header leaves it out
#include <hidsdi.h>
}
#include <setupapi.h>

#include <algorithm>
#include <cstring>
#include <system_error>

#include "bus.h"

namespace ocl::joycon {
namespace {

/** A HANDLE that closes itself. */
class Handle {
public:
    explicit Handle(HANDLE handle) : handle_(handle == INVALID_HANDLE_VALUE ? nullptr : handle) {}
    ~Handle() {
        if (handle_) CloseHandle(handle_);
    }
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    HANDLE get() const { return handle_; }
    explicit operator bool() const { return handle_ != nullptr; }

private:
    const HANDLE handle_;
};

HANDLE open_path(const std::string& path, DWORD access, DWORD flags) {
    return CreateFileA(path.c_str(), access, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, flags, nullptr);
}

/** One read is always under way, so that its event tells when a report has come. */
class HidPort : public Port {
public:
    explicit HidPort(HANDLE file)
        : file_(file),
          read_event_(CreateEventW(nullptr, TRUE, FALSE, nullptr)),
          write_event_(CreateEventW(nullptr, TRUE, FALSE, nullptr)) {}

    ~HidPort() override {
        // The last report may stop a vibration, so it gets a moment.
        if (writing_) WaitForSingleObject(write_event_.get(), 50);
        // The buffers must stay until Windows has let go of them.
        CancelIoEx(file_.get(), nullptr);
        DWORD size;
        if (reading_) GetOverlappedResult(file_.get(), &read_, &size, TRUE);
        if (writing_) GetOverlappedResult(file_.get(), &write_, &size, TRUE);
    }

    bool start() {
        PHIDP_PREPARSED_DATA data = nullptr;
        if (!HidD_GetPreparsedData(file_.get(), &data)) return false;
        HIDP_CAPS caps{};
        const bool known = HidP_GetCaps(data, &caps) == HIDP_STATUS_SUCCESS && caps.InputReportByteLength > 0;
        HidD_FreePreparsedData(data);
        if (!known) {
            SetLastError(ERROR_INVALID_DATA);
            return false;
        }
        in_.resize(caps.InputReportByteLength);
        out_.resize(caps.OutputReportByteLength);
        HidD_SetNumInputBuffers(file_.get(), 64);
        return begin_read();
    }

    HANDLE event() const { return read_event_.get(); }

    int read(std::span<uint8_t> buffer) override {
        DWORD size = 0;
        if (!reading_) return -1;
        const bool done = GetOverlappedResult(file_.get(), &read_, &size, FALSE);
        if (!done && GetLastError() == ERROR_IO_INCOMPLETE) return 0;
        reading_ = false;
        if (!done || size == 0) return -1;
        const size_t copied = std::min<size_t>(size, buffer.size());
        std::memcpy(buffer.data(), in_.data(), copied);
        begin_read();  // a failure shows in the next call
        return static_cast<int>(copied);
    }

    bool write(std::span<const uint8_t> report) override {
        DWORD size = 0;
        if (writing_ && !GetOverlappedResult(file_.get(), &write_, &size, FALSE) && GetLastError() == ERROR_IO_INCOMPLETE) {
            return false;
        }
        writing_ = false;
        if (report.size() > out_.size()) return false;
        // Windows wants every report as long as the longest.
        std::fill(std::copy(report.begin(), report.end(), out_.begin()), out_.end(), uint8_t{0});
        write_ = {};
        write_.hEvent = write_event_.get();
        writing_ = WriteFile(file_.get(), out_.data(), static_cast<DWORD>(out_.size()), nullptr, &write_) ||
                   GetLastError() == ERROR_IO_PENDING;
        return writing_;
    }

private:
    bool begin_read() {
        read_ = {};
        read_.hEvent = read_event_.get();
        reading_ = ReadFile(file_.get(), in_.data(), static_cast<DWORD>(in_.size()), nullptr, &read_) ||
                   GetLastError() == ERROR_IO_PENDING;
        if (!reading_) SetEvent(read_event_.get());
        return reading_;
    }

    const Handle file_, read_event_, write_event_;
    OVERLAPPED read_{}, write_{};
    std::vector<uint8_t> in_, out_;
    bool reading_ = false, writing_ = false;
};

class WindowsBus : public Bus {
public:
    WindowsBus() : wake_(CreateEventW(nullptr, FALSE, FALSE, nullptr)) {}

    std::vector<FoundJoyCon> scan() override {
        std::vector<FoundJoyCon> found;
        GUID hid;
        HidD_GetHidGuid(&hid);
        const HDEVINFO list = SetupDiGetClassDevsA(&hid, nullptr, nullptr, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE);
        if (list == INVALID_HANDLE_VALUE) return found;
        SP_DEVICE_INTERFACE_DATA item{};
        item.cbSize = sizeof item;
        for (DWORD i = 0; SetupDiEnumDeviceInterfaces(list, nullptr, &hid, i, &item); ++i) {
            DWORD size = 0;
            SetupDiGetDeviceInterfaceDetailA(list, &item, nullptr, 0, &size, nullptr);
            if (size < sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_A)) continue;
            std::vector<uint8_t> buffer(size);
            auto* detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_A*>(buffer.data());
            detail->cbSize = sizeof *detail;
            if (!SetupDiGetDeviceInterfaceDetailA(list, &item, detail, size, nullptr, nullptr)) continue;
            FoundJoyCon joycon{detail->DevicePath};
            // Without any access rights, so that this disturbs nobody.
            const Handle file(open_path(joycon.path, 0, 0));
            HIDD_ATTRIBUTES a{};
            a.Size = sizeof a;
            if (!file || !HidD_GetAttributes(file.get(), &a) || a.VendorID != 0x057E) continue;
            if (a.ProductID != 0x2006 && a.ProductID != 0x2007) continue;  // only on Bluetooth they have these
            joycon.hand = a.ProductID == 0x2006 ? Hand::Left : Hand::Right;
            found.push_back(std::move(joycon));
        }
        SetupDiDestroyDeviceInfoList(list);
        std::sort(found.begin(), found.end(), [](const auto& a, const auto& b) { return a.path < b.path; });
        return found;
    }

    std::unique_ptr<Port> open(const std::string& path, std::string& problem) override {
        DWORD error = 0;
        const HANDLE file = open_path(path, GENERIC_READ | GENERIC_WRITE, FILE_FLAG_OVERLAPPED);
        if (file == INVALID_HANDLE_VALUE) {
            error = GetLastError();
        } else {
            auto port = std::make_unique<HidPort>(file);
            if (port->start()) return port;
            error = GetLastError();
        }
        problem = error == ERROR_SHARING_VIOLATION || error == ERROR_ACCESS_DENIED
                      ? "another program keeps it for itself. Close programs that use it, such as BetterJoy"
                      : "it cannot be opened: " + std::system_category().message(static_cast<int>(error));
        return nullptr;
    }

    void wait(const std::array<Port*, 2>& ports, int timeout_ms) override {
        std::array<HANDLE, 3> events{wake_.get()};
        DWORD count = 1;
        for (Port* port : ports) {
            if (port) events[count++] = static_cast<const HidPort*>(port)->event();
        }
        WaitForMultipleObjects(count, events.data(), FALSE, static_cast<DWORD>(timeout_ms));
    }

    void wake() override { SetEvent(wake_.get()); }

private:
    const Handle wake_;
};

}  // namespace

std::unique_ptr<Bus> make_bus() { return std::make_unique<WindowsBus>(); }

}  // namespace ocl::joycon
