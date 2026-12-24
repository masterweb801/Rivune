cmake_minimum_required(VERSION 3.22.1)
project(rivunemp3 C)

set(LAME_DIR ${CMAKE_CURRENT_SOURCE_DIR}/lame)

add_library(rivunemp3 SHARED
        rivune_mp3.c
        ${LAME_DIR}/VbrTag.c
        ${LAME_DIR}/bitstream.c
        ${LAME_DIR}/encoder.c
        ${LAME_DIR}/fft.c
        ${LAME_DIR}/gain_analysis.c
        ${LAME_DIR}/id3tag.c
        ${LAME_DIR}/lame.c
        ${LAME_DIR}/newmdct.c
        ${LAME_DIR}/presets.c
        ${LAME_DIR}/psymodel.c
        ${LAME_DIR}/quantize.c
        ${LAME_DIR}/quantize_pvt.c
        ${LAME_DIR}/reservoir.c
        ${LAME_DIR}/set_get.c
        ${LAME_DIR}/takehiro.c
        ${LAME_DIR}/tables.c
        ${LAME_DIR}/util.c
        ${LAME_DIR}/vbrquantize.c
        ${LAME_DIR}/version.c)

target_include_directories(rivunemp3 PRIVATE ${LAME_DIR})
target_compile_definitions(rivunemp3 PRIVATE HAVE_CONFIG_H)
target_compile_options(rivunemp3 PRIVATE -O2)
target_link_libraries(rivunemp3 m)
