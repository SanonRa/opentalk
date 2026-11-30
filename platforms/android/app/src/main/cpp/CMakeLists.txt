cmake_minimum_required(VERSION 3.22.1)
project(opentalk_whisper_jni VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_compile_definitions(
    GGML_USE_CPU
    GGML_VERSION="0.9.4"
    GGML_COMMIT="233fe1fc9b48a09e361d3594520838ca266537fe"
    WHISPER_VERSION="1.7.4"
    NDEBUG
)

if(CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
    set(ARCH_SOURCES
        ggml/src/ggml-cpu/arch/arm/cpu-feats.cpp
        ggml/src/ggml-cpu/arch/arm/quants.c
        ggml/src/ggml-cpu/arch/arm/repack.cpp
    )
    add_compile_options(-O3 -ffast-math -fno-finite-math-only -D_GNU_SOURCE -funroll-loops)
elseif(CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64")
    set(ARCH_SOURCES
        ggml/src/ggml-cpu/arch/x86/cpu-feats.cpp
        ggml/src/ggml-cpu/arch/x86/quants.c
        ggml/src/ggml-cpu/arch/x86/repack.cpp
        ggml/src/ggml-cpu/amx/amx.cpp
        ggml/src/ggml-cpu/amx/mmq.cpp
    )
    add_compile_options(-O3 -ffast-math -fno-finite-math-only -D_GNU_SOURCE -funroll-loops -msse4.2 -mavx -mavx2 -mfma -mf16c)
else()
    set(ARCH_SOURCES "")
    add_compile_options(-O3)
endif()

set(GGML_SOURCES
    ggml/src/ggml.c
    ggml/src/ggml.cpp
    ggml/src/ggml-alloc.c
    ggml/src/ggml-backend.cpp
    ggml/src/ggml-backend-reg.cpp
    ggml/src/ggml-backend-meta.cpp
    ggml/src/ggml-backend-dl.cpp
    ggml/src/ggml-opt.cpp
    ggml/src/ggml-quants.c
    ggml/src/ggml-threading.cpp
    ggml/src/gguf.cpp
    ggml/src/ggml-cpu/ggml-cpu.c
    ggml/src/ggml-cpu/ggml-cpu.cpp
    ggml/src/ggml-cpu/quants.c
    ggml/src/ggml-cpu/repack.cpp
    ggml/src/ggml-cpu/ops.cpp
    ggml/src/ggml-cpu/vec.cpp
    ggml/src/ggml-cpu/unary-ops.cpp
    ggml/src/ggml-cpu/binary-ops.cpp
    ggml/src/ggml-cpu/traits.cpp
    ggml/src/ggml-cpu/hbm.cpp
    ggml/src/ggml-cpu/llamafile/sgemm.cpp
    ${ARCH_SOURCES}
)

add_library(opentalk_whisper_jni SHARED
    whisper.cpp
    whisper_jni.cpp
    ${GGML_SOURCES}
)

target_include_directories(opentalk_whisper_jni PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/ggml/include
    ${CMAKE_CURRENT_SOURCE_DIR}/ggml/src
    ${CMAKE_CURRENT_SOURCE_DIR}/ggml/src/ggml-cpu
)

if(NOT ANDROID)
    find_package(JNI QUIET)
    if(JNI_FOUND)
        target_include_directories(opentalk_whisper_jni PRIVATE ${JNI_INCLUDE_DIRS})
    elseif(EXISTS "/usr/lib/jvm/default-java/include")
        target_include_directories(opentalk_whisper_jni PRIVATE
            "/usr/lib/jvm/default-java/include"
            "/usr/lib/jvm/default-java/include/linux"
        )
    endif()
endif()

# Enforce 16 KB ELF segment alignment for Android 15+ (API 35+) compliance
target_link_options(opentalk_whisper_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_package(Threads REQUIRED)
target_link_libraries(opentalk_whisper_jni PRIVATE Threads::Threads dl m)

if(ANDROID)
    find_library(log-lib log)
    find_library(android-lib android)
    target_link_libraries(opentalk_whisper_jni PRIVATE ${log-lib} ${android-lib})
endif()
