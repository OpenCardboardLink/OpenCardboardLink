#pragma once

#include <filesystem>
#include <string>
#include <vector>

#include "client.h"

/** What Linux and Windows do differently around the server. */
namespace ocl::server {

/** This program's file. Empty if it cannot be told. */
std::filesystem::path program_path();

/** Runs a program with those arguments and waits for it. Returns what went wrong, or nothing. `library_path` is an extra
 * place for its libraries on Linux. */
std::string run_program(const std::vector<std::string>& arguments, const std::string& library_path);

/** SteamVR's own program for registering drivers, below its directory. Empty if it is not there. */
std::string find_vrpathreg(const std::string& runtime);

/** Whether this PC lets this user reach a plugged in phone. */
std::vector<Check> check_usb();
/** The same for the Joy-Cons. */
std::vector<Check> check_joycon_access();

/** A program and its arguments that print a report for finding problems. Empty if the script is missing. */
std::vector<std::string> report_command();

/** Ends `stop` on Ctrl+C or when the user logs out, and sets what else a program with sockets and timers needs. */
void prepare_program(void (*stop)());

}  // namespace ocl::server
