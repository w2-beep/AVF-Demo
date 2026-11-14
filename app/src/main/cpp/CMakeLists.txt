cmake_minimum_required(VERSION 3.22.1)
project("audio_video_framework_demo")

# ----------------------------------------------------------------------------
# Pull avf in as a subdirectory.
#
# AVF_ROOT can be overridden from Gradle (via android.defaultConfig
# .externalNativeBuild.cmake.arguments). Default: sibling of this demo project.
# ----------------------------------------------------------------------------
if(NOT DEFINED AVF_ROOT)
    set(AVF_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../avf"
        CACHE PATH "Path to the avf source tree")
endif()

get_filename_component(AVF_ROOT_ABS "${AVF_ROOT}" ABSOLUTE)
if(NOT EXISTS "${AVF_ROOT_ABS}/CMakeLists.txt")
    message(FATAL_ERROR
        "AVF not found at ${AVF_ROOT_ABS}. "
        "Override -DAVF_ROOT=<path> in app/build.gradle.kts.")
endif()
message(STATUS "Demo: AVF_ROOT = ${AVF_ROOT_ABS}")

# Disable avf's unit tests in the demo build — they require gtest which we
# don't pull in here.
set(AVF_BUILD_TESTS OFF CACHE BOOL "" FORCE)

add_subdirectory(${AVF_ROOT_ABS} ${CMAKE_BINARY_DIR}/avf-build)

# ----------------------------------------------------------------------------
# Demo JNI shared library.
# ----------------------------------------------------------------------------
add_library(${CMAKE_PROJECT_NAME} SHARED
    native_player.cc
    native_editor.cc
    native_capture.cc)

target_compile_features(${CMAKE_PROJECT_NAME} PRIVATE cxx_std_17)

target_link_libraries(${CMAKE_PROJECT_NAME}
    PRIVATE
        avf::core
        android
        log)
