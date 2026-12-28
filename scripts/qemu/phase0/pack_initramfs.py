#!/usr/bin/env python3
"""无 cpio 环境下的 newc initramfs 打包器（与 `find . | cpio -o -H newc | gzip` 等价）。

按路径排序遍历 rootfs，保留符号链接与权限，统一 uid/gid=0（Alpine rootfs 约定）。
"""
import gzip
import os
import stat
import sys


def pad4(n: int) -> bytes:
    return b"\x00" * ((4 - n % 4) % 4)


def collect(root: str):
    entries = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        filenames.sort()
        rel_dir = os.path.relpath(dirpath, root)
        if rel_dir == ".":
            entries.append(".")
        else:
            entries.append(rel_dir)
        for name in dirnames + filenames:
            rel = os.path.join(rel_dir, name) if rel_dir != "." else name
            entries.append(rel)
    entries = sorted(set(entries))
    # "." 放最前，其余按字节序
    entries.sort(key=lambda p: ("" if p == "." else p))
    return entries


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: pack_initramfs.py <rootfs-dir> <output.cpio.gz>", file=sys.stderr)
        return 2
    root, output = sys.argv[1], sys.argv[2]
    entries = collect(root)
    ino = 1
    with gzip.open(output, "wb", compresslevel=9) as gz:
        for rel in entries:
            full = root if rel == "." else os.path.join(root, rel)
            st = os.lstat(full)
            name = (b"." if rel == "." else rel.encode("utf-8", "surrogateescape")) + b"\x00"
            data = b""
            if stat.S_ISLNK(st.st_mode):
                data = os.readlink(full).encode("utf-8", "surrogateescape")
            elif stat.S_ISREG(st.st_mode):
                with open(full, "rb") as f:
                    data = f.read()
            mode = st.st_mode & 0o7777
            if stat.S_ISDIR(st.st_mode):
                mode |= stat.S_IFDIR
                nlink = 2
            elif stat.S_ISLNK(st.st_mode):
                mode |= stat.S_IFLNK
                nlink = 1
            elif stat.S_ISREG(st.st_mode):
                mode |= stat.S_IFREG
                nlink = 1
            else:
                # 跳过设备/管道等特殊节点（devtmpfs 会在 guest 内挂载到 /dev）
                continue
            hdr = (
                "070701"
                f"{ino:08x}{mode:08x}{0:08x}{0:08x}{nlink:08x}{int(st.st_mtime):08x}"
                f"{len(data):08x}{0:08x}{0:08x}{0:08x}{0:08x}{len(name):08x}{0:08x}"
            ).encode("ascii")
            gz.write(hdr)
            gz.write(name)
            gz.write(pad4(110 + len(name)))
            gz.write(data)
            gz.write(pad4(len(data)))
            ino += 1
        trailer = (
            "070701"
            f"{0:08x}{0:08x}{0:08x}{0:08x}{1:08x}{0:08x}"
            f"{0:08x}{0:08x}{0:08x}{0:08x}{0:08x}{11:08x}{0:08x}"
        ).encode("ascii")
        gz.write(trailer)
        gz.write(b"TRAILER!!!\x00")
        gz.write(pad4(110 + 11))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())