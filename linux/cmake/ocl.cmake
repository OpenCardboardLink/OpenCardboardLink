# Shared by linux/ and windows/, which build the same modules with other platform files.
set(OCL_LINUX_DIR ${CMAKE_CURRENT_LIST_DIR}/..)
set(OCL_WINDOWS_DIR ${CMAKE_CURRENT_LIST_DIR}/../../windows)

# Every module calls these, so warnings and tests are set up the same way.
function(ocl_target name)
  if(MSVC)
    # C4100 and C4458: unused parameters and shadowed members, which SteamVR's header has many of. C5030: gnu attributes.
    target_compile_options(${name} PRIVATE /W4 /wd4100 /wd4458 /wd4324 /wd5030 /utf-8 /permissive-)
    return()
  endif()
  target_compile_options(${name} PRIVATE -Wall -Wextra -Wshadow -Wconversion -Wno-sign-conversion -Wno-missing-field-initializers)
endfunction()

# For programs that people start.
function(ocl_program name)
  if(WIN32)
    target_sources(${name} PRIVATE ${OCL_WINDOWS_DIR}/resources/program.rc)
  endif()
endfunction()

function(ocl_test name)
  cmake_parse_arguments(T "" "" "SOURCES;LIBS" ${ARGN})
  if(BUILD_TESTING)
    add_executable(${name} ${T_SOURCES})
    target_link_libraries(${name} PRIVATE ocl_common ${T_LIBS})
    ocl_target(${name})
    add_test(NAME ${name} COMMAND ${name})
  endif()
endfunction()
