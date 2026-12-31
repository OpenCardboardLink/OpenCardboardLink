cmake_minimum_required(VERSION 3.22)
project(OpenCardboardLink VERSION 0.1.0 LANGUAGES C CXX RC)

# Most of the code is shared with Linux and lies in linux/. This folder has what differs: the platform files, the
# driver's Direct3D part, and this build.
#
# SteamVR needs a driver built by MSVC, because GCC passes some of its functions' results in another way. The client can
# be built by GCC (MSYS2), where all its libraries are packages. So:
#   MSVC:  the driver and its tests
#   GCC:   the client and its window, and the driver for its tests only
if(NOT WIN32)
  message(FATAL_ERROR "This builds the Windows client. For Linux use the linux folder.")
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
  set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()
# Windows 10.
add_compile_definitions(_WIN32_WINNT=0x0A00 WINVER=0x0A00 WIN32_LEAN_AND_MEAN NOMINMAX _CRT_SECURE_NO_WARNINGS)
if(MINGW)
  add_compile_definitions(__USE_MINGW_ANSI_STDIO=1)
endif()

find_package(Threads REQUIRED)
include(CTest)
include(../linux/cmake/ocl.cmake)

foreach(module common protocol ipc)
  add_subdirectory(${OCL_LINUX_DIR}/${module} ${module})
endforeach()
if(NOT MSVC)
  find_package(PkgConfig REQUIRED)
  find_package(OpenSSL 3.0 REQUIRED COMPONENTS SSL)
  foreach(module transport video joycon server gui)
    add_subdirectory(${OCL_LINUX_DIR}/${module} ${module})
  endforeach()
endif()
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/driver/CMakeLists.txt)
  add_subdirectory(driver)
endif()
