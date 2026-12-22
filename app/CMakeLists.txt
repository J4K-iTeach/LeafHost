cmake_minimum_required(VERSION 3.22.1)
project(leafhost-node-bridge)

# libnode.so + headers are downloaded in CI (nodejs-mobile v18.20.4,
# SHA-256 verified) into app/libnode/{bin,include}; not committed to git.
# That release ships libnode.so for armeabi-v7a, arm64-v8a and x86_64 only
# - there is no 32-bit x86 build. For x86 we compile a stub bridge that
# reports Node as unavailable instead of failing the whole APK build;
# Python/Java bots still run on x86.
set(LEAFHOST_LIBNODE ${CMAKE_SOURCE_DIR}/libnode/bin/${ANDROID_ABI}/libnode.so)
if(EXISTS ${LEAFHOST_LIBNODE})
    include_directories(${CMAKE_SOURCE_DIR}/libnode/include/node)
    add_library(nodejs-lib SHARED IMPORTED)
    set_target_properties(nodejs-lib PROPERTIES IMPORTED_LOCATION
            ${LEAFHOST_LIBNODE})
    add_library(leafhost-node-bridge SHARED src/main/cpp/native-lib.cpp)
    target_link_libraries(leafhost-node-bridge nodejs-lib log)
else()
    message(WARNING "No libnode.so for ${ANDROID_ABI} (nodejs-mobile has no x86 build); building Node stub bridge")
    add_library(leafhost-node-bridge SHARED src/main/cpp/native-lib-stub.cpp)
    target_link_libraries(leafhost-node-bridge log)
endif()
