#include "steamvr.h"

#include <algorithm>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>

#include "config.h"
#include "pc.h"

namespace ocl::server {

namespace fs = std::filesystem;

namespace {

/** Reads the string whose opening quote is at `at`, and moves behind its closing quote. */
std::string read_string(std::string_view json, size_t& at) {
    std::string out;
    for (++at; at < json.size() && json[at] != '"'; ++at) {
        if (json[at] == '\\' && at + 1 < json.size()) {
            ++at;
            // SteamVR writes paths in UTF-8, so \u is not worth decoding: such a path is just not found.
            if (json[at] == 'n') out += '\n';
            else if (json[at] == 't') out += '\t';
            else out += json[at];
        } else {
            out += json[at];
        }
    }
    if (at < json.size()) ++at;
    return out;
}

size_t skip_space(std::string_view json, size_t at) {
    while (at < json.size() && std::strchr(" \t\r\n", json[at])) ++at;
    return at;
}

std::string canonical(const std::string& path) {
    std::error_code error;
    const auto result = fs::weakly_canonical(path, error);
    return error ? path : (result.has_filename() ? result : result.parent_path()).string();
}

}  // namespace

std::vector<std::string> json_string_array(std::string_view json, std::string_view key) {
    std::vector<std::string> out;
    for (size_t at = 0; at < json.size();) {
        if (json[at] != '"') {
            ++at;
            continue;
        }
        const std::string name = read_string(json, at);
        size_t next = skip_space(json, at);
        if (name != key || next >= json.size() || json[next] != ':') continue;
        next = skip_space(json, next + 1);
        if (next >= json.size() || json[next] != '[') continue;  // null, if there are none
        ++next;
        for (;;) {
            next = skip_space(json, next);
            if (next >= json.size() || json[next] != '"') return out;
            out.push_back(read_string(json, next));
            next = skip_space(json, next);
            if (next < json.size() && json[next] == ',') ++next;
        }
    }
    return out;
}

SteamVrPaths find_steamvr() {
    SteamVrPaths paths;
    const std::string home = config_home();
    if (home.empty()) return paths;
    paths.file = home + "/openvr/openvrpaths.vrpath";
    std::ifstream file(paths.file);
    if (!file) return paths;
    paths.file_exists = true;
    const std::string json{std::istreambuf_iterator<char>(file), {}};
    for (const std::string& runtime : json_string_array(json, "runtime")) {
        if (!find_vrpathreg(runtime).empty()) {
            paths.runtime = runtime;
            break;
        }
    }
    paths.drivers = json_string_array(json, "external_drivers");
    return paths;
}

std::string find_driver_directory() {
    std::error_code error;
    const fs::path program = program_path();
    if (program.empty()) return {};
    const fs::path here = program.parent_path();
    for (const fs::path& candidate : {here / "../share/opencardboardlink/driver/opencardboardlink",  // installed
                                      here / "driver/opencardboardlink",                             // Windows download
                                      here / "../driver/opencardboardlink"}) {                       // build directory
        if (fs::is_regular_file(candidate / "driver.vrdrivermanifest", error)) return canonical(candidate.string());
    }
    return {};
}

bool is_registered(const SteamVrPaths& paths, const std::string& directory) {
    const std::string wanted = canonical(directory);
    return std::any_of(paths.drivers.begin(), paths.drivers.end(),
                       [&](const std::string& d) { return canonical(d) == wanted; });
}

std::string register_driver(const std::string& directory, bool add) {
    const SteamVrPaths before = find_steamvr();
    if (!before.file_exists) {
        return "SteamVR was not found: there is no " + before.file + ". Install SteamVR in Steam and start it once.";
    }
    if (before.runtime.empty()) {
        return "SteamVR was not found where " + before.file +
               " says. Start SteamVR once, or let Steam verify its files.";
    }
    const std::string driver = canonical(directory);
    std::error_code error;
    if (add && !fs::is_regular_file(driver + "/driver.vrdrivermanifest", error)) {
        return driver + " is not a SteamVR driver: it has no driver.vrdrivermanifest.";
    }
    if (is_registered(before, driver) == add) return {};

    const std::string tool = find_vrpathreg(before.runtime);
    const std::string problem = run_program({tool, add ? "adddriver" : "removedriver", driver}, before.runtime + "/bin/linux64");
    // What counts is the file: SteamVR reads it when it starts.
    if (is_registered(find_steamvr(), driver) == add) return {};
    return (problem.empty() ? tool + " did not change " + before.file : problem) + ". Close SteamVR and try again.";
}

}  // namespace ocl::server
