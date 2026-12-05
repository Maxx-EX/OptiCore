cmake_minimum_required(VERSION 3.22.1)
project(opticore C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(opticore SHARED
        oc_pipeline.cpp
        oc_dng.cpp
        oc_jni.cpp)

target_compile_options(opticore PRIVATE
        -O3 -ffast-math -fno-exceptions -fno-rtti -fvisibility=hidden)

if (ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(opticore PRIVATE -mfpu=neon)
endif ()

find_library(log-lib log)
target_link_libraries(opticore ${log-lib} m)