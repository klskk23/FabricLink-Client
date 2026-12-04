# OpenVPN3 Core ClientAPI plus the Objective-C wrapper (src/FLOpenVPN.*) as a
# static library for iOS (and macOS, for the tunnel core's end-to-end test). build.sh merges it with OpenSSL and lz4 into
# FLOpenVPN.xcframework.
cmake_minimum_required(VERSION 3.22)
project(flopenvpn CXX OBJCXX)

set(OVPN3_DIR "" CACHE PATH "OpenVPN3 Core source checkout")
if(NOT EXISTS "${OVPN3_DIR}/client/ovpncli.cpp")
  message(FATAL_ERROR "OVPN3_DIR must point to an openvpn3 checkout")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(asio CONFIG REQUIRED)
find_package(lz4 CONFIG REQUIRED)
find_package(OpenSSL REQUIRED)

add_library(FLOpenVPN STATIC
  src/FLOpenVPN.mm
  "${OVPN3_DIR}/client/ovpncli.cpp"
  "${OVPN3_DIR}/openvpn/crypto/data_epoch.cpp")
# On iOS the core includes UIKit (openvpn/netconf/hwaddr.hpp), so it is Objective-C++.
set_source_files_properties("${OVPN3_DIR}/client/ovpncli.cpp" PROPERTIES LANGUAGE OBJCXX)
target_include_directories(FLOpenVPN PRIVATE "${OVPN3_DIR}" "${OVPN3_DIR}/client" src)
# The definitions OpenVPN3's own cmake/findcoredeps.cmake sets (it needs
# pkg-config, which this build avoids).
target_compile_definitions(FLOpenVPN PRIVATE ASIO_STANDALONE USE_ASIO HAVE_LZ4 USE_OPENSSL ASIO_NO_DEPRECATED)
# macOS (the CI end-to-end test of the tunnel core): the same tun builder
# interface as on iOS instead of the core's own utun handling.
if(NOT CMAKE_SYSTEM_NAME STREQUAL "iOS")
  target_compile_definitions(FLOpenVPN PRIVATE USE_TUN_BUILDER)
endif()
target_link_libraries(FLOpenVPN PRIVATE asio::asio lz4::lz4 OpenSSL::SSL OpenSSL::Crypto)
target_compile_options(FLOpenVPN PRIVATE -fobjc-arc -fvisibility=hidden
  -Wno-deprecated-declarations -Wno-enum-enum-conversion)
