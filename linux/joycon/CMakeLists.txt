if(WIN32)
  set(OCL_JOYCON_BUS ${OCL_WINDOWS_DIR}/joycon/src/windows_hid.cpp)
else()
  set(OCL_JOYCON_BUS src/hidraw.cpp)
endif()
add_library(ocl_joycon STATIC
  ${OCL_JOYCON_BUS}
  src/arms.cpp
  src/fusion.cpp
  src/joycons.cpp
  src/link.cpp
  src/report.cpp)
target_include_directories(ocl_joycon PUBLIC include PRIVATE src)
target_link_libraries(ocl_joycon PUBLIC ocl_common Threads::Threads)
if(WIN32)
  target_link_libraries(ocl_joycon PRIVATE hid setupapi)
endif()
ocl_target(ocl_joycon)

add_executable(ocl-joycon-test tools/joycon_test.cpp)
target_link_libraries(ocl-joycon-test PRIVATE ocl_joycon)
ocl_target(ocl-joycon-test)

install(TARGETS ocl-joycon-test RUNTIME DESTINATION bin)
if(NOT WIN32)
  install(FILES 71-opencardboardlink-joycon.rules DESTINATION lib/udev/rules.d)
endif()

set(OCL_JOYCON_TESTS report fusion arms link)
if(NOT WIN32)
  list(APPEND OCL_JOYCON_TESTS joycons)  # plays the Joy-Cons over Unix sockets
endif()
foreach(name ${OCL_JOYCON_TESTS})
  ocl_test(joycon_${name}_test SOURCES tests/${name}_test.cpp LIBS ocl_joycon)
  if(TARGET joycon_${name}_test)
    target_include_directories(joycon_${name}_test PRIVATE src)
  endif()
endforeach()
