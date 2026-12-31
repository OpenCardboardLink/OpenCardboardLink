# The SteamVR driver. The build leaves a complete driver folder in <build>/driver/opencardboardlink.
set(SHARED ${OCL_LINUX_DIR}/driver)
add_library(ocl_driver_core STATIC
  src/d3d11_compositor.cpp src/d3d11_direct_mode.cpp
  ${SHARED}/src/controller.cpp ${SHARED}/src/convert.cpp ${SHARED}/src/frame_sink.cpp ${SHARED}/src/hmd.cpp
  ${SHARED}/src/layer.cpp ${SHARED}/src/link.cpp ${SHARED}/src/presents.cpp ${SHARED}/src/provider.cpp
  ${SHARED}/src/vsync.cpp)
target_include_directories(ocl_driver_core PUBLIC src ${SHARED}/src)
target_include_directories(ocl_driver_core SYSTEM PUBLIC ${SHARED}/third_party/openvr)
target_link_libraries(ocl_driver_core PUBLIC ocl_ipc d3d11 dxgi d3dcompiler winmm)
ocl_target(ocl_driver_core)

set(OCL_DRIVER_DIR ${CMAKE_BINARY_DIR}/driver/opencardboardlink)
add_library(ocl_driver MODULE ${SHARED}/src/factory.cpp)
target_link_libraries(ocl_driver PRIVATE ocl_driver_core)
set_target_properties(ocl_driver PROPERTIES PREFIX "" OUTPUT_NAME driver_opencardboardlink)
# The expression keeps Visual Studio from adding a folder for the configuration.
set_target_properties(ocl_driver PROPERTIES LIBRARY_OUTPUT_DIRECTORY $<1:${OCL_DRIVER_DIR}/bin/win64>)
ocl_target(ocl_driver)
if(MINGW)
  target_link_options(ocl_driver PRIVATE -static)
endif()

add_custom_target(ocl_driver_resources ALL
  COMMAND ${CMAKE_COMMAND} -E make_directory ${OCL_DRIVER_DIR}/resources
  COMMAND ${CMAKE_COMMAND} -E copy ${SHARED}/resources/driver.vrdrivermanifest ${OCL_DRIVER_DIR}/
  COMMAND ${CMAKE_COMMAND} -E copy_directory ${SHARED}/resources/input ${OCL_DRIVER_DIR}/resources/input
  COMMAND ${CMAKE_COMMAND} -E copy_directory ${SHARED}/resources/settings ${OCL_DRIVER_DIR}/resources/settings
  VERBATIM)
add_dependencies(ocl_driver ocl_driver_resources)

if(BUILD_TESTING)
  ocl_test(driver_convert_test SOURCES ${SHARED}/tests/convert_test.cpp LIBS ocl_driver_core)
  foreach(test driver_test driver_frames_test)
    ocl_test(${test}
      SOURCES ${SHARED}/tests/${test}.cpp ${SHARED}/tests/fake_vrserver.cpp tests/d3d11_resources.cpp
      LIBS ocl_driver_core)
    target_include_directories(${test} PRIVATE tests)
    target_compile_definitions(${test} PRIVATE DRIVER_DIR="${OCL_DRIVER_DIR}")
    add_dependencies(${test} ocl_driver)
    set_tests_properties(${test} PROPERTIES TIMEOUT 120 SKIP_RETURN_CODE 77)
  endforeach()
endif()
