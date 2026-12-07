cmake_minimum_required(VERSION 3.22)
project(runespeak_mp3 C)
include(FetchContent)

# LAME 3.100 (LGPL-2.0-or-later), fetched at build time and checked against its
# published SHA-256. It is built as its own shared library so it can be replaced.
FetchContent_Declare(lame
    URL https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz
    URL_HASH SHA256=ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e)
FetchContent_GetProperties(lame)
if(NOT lame_POPULATED)
    FetchContent_Populate(lame)
endif()

set(LAME_DIR ${lame_SOURCE_DIR}/libmp3lame)
set(LAME_SOURCES
    bitstream.c encoder.c fft.c gain_analysis.c id3tag.c lame.c mpglib_interface.c
    newmdct.c presets.c psymodel.c quantize.c quantize_pvt.c reservoir.c set_get.c
    tables.c takehiro.c util.c vbrquantize.c VbrTag.c version.c)
list(TRANSFORM LAME_SOURCES PREPEND ${LAME_DIR}/)
add_library(mp3lame SHARED ${LAME_SOURCES})
target_include_directories(mp3lame PUBLIC ${lame_SOURCE_DIR}/include PRIVATE ${LAME_DIR})
target_compile_definitions(mp3lame PRIVATE STDC_HEADERS HAVE_STDINT_H HAVE_LIMITS_H HAVE_ERRNO_H
    ieee754_float32_t=float "TAKEHIRO_IEEE754_HACK=1")
target_compile_options(mp3lame PRIVATE -O2 -w)
target_link_libraries(mp3lame m)

add_library(runespeak_mp3 SHARED mp3encoder.c)
target_link_libraries(runespeak_mp3 mp3lame log)
