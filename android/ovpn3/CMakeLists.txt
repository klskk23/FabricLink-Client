# OpenVPN3 Core ClientAPI as a JNI library (SWIG-generated Java bindings) for Android.
cmake_minimum_required(VERSION 3.22)
project(ovpn3jni CXX)

set(OVPN3_DIR "" CACHE PATH "OpenVPN3 Core source checkout")
if(NOT EXISTS "${OVPN3_DIR}/client/ovpncli.i")
  message(FATAL_ERROR "OVPN3_DIR must point to an openvpn3 checkout")
endif()

list(APPEND CMAKE_MODULE_PATH "${OVPN3_DIR}/cmake")
include(findcoredeps)

find_package(SWIG 4 REQUIRED COMPONENTS java)
include(UseSWIG)

set(JAVA_OUT "${CMAKE_BINARY_DIR}/java/net/openvpn/ovpn3")
set_property(SOURCE "${OVPN3_DIR}/client/ovpncli.i" PROPERTY CPLUSPLUS ON)
set_property(SOURCE "${OVPN3_DIR}/client/ovpncli.i" PROPERTY COMPILE_OPTIONS -package net.openvpn.ovpn3)
set_property(SOURCE "${OVPN3_DIR}/client/ovpncli.i" PROPERTY COMPILE_DEFINITIONS OPENVPN_PLATFORM_ANDROID)

swig_add_library(ovpn3
  TYPE SHARED
  LANGUAGE java
  OUTPUT_DIR "${JAVA_OUT}"
  SOURCES "${OVPN3_DIR}/client/ovpncli.i" "${OVPN3_DIR}/client/ovpncli.cpp")
set_property(TARGET ovpn3 PROPERTY SWIG_INCLUDE_DIRECTORIES "${OVPN3_DIR}" "${OVPN3_DIR}/client")
set_property(TARGET ovpn3 PROPERTY SWIG_GENERATED_COMPILE_OPTIONS
  -Wno-deprecated-declarations -Wno-sometimes-uninitialized -Wno-unused-function)

# Bionic has pthread in libc; findcoredeps links "pthread" on UNIX, so shadow it with an empty target.
add_library(pthread INTERFACE)
add_core_dependencies(ovpn3)
target_include_directories(ovpn3 PRIVATE "${OVPN3_DIR}/client")
target_compile_definitions(ovpn3 PRIVATE OPENVPN_PLATFORM_ANDROID ASIO_NO_DEPRECATED)
target_link_libraries(ovpn3 log)
target_link_options(ovpn3 PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
