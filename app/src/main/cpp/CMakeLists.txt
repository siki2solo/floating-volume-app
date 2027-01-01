cmake_minimum_required(VERSION 3.22.1)
project(ferrite_asm_jni LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Enable function/data section splitting for C/C++ (excluding ASM) so linker GC trims unused llama.cpp code
add_compile_options(
    $<$<COMPILE_LANGUAGE:C,CXX>:-ffunction-sections>
    $<$<COMPILE_LANGUAGE:C,CXX>:-fdata-sections>
    $<$<AND:$<COMPILE_LANGUAGE:C,CXX>,$<CONFIG:Release>>:-O3>
)

find_library(log-lib log)
find_library(android-lib android)

add_library(llm_asm_jni SHARED
    llm_asm_jni_bridge.cpp
    llm_asm_arm64_neon.S
)

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
    set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)

    add_subdirectory(llama.cpp llama_build)

    target_compile_definitions(llm_asm_jni PRIVATE FERRITE_HAS_LLAMA_MTMD=1)
    target_include_directories(llm_asm_jni PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/include"
        "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/ggml/include"
        "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/tools/mtmd"
        "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/common"
    )
    target_link_libraries(llm_asm_jni PRIVATE
        mtmd
        llama
        ggml
        ${log-lib}
        ${android-lib}
    )
else()
    message(WARNING "llama.cpp directory not found; building stub runtime. Clone https://github.com/ggml-org/llama.cpp into app/src/main/cpp/llama.cpp")
    target_compile_definitions(llm_asm_jni PRIVATE FERRITE_HAS_LLAMA_MTMD=0)
    target_link_libraries(llm_asm_jni PRIVATE
        ${log-lib}
        ${android-lib}
    )
endif()

# Android 15/16+ 16 KB memory page alignment invariant for arm64-v8a + RELRO + hidden symbols
target_link_options(llm_asm_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,relro,-z,now"
    "-Wl,--exclude-libs,ALL"
    "-Wl,--gc-sections"
)
