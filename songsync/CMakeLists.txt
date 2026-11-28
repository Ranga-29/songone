cmake_minimum_required(VERSION 3.20)
project(song-sync VERSION 0.26.0 LANGUAGES CXX)
if (WIN32)
    enable_language(RC)
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(GENERATED_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated")
file(MAKE_DIRECTORY "${GENERATED_DIR}")

set(UI_HTML "${CMAKE_CURRENT_SOURCE_DIR}/ui/index.html")
set(UI_CSS  "${CMAKE_CURRENT_SOURCE_DIR}/ui/styles.css")
set(UI_JS   "${CMAKE_CURRENT_SOURCE_DIR}/ui/app.js")
set(UI_ICON "${CMAKE_CURRENT_SOURCE_DIR}/ui/song-sync.ico")
set(UI_BUNDLE_HPP "${GENERATED_DIR}/ui_bundle.hpp")

add_custom_command(
    OUTPUT "${UI_BUNDLE_HPP}"
    COMMAND ${CMAKE_COMMAND}
        -DHTML_FILE=${UI_HTML}
        -DCSS_FILE=${UI_CSS}
        -DJS_FILE=${UI_JS}
        -DICON_FILE=${UI_ICON}
        -DOUT_FILE=${UI_BUNDLE_HPP}
        -P "${CMAKE_CURRENT_SOURCE_DIR}/cmake/embed_ui.cmake"
    DEPENDS "${UI_HTML}" "${UI_CSS}" "${UI_JS}" "${UI_ICON}" "${CMAKE_CURRENT_SOURCE_DIR}/cmake/embed_ui.cmake"
    COMMENT "Embedding desktop UI into ui_bundle.hpp"
)

add_library(song_sync_core STATIC
    src/matcher.cpp
    src/fingerprint.cpp
    src/recognition.cpp
    src/playback_timing.cpp
    src/effects.cpp
    src/echo_cancel.cpp
    src/tracker.cpp
    src/http_client.cpp
    src/online.cpp
    src/downloader.cpp
    src/lyrics.cpp
    src/storage.cpp
    src/audio_io.cpp
    src/engine.cpp
)

target_include_directories(song_sync_core PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party"
    "${GENERATED_DIR}"
)

target_compile_definitions(song_sync_core PUBLIC
    UNICODE
    _UNICODE
    NOMINMAX
    WIN32_LEAN_AND_MEAN
    _WIN32_WINNT=0x0A00
)

if (MINGW)
    target_compile_options(song_sync_core PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
endif()

if (WIN32)
    target_link_libraries(song_sync_core PUBLIC
        winhttp
        ws2_32
        ole32
        comdlg32
        mfplat
        mfreadwrite
        mfuuid
        uuid
        ksuser
        shlwapi
        shell32
        user32
        gdi32
        advapi32
    )
endif()

add_executable(song-sync WIN32
    src/main.cpp
    src/server.cpp
    src/window_icon.cpp
    "${UI_BUNDLE_HPP}"
)
if (WIN32)
    target_sources(song-sync PRIVATE src/song-sync.rc)
    set_source_files_properties(src/song-sync.rc PROPERTIES OBJECT_DEPENDS "${UI_ICON}")
endif()

target_link_libraries(song-sync PRIVATE song_sync_core)
if (MINGW)
    target_link_options(song-sync PRIVATE -static -static-libgcc -static-libstdc++ -mwindows)
endif()

add_executable(song_sync_tests
    tests/test_core.cpp
)
target_link_libraries(song_sync_tests PRIVATE song_sync_core)
if (MINGW)
    target_link_options(song_sync_tests PRIVATE -static -static-libgcc -static-libstdc++)
endif()
