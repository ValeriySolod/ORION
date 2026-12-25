cmake_minimum_required(VERSION 3.22.1)
project(orion_bluray LANGUAGES C CXX)

add_library(bluray SHARED IMPORTED)
set_target_properties(bluray PROPERTIES
    IMPORTED_LOCATION "${ORION_BLURAY_PREFIX}/lib/${ANDROID_ABI}/libbluray.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ORION_BLURAY_PREFIX}/include")

add_library(orion_bluray SHARED bluray.cpp)
target_compile_features(orion_bluray PRIVATE cxx_std_17)
target_link_libraries(orion_bluray PRIVATE bluray log dl)

# MVC decoding: edge264 sources at ORION_EDGE264_SOURCE (pinned in build-mvc-android.py).
if(ORION_EDGE264_SOURCE)
    enable_language(C)
    add_library(edge264 OBJECT ${ORION_EDGE264_SOURCE}/src/edge264.c)
    target_compile_options(edge264 PRIVATE -std=gnu11 -O3 -flax-vector-conversions -Wno-override-init -fvisibility=hidden)
    target_compile_definitions(edge264 PRIVATE EDGE264_BUILD NDEBUG)
    add_library(orion_mvc SHARED mvc.cpp $<TARGET_OBJECTS:edge264>)
    target_compile_features(orion_mvc PRIVATE cxx_std_17)
    target_compile_definitions(orion_mvc PRIVATE EDGE264_BUILD)
    target_include_directories(orion_mvc PRIVATE ${ORION_EDGE264_SOURCE})
    target_link_libraries(orion_mvc PRIVATE android)
endif()
