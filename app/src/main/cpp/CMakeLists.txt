cmake_minimum_required(VERSION 3.22.1)
project(zerovoice_needle LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(NEEDLE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/needle")
set(NEEDLE_SOURCES "")
set(NEEDLE_INCLUDE_DIRS "")
set(NEEDLE_PREBUILT_LIB "")
set(HAS_NEEDLE 0)

# Detect Cactus Needle engine fetched into app/src/main/cpp/needle
if(EXISTS "${NEEDLE_DIR}")
    message(STATUS "[ZeroVoice] Detected Cactus Needle directory at ${NEEDLE_DIR}")

    # 1. Check for prebuilt Android arm64 static library if distributed by the repo
    file(GLOB_RECURSE PREBUILT_CANDIDATES
        "${NEEDLE_DIR}/*android*arm64*/lib*.a"
        "${NEEDLE_DIR}/*arm64-v8a*/lib*.a"
        "${NEEDLE_DIR}/prebuilt/android/arm64-v8a/lib*.a"
    )
    if(PREBUILT_CANDIDATES)
        list(GET PREBUILT_CANDIDATES 0 NEEDLE_PREBUILT_LIB)
        message(STATUS "[ZeroVoice] Using prebuilt Needle static library: ${NEEDLE_PREBUILT_LIB}")
        set(HAS_NEEDLE 1)
    else()
        # 2. Discover native C/C++ sources inside Needle while excluding CLI/tests/non-ARM backends
        file(GLOB_RECURSE ALL_NEEDLE_SRCS
            "${NEEDLE_DIR}/*.c"
            "${NEEDLE_DIR}/*.cc"
            "${NEEDLE_DIR}/*.cpp"
        )
        foreach(SRC_FILE ${ALL_NEEDLE_SRCS})
            string(TOLOWER "${SRC_FILE}" SRC_LOWER)
            if(NOT SRC_LOWER MATCHES "/(test|tests|bench|benchmark|benchmarks|example|examples|cli|cmd|python|pybind|wasm|web|ios|macos|apple|metal|cuda|vulkan|opencl|hip|sycl|tools|scripts|build|cmake-build|third_party/catch|third_party/googletest)/"
               AND NOT SRC_LOWER MATCHES "/main\\.(c|cc|cpp)$"
               AND NOT SRC_LOWER MATCHES "_test\\.(c|cc|cpp)$"
               AND NOT SRC_LOWER MATCHES "_bench\\.(c|cc|cpp)$")
                list(APPEND NEEDLE_SOURCES "${SRC_FILE}")
            endif()
        endforeach()

        if(NEEDLE_SOURCES)
            list(LENGTH NEEDLE_SOURCES NEEDLE_SRC_COUNT)
            message(STATUS "[ZeroVoice] Compiling ${NEEDLE_SRC_COUNT} Cactus Needle C/C++ source files")
            set(HAS_NEEDLE 1)
        endif()
    endif()

    # Collect header search paths inside Needle
    list(APPEND NEEDLE_INCLUDE_DIRS "${NEEDLE_DIR}")
    foreach(SUBDIR
        "include"
        "src"
        "cactus"
        "engine"
        "engine/include"
        "engine/src"
        "needle"
        "needle/include"
        "core"
        "csrc"
        "ffi"
    )
        if(EXISTS "${NEEDLE_DIR}/${SUBDIR}")
            list(APPEND NEEDLE_INCLUDE_DIRS "${NEEDLE_DIR}/${SUBDIR}")
        endif()
    endforeach()
else()
    message(STATUS "[ZeroVoice] app/src/main/cpp/needle not found yet; compiling JNI bridge with mmap loader and dynamic symbol hook.")
endif()

add_library(zerovoice_needle SHARED
    needle_jni.cpp
    ${NEEDLE_SOURCES}
)

target_include_directories(zerovoice_needle PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${NEEDLE_INCLUDE_DIRS}
)

target_compile_definitions(zerovoice_needle PRIVATE
    ZERO_VOICE_HAS_NEEDLE=${HAS_NEEDLE}
    NDEBUG
)

target_compile_options(zerovoice_needle PRIVATE
    -O3
    -ffast-math
    -fno-math-errno
    -fvisibility=default
    -Wall
    -Wextra
    -Wno-unused-parameter
    -Wno-unused-function
    -Wno-sign-compare
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(zerovoice_needle PRIVATE -march=armv8-a+fp+simd)
endif()

find_library(LOG_LIB log)
find_library(ANDROID_LIB android)

target_link_libraries(zerovoice_needle
    ${LOG_LIB}
    ${ANDROID_LIB}
    m
    dl
)

if(NEEDLE_PREBUILT_LIB)
    target_link_libraries(zerovoice_needle "${NEEDLE_PREBUILT_LIB}")
endif()
