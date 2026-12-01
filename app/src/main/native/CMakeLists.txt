cmake_minimum_required(VERSION 3.22.1)

project("bridge")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(MAA_NATIVE_LTO "Enable link-time optimization" OFF)

add_compile_options(-Os -ffunction-sections -fdata-sections -fvisibility=hidden -fvisibility-inlines-hidden)
add_link_options(-Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,--strip-all -Wl,-z,max-page-size=16384)
if (MAA_NATIVE_LTO)
    add_compile_options(-flto)
    add_link_options(-flto)
endif ()

find_package(bytehook REQUIRED CONFIG)

# ── libmaavfs.so：.pak 读引擎 + Overlay VFS ──
add_library(maavfs SHARED
        vfs/pack_format.h
        vfs/pack_reader.h
        vfs/pack_reader.cpp
        vfs/vfs_mount.h
        vfs/vfs_mount.cpp
        vfs/vfs_hooks.h
        vfs/vfs_hooks.cpp
        vfs/vfs_jni.cpp)
target_include_directories(maavfs PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/vfs)
target_compile_options(maavfs PRIVATE -O2)
target_link_libraries(maavfs
        bytehook::bytehook
        z
        android
        log)

# ── libbridge.so：特权进程侧（AImageReader + 预览 + 3 槽只读 ASharedMemory 写端）──
add_library(bridge SHARED
        bridge.cpp
        bridge.h
        bridge_internal.h
        bridge_shm.h
        bridge_frame_buffer.h
        bridge_frame_buffer.cpp
        bridge_preview.h
        bridge_preview.cpp
        bridge_capture.h
        bridge_capture.cpp
        misc.cpp)
set_source_files_properties(
        bridge.cpp
        bridge_frame_buffer.cpp
        bridge_preview.cpp
        bridge_capture.cpp
        PROPERTIES COMPILE_OPTIONS "-O2")
option(ENABLE_FRAME_TIMING "Enable per-frame timing logs" OFF)
if (ENABLE_FRAME_TIMING)
    target_compile_definitions(bridge PRIVATE ENABLE_FRAME_TIMING)
endif ()

# ── libbridge_client.so：:maacore 进程侧（3 槽零拷贝读端 + Binder 统一控制 upcall）──
add_library(bridge_client SHARED
        bridge.h
        bridge_internal.h
        bridge_shm.h
        bridge_input.h
        bridge_input.cpp
        bridge_client.cpp
        misc.cpp)
target_compile_options(bridge_client PRIVATE -O2)
target_link_libraries(bridge_client log android)

# ── liblauncher.so：提权进程守护与崩溃恢复拉起器 ──
add_executable(launcher launcher.c)
set_target_properties(launcher PROPERTIES
        OUTPUT_NAME "liblauncher"
        SUFFIX ".so"
        LINKER_LANGUAGE C)

target_link_libraries(bridge log android jnigraphics mediandk EGL GLESv2)
target_link_libraries(launcher log)

# ── libmeowlog.so：三进程共用原生日志写入器 ──
add_library(meowlog SHARED
        meowlog/meowlog.h
        meowlog/meowlog.cpp)
target_compile_options(meowlog PRIVATE -O2 -fno-exceptions -fno-rtti)
target_link_options(meowlog PRIVATE -nostdlib++)
target_link_libraries(meowlog log)
