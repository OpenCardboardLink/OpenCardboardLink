#pragma once

#include <memory>

#include "hidraw.h"
#include "ocl/joycon.h"

namespace ocl::joycon {

std::unique_ptr<JoyCons> make_joycons(const JoyConSettings& settings, std::unique_ptr<Bus> bus);

}  // namespace ocl::joycon
