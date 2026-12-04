cmake_minimum_required(VERSION 3.22.1)
project(ardroid_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(ardroid_native SHARED
    ardroid_native.cpp
    ino_preprocessor.cpp
    firmware_tools.cpp
    elf_inspector.cpp
    code_lexer.cpp
    process_runner.cpp
)

target_include_directories(ardroid_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

find_library(log-lib log)
find_library(z-lib z)

target_link_libraries(ardroid_native
    ${log-lib}
    ${z-lib}
)

if(CMAKE_SIZEOF_VOID_P EQUAL 8)
    target_link_options(ardroid_native PRIVATE "-Wl,-z,max-page-size=16384")
endif()
