# The SteamVR driver. The build leaves a complete driver folder in <build>/driver/opencardboardlink.
find_program(GLSLANG_VALIDATOR glslangValidator)
find_path(VULKAN_INCLUDE_DIR vulkan/vulkan_core.h)
if(NOT GLSLANG_VALIDATOR OR NOT VULKAN_INCLUDE_DIR)
  message(FATAL_ERROR "The SteamVR driver needs glslangValidator and the Vulkan headers (Ubuntu: glslang-tools libvulkan-dev)")
endif()

set(OCL_SHADER_DIR ${CMAKE_CURRENT_BINARY_DIR}/shaders)
file(MAKE_DIRECTORY ${OCL_SHADER_DIR})
foreach(shader layer.vert layer.frag)
  string(REPLACE "." "_" symbol ${shader})
  add_custom_command(
    OUTPUT ${OCL_SHADER_DIR}/${symbol}.h
    COMMAND ${GLSLANG_VALIDATOR} -V --target-env vulkan1.1 --vn k_${symbol} -o ${OCL_SHADER_DIR}/${symbol}.h
            ${CMAKE_CURRENT_SOURCE_DIR}/src/shaders/${shader}
    DEPENDS src/shaders/${shader}
    VERBATIM)
  list(APPEND OCL_SHADER_HEADERS ${OCL_SHADER_DIR}/${symbol}.h)
endforeach()

# Everything but the entry point, so that the tests can use the parts too.
add_library(ocl_driver_core STATIC
  src/compositor.cpp src/controller.cpp src/convert.cpp src/direct_mode.cpp src/frame_sink.cpp src/hmd.cpp src/layer.cpp
  src/link.cpp src/presents.cpp src/provider.cpp src/vsync.cpp src/vulkan.cpp ${OCL_SHADER_HEADERS})
target_include_directories(ocl_driver_core PUBLIC src PRIVATE ${OCL_SHADER_DIR})
target_include_directories(ocl_driver_core SYSTEM PUBLIC third_party/openvr ${VULKAN_INCLUDE_DIR})
target_link_libraries(ocl_driver_core PUBLIC ocl_ipc Threads::Threads ${CMAKE_DL_LIBS})
set_target_properties(ocl_driver_core PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
ocl_target(ocl_driver_core)

set(OCL_DRIVER_DIR ${CMAKE_BINARY_DIR}/driver/opencardboardlink)
add_library(ocl_driver MODULE src/factory.cpp)
target_link_libraries(ocl_driver PRIVATE ocl_driver_core)
# vrserver runs in the Steam Linux Runtime, whose libstdc++ may be older than the one this was built with.
target_link_options(ocl_driver PRIVATE -static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL
  -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/driver.map)
set_target_properties(ocl_driver PROPERTIES
  PREFIX "" OUTPUT_NAME driver_opencardboardlink LIBRARY_OUTPUT_DIRECTORY ${OCL_DRIVER_DIR}/bin/linux64
  LINK_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/driver.map
  CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
ocl_target(ocl_driver)

set(OCL_DRIVER_RESOURCES
  driver.vrdrivermanifest
  resources/input/opencardboardlink_controller_profile.json
  resources/input/opencardboardlink_controller_remapping.json
  resources/input/opencardboardlink_legacy_bindings.json
  resources/settings/default.vrsettings)
foreach(file ${OCL_DRIVER_RESOURCES})
  string(REGEX REPLACE "^driver.vrdrivermanifest$" "resources/driver.vrdrivermanifest" source ${file})
  add_custom_command(OUTPUT ${OCL_DRIVER_DIR}/${file}
    COMMAND ${CMAKE_COMMAND} -E copy ${CMAKE_CURRENT_SOURCE_DIR}/${source} ${OCL_DRIVER_DIR}/${file}
    DEPENDS ${source} VERBATIM)
  list(APPEND OCL_DRIVER_COPIES ${OCL_DRIVER_DIR}/${file})
endforeach()
add_custom_target(ocl_driver_resources ALL DEPENDS ${OCL_DRIVER_COPIES})
add_dependencies(ocl_driver ocl_driver_resources)

install(TARGETS ocl_driver LIBRARY DESTINATION share/opencardboardlink/driver/opencardboardlink/bin/linux64)
install(FILES resources/driver.vrdrivermanifest DESTINATION share/opencardboardlink/driver/opencardboardlink)
install(DIRECTORY resources/input resources/settings
  DESTINATION share/opencardboardlink/driver/opencardboardlink/resources)

if(BUILD_TESTING)
  ocl_test(driver_convert_test SOURCES tests/convert_test.cpp LIBS ocl_driver_core)
  foreach(test driver_test driver_frames_test)
    ocl_test(${test} SOURCES tests/${test}.cpp tests/fake_vrserver.cpp tests/vulkan_resources.cpp LIBS ocl_driver_core)
    target_compile_definitions(${test} PRIVATE DRIVER_DIR="${OCL_DRIVER_DIR}")
    add_dependencies(${test} ocl_driver)
    set_tests_properties(${test} PROPERTIES TIMEOUT 120 SKIP_RETURN_CODE 77)
  endforeach()
endif()
