cmake_minimum_required(VERSION 3.22.1)
project("tinyasrvoice")

set(APP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../")
set(WORKSPACE_DIR "${APP_DIR}../")

add_library(tinyasr_static STATIC IMPORTED)
set_target_properties(tinyasr_static PROPERTIES
    IMPORTED_LOCATION "${APP_DIR}native/${ANDROID_ABI}/libtinyasr.a")

add_library(tinyasr_jni SHARED tinyasr_jni.cpp)
target_include_directories(tinyasr_jni PRIVATE "${WORKSPACE_DIR}tinyasr/include")
target_link_libraries(tinyasr_jni tinyasr_static dl m log)
# Google Play requires 16 KB ELF page alignment for targetSdk 35+ (arm64)
target_link_options(tinyasr_jni PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
