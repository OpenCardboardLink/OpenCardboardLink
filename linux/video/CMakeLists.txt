# FFmpeg 6.1 is the oldest version with every API used here.
pkg_check_modules(OCL_FFMPEG REQUIRED IMPORTED_TARGET libavcodec>=60.31 libavutil>=58.29)

add_library(ocl_video STATIC src/color.cpp src/h26x.cpp src/video_encoder.cpp)
target_include_directories(ocl_video PUBLIC include PRIVATE src)
target_link_libraries(ocl_video PUBLIC ocl_common PRIVATE PkgConfig::OCL_FFMPEG)
ocl_target(ocl_video)
# Color conversion runs on every pixel of every frame, so it is optimized in debug builds too.
set_source_files_properties(src/color.cpp PROPERTIES COMPILE_OPTIONS -O3)

add_executable(ocl-video-bench tools/bench.cpp)
target_link_libraries(ocl-video-bench PRIVATE ocl_video)
target_include_directories(ocl-video-bench PRIVATE src)
ocl_target(ocl-video-bench)

ocl_test(video_format_test SOURCES tests/video_format_test.cpp LIBS ocl_video)
ocl_test(video_encoder_test SOURCES tests/video_encoder_test.cpp LIBS ocl_video PkgConfig::OCL_FFMPEG)
if(BUILD_TESTING)
  target_include_directories(video_format_test PRIVATE src)
  target_include_directories(video_encoder_test PRIVATE src)
endif()
