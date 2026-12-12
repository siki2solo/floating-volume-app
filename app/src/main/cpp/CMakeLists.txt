cmake_minimum_required(VERSION 3.22.1)
project(ferrite_asm_jni LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

find_library(log-lib log)
find_library(android-lib android)

# Standalone ARM64 NEON Assembly GGUF Engine (zero MediaPipe / zero llama.cpp bloat)
add_library(llm_asm_jni SHARED
    llm_asm_jni_bridge.cpp
    llm_asm_arm64_neon.S
)

# Android 15/16+ 16 KB memory page alignment invariant for arm64-v8a
target_link_options(llm_asm_jni PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(llm_asm_jni PRIVATE
    ${log-lib}
    ${android-lib}
)
