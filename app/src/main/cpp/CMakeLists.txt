cmake_minimum_required(VERSION 3.22)

# The Android Gradle plugin passes Debug for debug variants; ggml at -O0 is far too slow for typing, so always optimise.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
project(meltype_zenz C CXX)

set(LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/llama.cpp")
if(NOT EXISTS "${LLAMA_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp source missing. Run: python tools/fetch_zenz_assets.py")
endif()

# Only ggml + llama as static libraries, CPU backend only, no server / tools / examples / network code.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_WEBUI OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_INSTALL_VERSION "0.0.0" CACHE STRING "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK OFF CACHE BOOL "" FORCE)
# Baseline that every arm64 phone from the last years has (dot product instructions); override with -DMELTYPE_ARM_ARCH=...
if(NOT DEFINED MELTYPE_ARM_ARCH)
    set(MELTYPE_ARM_ARCH "armv8.2-a+dotprod")
endif()
set(GGML_CPU_ARM_ARCH "${MELTYPE_ARM_ARCH}" CACHE STRING "" FORCE)

add_subdirectory("${LLAMA_DIR}" llama.cpp EXCLUDE_FROM_ALL)

add_library(zenzjni SHARED zenz_jni.cpp)
target_include_directories(zenzjni PRIVATE "${LLAMA_DIR}/include" "${LLAMA_DIR}/ggml/include")
target_compile_options(zenzjni PRIVATE -O2 -fvisibility=hidden)
target_link_libraries(zenzjni PRIVATE llama ggml log)
target_link_options(zenzjni PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
