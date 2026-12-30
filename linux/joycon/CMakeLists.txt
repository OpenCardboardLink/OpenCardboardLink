add_library(ocl_joycon STATIC
  src/arms.cpp
  src/fusion.cpp
  src/hidraw.cpp
  src/joycons.cpp
  src/link.cpp
  src/report.cpp)
target_include_directories(ocl_joycon PUBLIC include PRIVATE src)
target_link_libraries(ocl_joycon PUBLIC ocl_common Threads::Threads)
ocl_target(ocl_joycon)

add_executable(ocl-joycon-test tools/joycon_test.cpp)
target_link_libraries(ocl-joycon-test PRIVATE ocl_joycon)
ocl_target(ocl-joycon-test)

install(TARGETS ocl-joycon-test RUNTIME DESTINATION bin)
install(FILES 71-opencardboardlink-joycon.rules DESTINATION lib/udev/rules.d)

foreach(name report fusion arms link joycons)
  ocl_test(joycon_${name}_test SOURCES tests/${name}_test.cpp LIBS ocl_joycon)
  if(TARGET joycon_${name}_test)
    target_include_directories(joycon_${name}_test PRIVATE src)
  endif()
endforeach()
