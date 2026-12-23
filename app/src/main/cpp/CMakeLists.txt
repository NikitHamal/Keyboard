cmake_minimum_required(VERSION 3.22.1)
project("tlm_neon" LANGUAGES CXX)

find_library(log-lib log)

add_library(tlm_neon SHARED tlm_neon.cpp tlm_engine.cpp tlm_gguf_jni.cpp)
target_compile_features(tlm_neon PRIVATE cxx_std_17)
target_compile_options(tlm_neon PRIVATE -O3 -fno-math-errno -ffp-contract=fast -fno-exceptions -fno-rtti)

if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(tlm_neon PRIVATE -mfpu=neon)
endif()

target_link_libraries(tlm_neon ${log-lib})

add_library(shrota_gguf SHARED shrota_jni.cpp)
target_compile_features(shrota_gguf PRIVATE cxx_std_17)
target_compile_options(shrota_gguf PRIVATE -O3 -fno-math-errno -ffp-contract=fast -fno-exceptions -fno-rtti)

if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(shrota_gguf PRIVATE -mfpu=neon)
endif()

target_link_libraries(shrota_gguf ${log-lib})

