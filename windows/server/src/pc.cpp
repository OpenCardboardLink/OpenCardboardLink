#include "pc.h"

#include <windows.h>
#include <setupapi.h>
#include <timeapi.h>

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <system_error>

namespace ocl::server {
namespace {

void (*g_stop)() = nullptr;

BOOL WINAPI on_console_event(DWORD) {
    g_stop();
    // After closing the window or logging out Windows ends the program when this returns, so the threads get a moment.
    Sleep(3000);
    return TRUE;
}

std::string problem_text(DWORD error) { return std::system_category().message(static_cast<int>(error)); }

/** One argument for a command line, in the way CommandLineToArgvW and the C runtime take it apart. */
std::string quoted(const std::string& argument) {
    std::string out = "\"";
    size_t backslashes = 0;
    for (const char c : argument) {
        if (c == '\\') {
            ++backslashes;
            continue;
        }
        out.append(c == '"' ? backslashes * 2 + 1 : backslashes, '\\');
        backslashes = 0;
        out += c;
    }
    out.append(backslashes * 2, '\\');
    return out + '"';
}

std::string property(HDEVINFO list, SP_DEVINFO_DATA& device, DWORD which) {
    char value[512] = "";
    if (!SetupDiGetDeviceRegistryPropertyA(list, &device, which, nullptr, reinterpret_cast<BYTE*>(value), sizeof value - 2,
                                           nullptr)) {
        return {};
    }
    return value;  // of a list, the first
}

/** What Windows knows about plugged in phones. */
struct UsbPhones {
    bool accessory = false, accessory_ready = false;  // in accessory mode, with the driver that libusb needs
    bool phone = false, phone_ready = false;
};

UsbPhones find_phones() {
    UsbPhones phones;
    const HDEVINFO list = SetupDiGetClassDevsA(nullptr, "USB", nullptr, DIGCF_PRESENT | DIGCF_ALLCLASSES);
    if (list == INVALID_HANDLE_VALUE) return phones;
    SP_DEVINFO_DATA device{};
    device.cbSize = sizeof device;
    for (DWORD i = 0; SetupDiEnumDeviceInfo(list, i, &device); ++i) {
        char raw[256] = "";
        SetupDiGetDeviceInstanceIdA(list, &device, raw, sizeof raw, nullptr);
        std::string id = raw, service = property(list, device, SPDRP_SERVICE), kind = property(list, device, SPDRP_COMPATIBLEIDS);
        for (std::string* text : {&id, &service, &kind}) {
            std::transform(text->begin(), text->end(), text->begin(), [](unsigned char c) { return static_cast<char>(std::toupper(c)); });
        }
        const bool ready = service == "WINUSB" || service == "LIBUSBK" || service == "LIBUSB0";
        if (id.find("VID_18D1&PID_2D0") != std::string::npos) {
            phones.accessory = true;
            phones.accessory_ready |= ready;
            continue;
        }
        // adb, or file transfer
        const bool adb = kind.find("CLASS_FF&SUBCLASS_42&PROT_01") != std::string::npos;
        const bool files = kind.find("CLASS_06&SUBCLASS_01&PROT_01") != std::string::npos || service == "WUDFWPDMTP";
        if (!adb && !files) continue;
        phones.phone = true;
        phones.phone_ready |= ready;
    }
    SetupDiDestroyDeviceInfoList(list);
    return phones;
}

}  // namespace

std::filesystem::path program_path() {
    std::wstring path(1024, L'\0');
    const DWORD size = GetModuleFileNameW(nullptr, path.data(), static_cast<DWORD>(path.size()));
    if (size == 0 || size == path.size()) return {};
    path.resize(size);
    return path;
}

std::string config_home() {
    // For tests and for people who keep their settings elsewhere.
    if (const char* own = std::getenv("XDG_CONFIG_HOME"); own && own[0] != 0) return own;
    if (const char* local = std::getenv("LOCALAPPDATA"); local && local[0] != 0) return local;
    return {};
}

std::string run_program(const std::vector<std::string>& arguments, const std::string&) {
    std::string line;
    for (const std::string& argument : arguments) line += (line.empty() ? "" : " ") + quoted(argument);
    STARTUPINFOA start{};
    start.cb = sizeof start;
    PROCESS_INFORMATION process{};
    if (!CreateProcessA(arguments[0].c_str(), line.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &start,
                        &process)) {
        return "cannot run " + arguments[0] + ": " + problem_text(GetLastError());
    }
    DWORD code = 1;
    WaitForSingleObject(process.hProcess, INFINITE);
    GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    return code == 0 ? std::string{} : arguments[0] + " failed with exit code " + std::to_string(code);
}

std::string find_vrpathreg(const std::string& runtime) {
    std::error_code error;
    const std::string path = runtime + "\\bin\\win64\\vrpathreg.exe";
    return std::filesystem::is_regular_file(path, error) ? path : std::string{};
}

std::vector<Check> check_usb() {
    using State = Check::State;
    const UsbPhones phones = find_phones();
    if (phones.accessory) {
        if (phones.accessory_ready) return {{State::Good, "Phone", "found in accessory mode, with the WinUSB driver"}};
        return {{State::Missing, "Phone",
                 "found in accessory mode, but without the WinUSB driver. Give it that driver with Zadig, see "
                 "windows/README.md"}};
    }
    if (phones.phone) {
        if (phones.phone_ready) return {{State::Good, "Phone", "found, with the WinUSB driver"}};
        return {{State::Missing, "Phone",
                 "found, but without the WinUSB driver. Give it that driver with Zadig, see windows/README.md"}};
    }
    return {{State::Note, "Phone", "none recognized on USB"}};
}

std::vector<Check> check_joycon_access() { return {}; }

std::vector<std::string> find_rules() { return {}; }

std::vector<std::string> report_command() {
    std::error_code error;
    for (const std::filesystem::path& script :
         {program_path().parent_path() / "report.ps1", std::filesystem::path(OCL_SOURCE_DIR "/../windows/report.ps1")}) {
        if (!std::filesystem::is_regular_file(script, error)) continue;
        return {"powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.string()};
    }
    return {};
}

void prepare_program(void (*stop)()) {
    g_stop = stop;
    SetConsoleCtrlHandler(on_console_event, TRUE);
    SetConsoleOutputCP(CP_UTF8);
    // Otherwise every wait may last 16 ms longer than asked, a whole picture's time. Windows undoes this at the end.
    timeBeginPeriod(1);
}

}  // namespace ocl::server
