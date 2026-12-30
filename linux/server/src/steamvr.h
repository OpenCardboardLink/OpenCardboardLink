#pragma once

#include <string>
#include <string_view>
#include <vector>

/** Registering the driver with SteamVR's own vrpathreg. */
namespace ocl::server {

/** The strings in the array called `key` of a JSON object, such as "runtime" in openvrpaths.vrpath. Empty if there is
 * none. */
std::vector<std::string> json_string_array(std::string_view json, std::string_view key);

struct SteamVrPaths {
    std::string file;                    // openvrpaths.vrpath
    bool file_exists = false;
    std::string runtime;                 // first "runtime" directory that has vrpathreg
    std::vector<std::string> drivers;    // "external_drivers"
};
SteamVrPaths find_steamvr();

/** Where this build or installation keeps the driver. Empty if it is not found. */
std::string find_driver_directory();

/** Whether SteamVR loads the driver in that directory. */
bool is_registered(const SteamVrPaths& paths, const std::string& directory);

/** Runs vrpathreg adddriver or removedriver and checks the result. Returns what went wrong, or nothing. */
std::string register_driver(const std::string& directory, bool add);

}  // namespace ocl::server
