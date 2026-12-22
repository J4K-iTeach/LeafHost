cmake_minimum_required(VERSION 3.22.1)
project(leafhost-node-bridge)

# libnode.so + headers are downloaded in CI (nodejs-mobile v18.20.4,
# SHA-256 verified) into app/libnode/{bin,include}; not committed to git.
include_directories(${CMAKE_SOURCE_DIR}/libnode/include/node)

add_library(nodejs-lib SHARED IMPORTED)
set_target_properties(nodejs-lib PROPERTIES IMPORTED_LOCATION
        ${CMAKE_SOURCE_DIR}/libnode/bin/${ANDROID_ABI}/libnode.so)

add_library(leafhost-node-bridge SHARED src/main/cpp/native-lib.cpp)
target_link_libraries(leafhost-node-bridge nodejs-lib log)
