cmake_minimum_required(VERSION 3.18.1)
project(netra LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELWITHDEBINFO "-O3 -DNDEBUG")

add_library(netra SHARED engine.cpp native-lib.cpp)
target_link_libraries(netra log)
