cmake_minimum_required(VERSION 3.22.1)
project("codpsp")

add_library(codpsp SHARED
    native-lib.cpp
)

target_compile_options(codpsp PRIVATE -O3 -ffast-math)

find_library(log-lib log)
find_library(android-lib android)
find_library(gles3-lib GLESv3)
find_library(egl-lib EGL)

target_link_libraries(codpsp
    ${log-lib}
    ${android-lib}
    ${gles3-lib}
    ${egl-lib}
    dl
)
