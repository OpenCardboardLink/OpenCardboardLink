#pragma once

#include "bus.h"
#include "fd_bus.h"

namespace ocl::joycon {

/** The hand if a hidraw device's uevent text belongs to a Joy-Con on Bluetooth. */
bool is_joycon(const std::string& uevent, Hand& hand);

}  // namespace ocl::joycon
