cmake_minimum_required(VERSION 3.22.1)
project(riolu_workdir C)

add_library(riolu_workdir SHARED workdir.c)

# 仅保留 VPN 内核文件描述符探测使用的 workdir 库；proot 子进程原生层已随极速模式移除

# Android 7 兼容层：为 API 26 工具链构建的 QEMU/slirp 补齐缺失的 libc 符号
add_library(wmb_android7shim SHARED android7shim.c)
target_compile_options(wmb_android7shim PRIVATE -fvisibility=default -Wall -Wextra)
