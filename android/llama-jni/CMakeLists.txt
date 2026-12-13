cmake_minimum_required(VERSION 3.22.1)
project(buddy_llama_jni LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Pinned llama.cpp release tag (do not track floating main/master).
set(BUDDY_PINNED_LLAMA_CPP_TAG "b9999" CACHE STRING "Pinned llama.cpp release tag")
set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/llama.cpp")

if(DEFINED ANDROID_ABI)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_SYSTEM_ARCH "ARM")
        set(GGML_CPU_KLEIDIAI ON)
        set(GGML_OPENMP ON)
    else()
        set(GGML_SYSTEM_ARCH "GENERIC")
        set(GGML_CPU_KLEIDIAI OFF)
        set(GGML_OPENMP OFF)
    endif()
endif()

add_library(
    buddy_llama_jni
    SHARED
    src/main/cpp/buddy_llama_jni.cpp
)

target_include_directories(
    buddy_llama_jni
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/src/main/cpp
)

if(EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "Buddy-Mobile-AI: Building vendored llama.cpp (${BUDDY_PINNED_LLAMA_CPP_TAG}) from ${LLAMA_CPP_DIR}")
    add_subdirectory(${LLAMA_CPP_DIR} llama_cpp_build EXCLUDE_FROM_ALL)

    target_compile_definitions(buddy_llama_jni PRIVATE
        BUDDY_HAS_LLAMA_CPP=1
        GGML_SYSTEM_ARCH=${GGML_SYSTEM_ARCH}
        GGML_CPU_KLEIDIAI=$<BOOL:${GGML_CPU_KLEIDIAI}>
        GGML_OPENMP=$<BOOL:${GGML_OPENMP}>
    )

    target_include_directories(buddy_llama_jni PRIVATE
        ${LLAMA_CPP_DIR}
        ${LLAMA_CPP_DIR}/common
        ${LLAMA_CPP_DIR}/include
        ${LLAMA_CPP_DIR}/ggml/include
        ${LLAMA_CPP_DIR}/ggml/src
    )

    target_link_libraries(buddy_llama_jni PRIVATE
        llama
        llama-common
        android
        log
    )
else()
    message(FATAL_ERROR "Vendored llama.cpp not found at ${LLAMA_CPP_DIR}")
endif()
