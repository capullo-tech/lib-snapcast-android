cmake_minimum_required(VERSION 3.14)

project(lib_snapcast_android LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Enable size optimization and section garbage collection across snapcast static libs and JNI bridge
add_compile_options(
    -ffunction-sections
    -fdata-sections
    $<$<NOT:$<CONFIG:Debug>>:-Os>
)

set(BUILD_ANDROID_JNI ON CACHE BOOL "Build static core libraries for in-process JNI integration" FORCE)
set(BUILD_SERVER ON CACHE BOOL "Build Snapserver" FORCE)
set(BUILD_CLIENT ON CACHE BOOL "Build Snapclient" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "Build tests" FORCE)

add_subdirectory(snapcast)

add_library(snapcast_jni SHARED
    jni/jni_pcm_stream.cpp
    jni/jni_stream_control.cpp
    jni/jni_bridge.cpp
)

if(NOT ANDROID)
    find_package(JNI REQUIRED)
    target_include_directories(snapcast_jni PRIVATE ${JNI_INCLUDE_DIRS})
endif()

target_link_libraries(snapcast_jni PRIVATE
    snapserver_core
    snapclient_core
)

target_link_options(snapcast_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
    "-Wl,--exclude-libs,ALL"
    "-Wl,-Bsymbolic"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/jni/exports.map"
)

if(ANDROID)
    # lld identical code folding deduplicates Boost.Beast / Boost.Asio template instantiations
    target_link_options(snapcast_jni PRIVATE "-Wl,--icf=all")
endif()

set_target_properties(snapcast_jni PROPERTIES
    LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/jni/exports.map"
)
