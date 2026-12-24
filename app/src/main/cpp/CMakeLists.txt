cmake_minimum_required(VERSION 3.22.1)
project(whisperline_voice LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

# --- Google Oboe (via Gradle Prefab) ---
find_package(oboe REQUIRED CONFIG)

# --- libopus (static) ---
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_ENABLE_FLOAT_API ON CACHE BOOL "" FORCE)
set(OPUS_FIXED_POINT OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/opus EXCLUDE_FROM_ALL)

# --- RNNoise (static, 48 kHz neural noise suppressor) ---
set(RNNOISE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise")
add_library(rnnoise STATIC
    ${RNNOISE_DIR}/src/denoise.c
    ${RNNOISE_DIR}/src/rnn.c
    ${RNNOISE_DIR}/src/rnn_data.c
    ${RNNOISE_DIR}/src/rnn_reader.c
    ${RNNOISE_DIR}/src/pitch.c
    ${RNNOISE_DIR}/src/kiss_fft.c
    ${RNNOISE_DIR}/src/celt_lpc.c
)
target_include_directories(rnnoise PUBLIC
    ${RNNOISE_DIR}/include
    ${RNNOISE_DIR}/src
)
target_compile_definitions(rnnoise PRIVATE
    RNNOISE_BUILD
    COMPILE_OPUS=0
)
target_compile_options(rnnoise PRIVATE
    -O3
    -fvisibility=hidden
    -Wno-unused-variable
    -Wno-unused-function
    -Wno-sign-compare
    -Wno-maybe-uninitialized
)

# --- WhisperLine Native VoIP Engine ---
add_library(whisperline_voice SHARED
    chacha20_poly1305.cpp
    audio_dsp.cpp
    opus_codec.cpp
    jitter_buffer.cpp
    udp_transport.cpp
    oboe_audio_io.cpp
    voice_engine.cpp
    voice_engine_jni.cpp
)

target_include_directories(whisperline_voice PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/opus/include
    ${RNNOISE_DIR}/include
)

target_compile_options(whisperline_voice PRIVATE
    -O3
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fvisibility=hidden
)

# 16 KB page-size alignment for Android 15+ devices
target_link_options(whisperline_voice PRIVATE
    "-Wl,-z,max-page-size=16384"
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(whisperline_voice
    oboe::oboe
    opus
    rnnoise
    ${log-lib}
    ${android-lib}
    m
)
