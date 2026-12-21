cmake_minimum_required(VERSION 3.22.1)

# 原生单测：独立于 App 构建，由 scripts/native_tests.py 用 NDK 工具链编译后推到真机运行
project("maameow_native_tests" C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(NATIVE_SRC ${CMAKE_CURRENT_SOURCE_DIR}/../main/native)

add_executable(bridge_pixels_test
        bridge_pixels_test.cpp
        ${NATIVE_SRC}/bridge_pixels.cpp)
target_include_directories(bridge_pixels_test PRIVATE ${NATIVE_SRC})
target_compile_options(bridge_pixels_test PRIVATE -O2)

add_executable(worker_wire_test
        worker_wire_test.cpp
        ${NATIVE_SRC}/worker/worker_wire.cpp)
target_include_directories(worker_wire_test PRIVATE ${NATIVE_SRC}/worker .)
target_link_libraries(worker_wire_test log)

add_executable(worker_vfs_test
        worker_vfs_test.cpp
        ${NATIVE_SRC}/worker/worker_wire.cpp
        ${NATIVE_SRC}/worker/proxy/vfs_fd.cpp
        ${NATIVE_SRC}/worker/proxy/vfs_fixed.cpp
        ${NATIVE_SRC}/worker/proxy/vfs_ops.cpp
        ${NATIVE_SRC}/worker/proxy/vfs_table.cpp
        ${NATIVE_SRC}/pak/pack_reader.cpp)
target_include_directories(worker_vfs_test PRIVATE
        ${NATIVE_SRC}/worker ${NATIVE_SRC}/worker/proxy ${NATIVE_SRC}/pak .)
target_link_libraries(worker_vfs_test z log)

add_executable(worker_host_test
        worker_host_test.cpp
        ${NATIVE_SRC}/worker/worker_wire.cpp
        ${NATIVE_SRC}/worker/host/worker_spawn.cpp
        ${NATIVE_SRC}/worker/host/worker_host.cpp)
target_include_directories(worker_host_test PRIVATE ${NATIVE_SRC}/worker ${NATIVE_SRC}/worker/host .)
target_link_libraries(worker_host_test android log)

add_executable(meowlog_test
        meowlog_test.cpp
        ${NATIVE_SRC}/meowlog/meowlog.cpp)
target_include_directories(meowlog_test PRIVATE ${NATIVE_SRC}/meowlog .)
target_link_libraries(meowlog_test log dl)

# 冒烟测试：要装好的 App 与参数，只由 native_tests.py --smoke 运行
add_executable(worker_smoke
        worker_smoke.cpp
        ${NATIVE_SRC}/worker/worker_wire.cpp
        ${NATIVE_SRC}/worker/host/worker_spawn.cpp
        ${NATIVE_SRC}/worker/host/worker_host.cpp
        ${NATIVE_SRC}/worker/asset_stubs.c)
target_include_directories(worker_smoke PRIVATE ${NATIVE_SRC}/worker ${NATIVE_SRC}/worker/host)
target_link_libraries(worker_smoke android dl log)
# binding 模式自己 dlopen MaaCore，同 worker 一样导出空实现
target_link_options(worker_smoke PRIVATE "-Wl,--export-dynamic-symbol=AAsset*")
