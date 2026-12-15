cmake_minimum_required(VERSION 3.22.1)
project(vdroid_io LANGUAGES CXX)

add_library(vdroid_io SHARED vdroid_io.cpp)
target_compile_features(vdroid_io PRIVATE cxx_std_17)
find_library(log-lib log)
target_link_libraries(vdroid_io ${log-lib} dl)
