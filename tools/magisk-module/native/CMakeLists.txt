# MicMask 模块原生部分（arm64-v8a，Android 10+）：Zygisk loader + 后端 + ShadowHook 辅助库。
# 依赖先用 prepare_deps.py 下载到 third_party/（版本与 sha256 固定在 deps.lock.json）。
# 编译：cmake -S . -B build -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29
# 结构参照 GlassMic（lm060719/glassmic-module，GPL-3.0）native/CMakeLists.txt。
cmake_minimum_required(VERSION 3.22)
project(micmask_zygisk C CXX ASM)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_compile_options(-Wall -Wextra -Wno-unused-parameter -ffunction-sections -fdata-sections)
add_link_options(-Wl,--gc-sections -Wl,-z,max-page-size=16384)
set(MM_ZYG_VERSION "1" CACHE STRING "Zygisk 部分版本（App 经 MICMASK_ZYGISK 读到）")
set(THIRD ${CMAKE_CURRENT_SOURCE_DIR}/third_party)
set(SH ${THIRD}/shadowhook-v2.0.1/shadowhook/src/main/cpp)
if(NOT EXISTS ${THIRD}/zygisk.hpp OR NOT EXISTS ${SH}/shadowhook.c)
  message(FATAL_ERROR "缺少依赖：先运行 python3 prepare_deps.py")
endif()

file(GLOB SH_SOURCES ${SH}/*.c ${SH}/arch/arm64/*.c ${SH}/arch/arm64/*.S ${SH}/common/*.c ${SH}/third_party/*/*.c)
list(FILTER SH_SOURCES EXCLUDE REGEX "sh_jni.c$")
add_library(shadowhook_embedded STATIC ${SH_SOURCES})
target_include_directories(shadowhook_embedded PUBLIC ${SH}/include PRIVATE ${SH} ${SH}/arch/arm64 ${SH}/common ${SH}/third_party/xdl ${SH}/third_party/bsd ${SH}/third_party/lss)
target_compile_options(shadowhook_embedded PRIVATE -fvisibility=hidden -w)
target_link_libraries(shadowhook_embedded PUBLIC log dl)

# zygisk/arm64-v8a.so
add_library(micmask_loader SHARED loader.cpp)
target_include_directories(micmask_loader PRIVATE ${THIRD})
target_compile_definitions(micmask_loader PRIVATE MM_ZYG_VERSION="${MM_ZYG_VERSION}")
target_compile_options(micmask_loader PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(micmask_loader PRIVATE -Wl,--exclude-libs,ALL)
target_link_libraries(micmask_loader log dl)

# lib/arm64-v8a/libmicmask_zyg.so
add_library(micmask_zyg SHARED backend.cpp opensl.cpp)
target_include_directories(micmask_zyg PRIVATE ${THIRD})
target_compile_options(micmask_zyg PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
# ShadowHook 挂 linker 时会 dlopen libshadowhook_nothing.so：backend.cpp 的包装按模块里的描述符加载
target_link_options(micmask_zyg PRIVATE -Wl,--exclude-libs,ALL -Wl,--wrap=dlopen)
target_link_libraries(micmask_zyg shadowhook_embedded aaudio OpenSLES log)

# lib/arm64-v8a/libshadowhook_nothing.so
add_library(shadowhook_nothing SHARED ${SH}/nothing/sh_nothing.c)
target_compile_options(shadowhook_nothing PRIVATE -w)
target_link_options(shadowhook_nothing PRIVATE -Wl,--strip-all)
