pkg_check_modules(LIBUSB REQUIRED IMPORTED_TARGET libusb-1.0>=1.0.21)

if(WIN32)
  set(OCL_TRANSPORT_PLATFORM ${OCL_WINDOWS_DIR}/transport/src/platform.cpp)
else()
  set(OCL_TRANSPORT_PLATFORM src/platform.cpp)
endif()
add_library(ocl_transport STATIC src/android_usb.cpp src/loopback.cpp src/usb_connector.cpp src/usb_link.cpp
  src/wifi.cpp ${OCL_TRANSPORT_PLATFORM})
target_include_directories(ocl_transport PUBLIC include PRIVATE src)
target_link_libraries(ocl_transport PUBLIC ocl_common ocl_protocol PRIVATE PkgConfig::LIBUSB OpenSSL::SSL Threads::Threads)
if(WIN32)
  target_link_libraries(ocl_transport PUBLIC ws2_32 iphlpapi)
endif()
ocl_target(ocl_transport)

ocl_test(loopback_test SOURCES tests/loopback_test.cpp LIBS ocl_transport Threads::Threads)

ocl_test(wifi_test SOURCES tests/wifi_test.cpp LIBS ocl_transport OpenSSL::SSL Threads::Threads)

# The same sources against a pretend libusb with pretend phones, so this needs no hardware.
ocl_test(usb_test SOURCES tests/usb_test.cpp tests/fake_libusb.cpp src/android_usb.cpp src/usb_connector.cpp
         src/usb_link.cpp LIBS Threads::Threads)
if(TARGET usb_test)
  target_include_directories(usb_test PRIVATE include src ${LIBUSB_INCLUDE_DIRS})
endif()

if(NOT WIN32)
  # Must sort before systemd's 73-seat-late.rules, which acts on the uaccess tag.
  install(FILES 70-opencardboardlink-usb.rules DESTINATION lib/udev/rules.d)
endif()
