cmake_minimum_required(VERSION 3.18)
project(frameinterp LANGUAGES CXX)

add_library(frameinterp SHARED frame_interp.cpp)
target_compile_features(frameinterp PRIVATE cxx_std_17)
target_compile_options(frameinterp PRIVATE -O2 -fvisibility=hidden)
find_library(log-lib log)
target_link_libraries(frameinterp ${log-lib})
