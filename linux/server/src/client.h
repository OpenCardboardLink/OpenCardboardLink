#pragma once

#include <memory>
#include <string>
#include <vector>

#include "config.h"
#include "server.h"

/** What the command line and the window share. Unlike the rest of the server it needs the real hardware modules. */
namespace ocl::server {

/** The server with this PC's USB, Wi-Fi, Joy-Cons and encoders. Null and an error if it cannot start. */
std::unique_ptr<Server> make_server(const Options& options, std::string& error);

struct Check {
    enum class State { Good, Missing, Note };
    enum class Fix { None, InstallDriver, InstallRules };
    State state = State::Note;
    std::string what, text;
    Fix fix = Fix::None;  // what would help
};

/**
 * What is there and what is missing. Changes nothing on the PC or the phone. Takes a few seconds. While the client runs
 * in this process, `client_runs` leaves out what only one can use at a time.
 */
std::vector<Check> check_pc(const Config& config, bool client_runs);

/** The two files that give the user access to the phone and the Joy-Cons. Empty if they are not found. */
std::vector<std::string> find_rules();

}  // namespace ocl::server
