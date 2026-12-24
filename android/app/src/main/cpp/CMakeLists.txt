cmake_minimum_required(VERSION 3.22)
project(upscaler CXX C)
set(CMAKE_CXX_STANDARD 17)
add_link_options(-Wl,-z,max-page-size=16384)
# Keeps this PC's folder names out of the app.
add_link_options(-fno-openmp-implicit-rpath)

file(GLOB NCNN_DIR "${THIRD_PARTY}/ncnn-android/ncnn-*-android-vulkan/${ANDROID_ABI}/lib/cmake/ncnn")
if(NOT NCNN_DIR)
  message(FATAL_ERROR "ncnn was not found under ${THIRD_PARTY}/ncnn-android")
endif()
set(ncnn_DIR ${NCNN_DIR})
find_package(ncnn REQUIRED)

# Handed to ncnn as "the Vulkan driver"; forwards to the driver opened by adrenotools.
add_library(vkshim SHARED vkshim.c)

# Reads compressed games: CHD discs (libchdr) and Azahar's .zcci (the zstd that comes with it).
foreach(o BUILD_SHARED_LIBS CHDR_WANT_TESTS)
  set(${o} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${THIRD_PARTY}/libchdr ${CMAKE_BINARY_DIR}/chdr EXCLUDE_FROM_ALL)

set(EXTRACTOR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../extractor)
add_library(upscaler SHARED jni.cpp extract_jni.cpp chd_jni.cpp engine.cpp image.cpp compat.cpp
  ${EXTRACTOR}/extract.cpp ${EXTRACTOR}/cityhash.cpp)
target_include_directories(upscaler PRIVATE ${EXTRACTOR} ${THIRD_PARTY}/libchdr/deps/zstd-1.6.0
  ${THIRD_PARTY}/libchdr/deps/miniz-3.1.2)
target_compile_options(upscaler PRIVATE -O3 -Wall)
target_link_libraries(upscaler ncnn vkshim chdr-static zstd miniz z android log)

if(ANDROID_ABI STREQUAL "arm64-v8a")
  add_subdirectory(${THIRD_PARTY}/libadrenotools ${CMAKE_BINARY_DIR}/adrenotools)
  target_link_libraries(upscaler adrenotools)
  target_compile_definitions(upscaler PRIVATE HAVE_ADRENOTOOLS)
endif()
