# The logic of the PC client. It only needs the interfaces of the hardware modules, not the modules themselves. The tests
# use fakes instead.
if(WIN32)
  set(OCL_SERVER_PC ${OCL_WINDOWS_DIR}/server/src/pc.cpp)
else()
  set(OCL_SERVER_PC src/pc.cpp)
endif()
add_library(ocl_server STATIC ${OCL_SERVER_PC} src/config.cpp src/decisions.cpp src/driver_link.cpp src/sender.cpp src/server.cpp
  src/session.cpp src/steamvr.cpp src/test_pattern.cpp src/tracker.cpp src/video_pipeline.cpp)
target_include_directories(ocl_server PUBLIC src ../transport/include ../video/include ../joycon/include)
target_link_libraries(ocl_server PUBLIC ocl_common ocl_protocol ocl_ipc Threads::Threads)
target_compile_definitions(ocl_server PRIVATE OCL_SOURCE_DIR="${OCL_LINUX_DIR}")
if(WIN32)
  target_link_libraries(ocl_server PRIVATE setupapi winmm)
endif()
ocl_target(ocl_server)
# Draws whole frames, so it is optimized in debug builds too.
set_source_files_properties(src/test_pattern.cpp PROPERTIES COMPILE_OPTIONS -O2)

foreach(name config decisions sender session server steamvr video_pipeline)
  ocl_test(server_${name}_test SOURCES tests/${name}_test.cpp LIBS ocl_server)
endforeach()
if(BUILD_TESTING)
  set_tests_properties(server_server_test PROPERTIES RUN_SERIAL ON)
endif()

# A simulated phone, for trying the PC side without one. It listens on 127.0.0.1 only.
add_executable(ocl-phone-sim sim/main.cpp)
target_link_libraries(ocl-phone-sim PRIVATE ocl_common ocl_protocol OpenSSL::SSL Threads::Threads)
ocl_target(ocl-phone-sim)
pkg_check_modules(OCL_SIM_AV IMPORTED_TARGET libavcodec libavutil)
if(OCL_SIM_AV_FOUND)
  target_link_libraries(ocl-phone-sim PRIVATE PkgConfig::OCL_SIM_AV)
  target_compile_definitions(ocl-phone-sim PRIVATE OCL_SIM_DECODES)
endif()

if(TARGET ocl_transport AND TARGET ocl_video AND TARGET ocl_joycon)
  add_library(ocl_client STATIC src/client.cpp)
  target_link_libraries(ocl_client PUBLIC ocl_server ocl_transport ocl_video ocl_joycon)
  ocl_target(ocl_client)
  add_executable(opencardboardlink src/main.cpp)
  ocl_program(opencardboardlink)
  target_link_libraries(opencardboardlink PRIVATE ocl_client)
  target_compile_definitions(opencardboardlink PRIVATE OCL_VERSION="${PROJECT_VERSION}")
  ocl_target(opencardboardlink)
  install(TARGETS opencardboardlink ocl-phone-sim RUNTIME DESTINATION bin)

  if(BUILD_TESTING)
    set(OCL_END_TO_END sh ${CMAKE_CURRENT_SOURCE_DIR}/tests/end_to_end.sh)
    add_test(NAME end_to_end_small COMMAND ${OCL_END_TO_END}
      $<TARGET_FILE:opencardboardlink> $<TARGET_FILE:ocl-phone-sim> --size 640x384 --seconds 4 --min-frames 30)
    add_test(NAME end_to_end_decoder_that_holds_frames COMMAND ${OCL_END_TO_END}
      $<TARGET_FILE:opencardboardlink> $<TARGET_FILE:ocl-phone-sim> --size 640x384 --hold 4 --seconds 8 --min-frames 150)
    add_test(NAME end_to_end_wifi COMMAND ${OCL_END_TO_END}
      $<TARGET_FILE:opencardboardlink> $<TARGET_FILE:ocl-phone-sim> --wifi --size 640x384 --video-fps 30 --seconds 5 --min-frames 60)
    # At full size a slow machine manages only a few frames in a second. The test is that they are right, not how many.
    add_test(NAME end_to_end_full_size COMMAND ${OCL_END_TO_END}
      $<TARGET_FILE:opencardboardlink> $<TARGET_FILE:ocl-phone-sim> --seconds 6 --min-frames 3)
    set_tests_properties(end_to_end_small end_to_end_wifi end_to_end_decoder_that_holds_frames end_to_end_full_size PROPERTIES RUN_SERIAL ON TIMEOUT 90)
  endif()
else()
  message(STATUS "opencardboardlink is not built: the transport, video or joycon module is missing")
endif()
