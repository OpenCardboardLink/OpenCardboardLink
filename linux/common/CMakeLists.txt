add_library(ocl_common INTERFACE)
target_include_directories(ocl_common INTERFACE include)
ocl_test(math_test SOURCES tests/math_test.cpp)
