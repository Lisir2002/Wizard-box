cmake_minimum_required(VERSION 3.22.1)
project(riolu_workdir C)

add_library(riolu_workdir SHARED workdir.c)

# 仅保留 VPN 内核文件描述符探测使用的 workdir 库；proot 子进程原生层已随极速模式移除
