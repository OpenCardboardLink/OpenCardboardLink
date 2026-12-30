add_library(ocl_common INTERFACE)
target_include_directories(ocl_common INTERFACE include)
ocl_test(math_test SOURCES tests/math_test.cpp)
if(WIN32)
  target_link_libraries(ocl_common INTERFACE ws2_32)  # posix.h
endif()
