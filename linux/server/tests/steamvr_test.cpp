#include "steamvr.h"

#include <sys/stat.h>
#include <unistd.h>

#include <cstdlib>
#include <filesystem>
#include <fstream>

#include "ocl/test.h"

using namespace ocl::server;
namespace fs = std::filesystem;

namespace {

/** A home directory with a pretend SteamVR whose vrpathreg writes down how it was called. */
struct FakeSteamVr {
    fs::path root;
    fs::path driver;
    FakeSteamVr() {
        char name[] = "/tmp/ocl-steamvr-XXXXXX";
        root = mkdtemp(name);
        driver = root / "a driver; with $odd 'name'";
        fs::create_directories(root / "openvr");
        fs::create_directories(root / "Steam VR/bin/linux64");
        fs::create_directories(driver);
        std::ofstream(driver / "driver.vrdrivermanifest") << "{}";
        setenv("XDG_CONFIG_HOME", root.c_str(), 1);
    }
    ~FakeSteamVr() {
        unsetenv("XDG_CONFIG_HOME");
        fs::remove_all(root);
    }
    void write_paths(const std::string& drivers) const {
        std::ofstream(root / "openvr/openvrpaths.vrpath")
            << "{\n\t\"external_drivers\" : " << drivers << ",\n\t\"runtime\" : \n\t[\n\t\t\"/not/there\",\n\t\t\""
            << (root / "Steam VR").string() << "\"\n\t],\n\t\"version\" : 1\n}\n";
    }
    void write_tool(const std::string& script) const {
        const fs::path tool = root / "Steam VR/bin/linux64/vrpathreg";
        std::ofstream(tool) << "#!/bin/sh\n" << script;
        chmod(tool.c_str(), 0755);
    }
};

}  // namespace

TEST(reads_string_arrays) {
    const char* json = R"({ "a" : null, "drivers" : [ "/x \"y\"", "C:\\z" ], "text": "drivers", "runtime":[]})";
    CHECK((json_string_array(json, "drivers") == std::vector<std::string>{"/x \"y\"", "C:\\z"}));
    CHECK(json_string_array(json, "a").empty() && json_string_array(json, "runtime").empty() &&
          json_string_array(json, "none").empty());
    for (const char* broken :
         {"", "\"", "{\"drivers\"", "{\"drivers\":", "{\"drivers\":[", "{\"drivers\":[\"x", "{\"drivers\":[\"x\\"}) {
        CHECK(json_string_array(broken, "drivers").size() <= 1);
    }
}

TEST(without_steamvr_it_says_so) {
    const FakeSteamVr fake;
    CHECK(register_driver(fake.driver, true).find("Install SteamVR") != std::string::npos);
    fake.write_paths("null");
    CHECK(register_driver(fake.driver, true).find("was not found where") != std::string::npos);
}

TEST(registers_and_checks_the_result) {
    const FakeSteamVr fake;
    fake.write_paths("null");
    // Takes the arguments as they are and shows the library path.
    fake.write_tool("printf '%s\\n' \"$1\" \"$2\" \"$LD_LIBRARY_PATH\" > '" + (fake.root / "log").string() + "'\n" +
                    "sed -i \"s|: null|: [ \\\"$2\\\" ]|\" '" + (fake.root / "openvr/openvrpaths.vrpath").string() +
                    "'\n");
    CHECK(register_driver(fake.driver, true).empty());
    std::ifstream log(fake.root / "log");
    std::string command, directory, libraries;
    std::getline(log, command), std::getline(log, directory), std::getline(log, libraries);
    CHECK(command == "adddriver" && directory == fake.driver.string());
    CHECK(libraries.starts_with((fake.root / "Steam VR/bin/linux64").string()));
    CHECK(is_registered(find_steamvr(), fake.driver.string() + "/"));
    fs::remove(fake.root / "log");
    CHECK(register_driver(fake.driver, true).empty() && !fs::exists(fake.root / "log"));  // nothing left to do
}

TEST(reports_failures) {
    const FakeSteamVr fake;
    fake.write_paths("null");
    fake.write_tool("exit 3\n");
    CHECK(register_driver(fake.driver, true).find("exit code 3") != std::string::npos);
    fake.write_tool("exit 0\n");  // says yes and does nothing
    CHECK(register_driver(fake.driver, true).find("did not change") != std::string::npos);
    CHECK(register_driver(fake.root, true).find("not a SteamVR driver") != std::string::npos);
    CHECK(register_driver(fake.driver, false).empty());  // was not registered
}

TEST_MAIN()
