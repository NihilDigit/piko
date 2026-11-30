cmake_minimum_required(VERSION 3.22.1)
unset(ENV{CMAKE_C_COMPILER_LAUNCHER})
set(CMAKE_C_COMPILER_LAUNCHER "" CACHE STRING "" FORCE)
project(piko_ffmpeg_audio C)

add_library(piko_ffmpeg_audio SHARED piko_ffmpeg_audio.c)
target_compile_options(piko_ffmpeg_audio PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(piko_ffmpeg_audio log dl)
