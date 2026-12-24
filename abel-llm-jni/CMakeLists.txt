cmake_minimum_required(VERSION 3.22)
project(abel_llm_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(LLAMA_CPP_DIR "" CACHE PATH "Path to pinned llama.cpp source checkout")
if(NOT LLAMA_CPP_DIR OR NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "Set -DLLAMA_CPP_DIR=/path/to/llama.cpp")
endif()

# Self-contained CPU-only static link; zero external shared runtime libs.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)

add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

add_library(abel_llm_core STATIC
    src/abel_llm_core.cpp
)
target_include_directories(abel_llm_core PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
    "${LLAMA_CPP_DIR}/include"
    "${LLAMA_CPP_DIR}/ggml/include"
)
target_link_libraries(abel_llm_core PUBLIC llama)
target_compile_options(abel_llm_core PRIVATE -fvisibility=hidden)

option(ABEL_BUILD_JNI "Build JNI shared library libabel_llm_jni.so" ON)
if(ABEL_BUILD_JNI)
    add_library(abel_llm_jni SHARED
        src/abel_llm_jni.cpp
    )
    target_link_libraries(abel_llm_jni PRIVATE abel_llm_core)
    target_compile_options(abel_llm_jni PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
    if(ANDROID)
        find_library(ANDROID_LOG_LIB log)
        target_link_libraries(abel_llm_jni PRIVATE ${ANDROID_LOG_LIB})
        target_link_options(abel_llm_jni PRIVATE
            "-Wl,--exclude-libs,ALL"
            "-static-libstdc++"
            "-Wl,-z,max-page-size=16384"
            "-Wl,-z,common-page-size=16384"
        )
    else()
        if(DEFINED JAVA_HOME AND EXISTS "${JAVA_HOME}/include/jni.h")
            target_include_directories(abel_llm_jni PRIVATE
                "${JAVA_HOME}/include"
                "${JAVA_HOME}/include/linux"
            )
        else()
            find_package(JNI REQUIRED)
            target_include_directories(abel_llm_jni PRIVATE ${JNI_INCLUDE_DIRS})
        endif()
    endif()
endif()

option(ABEL_BUILD_HOST_TESTS "Build host C++ unit tests" OFF)
if(ABEL_BUILD_HOST_TESTS)
    add_executable(abel_llm_core_test
        tests/test_abel_llm_core.cpp
    )
    target_link_libraries(abel_llm_core_test PRIVATE abel_llm_core)
endif()
