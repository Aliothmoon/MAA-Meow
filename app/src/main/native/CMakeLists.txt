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

# ── pak 读取：静态库，分别链进 libmaapak / libmaavfs / libmaaworker ──
add_library(pak_core STATIC
        pak/pack_format.h
        pak/pack_reader.h
        pak/pack_reader.cpp)
target_include_directories(pak_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/pak)
target_compile_options(pak_core PRIVATE -O2)
set_target_properties(pak_core PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(pak_core PUBLIC z log)

# ── libmaapak.so：App 进程读 pak，不带 hook 库 ──
add_library(maapak SHARED pak/pak_jni.cpp)
target_compile_options(maapak PRIVATE -O2)
target_link_libraries(maapak pak_core log)

# ── libmaavfs.so：:maacore 的 Overlay VFS（T8 随 :maacore 删除）──
add_library(maavfs SHARED
        vfs/vfs_mount.h
        vfs/vfs_mount.cpp
        vfs/vfs_hooks.h
        vfs/vfs_hooks.cpp
        vfs/vfs_jni.cpp)
target_compile_options(maavfs PRIVATE -O2)
target_link_libraries(maavfs
        pak_core
        bytehook::bytehook
        android
        log)

# ── libmaacore_worker.so：worker 可执行文件，薄 main，纯 C 不依赖 libc++_shared ──
add_executable(maacore_worker worker/main.c)
set_target_properties(maacore_worker PROPERTIES
        OUTPUT_NAME "libmaacore_worker"
        SUFFIX ".so"
        LINKER_LANGUAGE C)
target_link_libraries(maacore_worker log dl)

# ── libmaaworker.so：worker 主体（ctrl 服务、MaaCore API、帧与输入导出、文件 hook、挂载表、崩溃接管）──
# 由 worker main 以 RTLD_LOCAL 加载，ControlUnit 按 library_path 取同一实例
add_library(maaworker SHARED
        worker/maaworker/core_api.h
        worker/maaworker/core_api.cpp
        worker/maaworker/frame_bridge.h
        worker/maaworker/frame_bridge.cpp
        worker/maaworker/wlog.h
        worker/maaworker/worker_entry.cpp
        worker/worker_proto.h
        worker/worker_wire.h
        worker/worker_wire.cpp
        worker/proxy/crash_guard.h
        worker/proxy/crash_guard.cpp
        worker/proxy/vfs_fd.h
        worker/proxy/vfs_fd.cpp
        worker/proxy/vfs_fixed.h
        worker/proxy/vfs_fixed.cpp
        worker/proxy/vfs_hooks.h
        worker/proxy/vfs_hooks.cpp
        worker/proxy/vfs_ops.h
        worker/proxy/vfs_ops.cpp
        worker/proxy/vfs_table.h
        worker/proxy/vfs_table.cpp)
target_include_directories(maaworker PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/meowlog
        ${CMAKE_CURRENT_SOURCE_DIR}/worker
        ${CMAKE_CURRENT_SOURCE_DIR}/worker/proxy)
target_compile_options(maaworker PRIVATE -O2)
target_link_libraries(maaworker
        pak_core
        meowlog
        bytehook::bytehook
        android
        z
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
        misc.cpp
        worker/worker_wire.cpp
        worker/host/worker_spawn.cpp
        worker/host/worker_host.cpp
        worker/host/worker_host_jni.cpp)
target_include_directories(bridge PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/worker
        ${CMAKE_CURRENT_SOURCE_DIR}/worker/host)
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
