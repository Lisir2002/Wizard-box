#!/usr/bin/env bash
# 交叉编译 Android ARM64 QEMU 11.1.2（TCG + slirp + virtfs，Phase 0 最小集）。
# 方案参考 Podroid 的 Android 适配（PAC-free 协程、Bionic shim、16KB 页对齐），不复制其 APK。
# 依赖：Android NDK 27（API 26）、curl、tar、git、meson、ninja、patchelf、python3。
set -euo pipefail

WORK="${WORK:-/tmp/wmb-phase0}"
QEMU_VERSION="${QEMU_VERSION:-11.1.2}"
JOBS="${JOBS:-4}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.0.12077973}"
SRC="$WORK/android-qemu-build"
PREFIX="$WORK/android-deps"
OUT="$WORK/qemu-android-out"
TOOLS="$WORK/android-tools"

[ -d "$ANDROID_NDK_HOME" ] || { echo "NDK 不存在：$ANDROID_NDK_HOME" >&2; exit 1; }
for t in meson ninja patchelf curl tar git python3; do
  command -v "$t" >/dev/null || { echo "缺少工具：$t" >&2; exit 1; }
done

LLVM="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
CC="$LLVM/bin/aarch64-linux-android26-clang"
AR="$LLVM/bin/llvm-ar"
export PATH="$LLVM/bin:$PATH"
mkdir -p "$SRC" "$PREFIX/lib/pkgconfig" "$PREFIX/include" "$OUT" "$TOOLS"

# --- pkg-config 包装器（QEMU configure 按 llvm-<cross>-pkg-config 查找）---
cat > "$TOOLS/llvm-pkg-config" <<PC
#!/bin/sh
export PKG_CONFIG_LIBDIR="\${PKG_CONFIG_LIBDIR:-$PREFIX/lib/pkgconfig}"
export PKG_CONFIG_PATH=
exec pkg-config "\$@"
PC
chmod +x "$TOOLS/llvm-pkg-config"
ln -sf "$TOOLS/llvm-pkg-config" "$LLVM/bin/llvm-pkg-config"

# --- meson 交叉文件 ---
cat > "$TOOLS/cross-android-aarch64.ini" <<INI
[binaries]
c = '$CC'
cpp = '$CC'
ar = '$AR'
strip = '$LLVM/bin/llvm-strip'
ranlib = '$LLVM/bin/llvm-ranlib'
nm = '$LLVM/bin/llvm-nm'
pkg-config = '$TOOLS/llvm-pkg-config'

[properties]
sys_root = '$LLVM/sysroot'
pkg_config_libdir = ['$PREFIX/lib/pkgconfig']
c_args = ['--sysroot=$LLVM/sysroot', '-target', 'aarch64-linux-android26', '-I$PREFIX/include', '-fPIC', '-O2', '-march=armv8-a']
cpp_args = ['--sysroot=$LLVM/sysroot', '-target', 'aarch64-linux-android26', '-I$PREFIX/include', '-fPIC', '-O2', '-march=armv8-a']
c_link_args = ['--sysroot=$LLVM/sysroot', '-target', 'aarch64-linux-android26', '-L$PREFIX/lib', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['--sysroot=$LLVM/sysroot', '-target', 'aarch64-linux-android26', '-L$PREFIX/lib', '-Wl,-z,max-page-size=16384']

[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
INI

# --- 交叉依赖（已存在则跳过）---
if [ ! -f "$PREFIX/lib/pkgconfig/glib-2.0.pc" ] || [ ! -f "$PREFIX/lib/pkgconfig/pixman-1.pc" ]; then
  mkdir -p "$SRC/deps" && cd "$SRC/deps"
  [ -f pcre2-10.44.tar.gz ] || curl -fL https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.44/pcre2-10.44.tar.gz -o pcre2-10.44.tar.gz
  tar xzf pcre2-10.44.tar.gz && (cd pcre2-10.44 && ./configure --host=aarch64-linux-android --prefix="$PREFIX" --enable-static --disable-shared CC="$CC" >/dev/null && make -j"$JOBS" install >/dev/null)
  [ -f libffi-3.4.6.tar.gz ] || curl -fL https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz -o libffi-3.4.6.tar.gz
  tar xzf libffi-3.4.6.tar.gz && (cd libffi-3.4.6 && ./configure --host=aarch64-linux-android --prefix="$PREFIX" --enable-static --disable-shared CC="$CC" >/dev/null && make -j"$JOBS" install >/dev/null)
  [ -f attr-2.5.2.tar.gz ] || curl -fL https://download.savannah.gnu.org/releases/attr/attr-2.5.2.tar.gz -o attr-2.5.2.tar.gz
  tar xzf attr-2.5.2.tar.gz && (cd attr-2.5.2 && ./configure --host=aarch64-linux-android --prefix="$PREFIX" --enable-static --disable-shared CC="$CC" >/dev/null && make -j"$JOBS" install >/dev/null)

  # API 26 Bionic 缺 iconv：直通 shim，让 glib 静态链接通过
  cat > "$PREFIX/include/iconv.h" <<'H'
#ifndef WMB_ICONV_H
#define WMB_ICONV_H
#include <stddef.h>
typedef void *iconv_t;
iconv_t iconv_open(const char *tocode, const char *fromcode);
size_t iconv(iconv_t cd, char **inbuf, size_t *inbytesleft, char **outbuf, size_t *outbytesleft);
int iconv_close(iconv_t cd);
#endif
H
  cat > "$SRC/deps/iconv_shim.c" <<'C'
#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <iconv.h>
iconv_t iconv_open(const char *tocode, const char *fromcode) {
    if (!tocode || !fromcode) { errno = EINVAL; return (iconv_t)-1; }
    return (iconv_t)1;
}
size_t iconv(iconv_t cd, char **inbuf, size_t *inbytesleft, char **outbuf, size_t *outbytesleft) {
    (void)cd;
    if (!inbuf || !inbytesleft || !outbuf || !outbytesleft) { errno = EINVAL; return (size_t)-1; }
    if (!*inbuf || *inbytesleft == 0) return 0;
    if (!*outbuf || *outbytesleft == 0) { errno = E2BIG; return (size_t)-1; }
    size_t n = (*inbytesleft < *outbytesleft) ? *inbytesleft : *outbytesleft;
    memcpy(*outbuf, *inbuf, n);
    *inbuf += n; *outbuf += n; *inbytesleft -= n; *outbytesleft -= n;
    return *inbytesleft == 0 ? 0 : (errno = E2BIG, (size_t)-1);
}
int iconv_close(iconv_t cd) { (void)cd; return 0; }
C
  "$CC" --sysroot="$LLVM/sysroot" -target aarch64-linux-android26 -I"$PREFIX/include" -c "$SRC/deps/iconv_shim.c" -o "$SRC/deps/iconv_shim.o"
  "$AR" rcs "$PREFIX/lib/libiconv.a" "$SRC/deps/iconv_shim.o"
  cp "$PREFIX/lib/libiconv.a" "$LLVM/sysroot/usr/lib/aarch64-linux-android/26/libiconv.a"

  [ -f glib-2.82.5.tar.xz ] || curl -fL https://download.gnome.org/sources/glib/2.82/glib-2.82.5.tar.xz -o glib-2.82.5.tar.xz
  tar xf glib-2.82.5.tar.xz && (cd glib-2.82.5 && meson setup _build --cross-file "$TOOLS/cross-android-aarch64.ini" --prefix "$PREFIX" --default-library static -Dselinux=disabled -Dlibmount=disabled >/dev/null && ninja -C _build install >/dev/null)
  [ -f pixman-0.44.2.tar.xz ] || curl -fL https://cairographics.org/releases/pixman-0.44.2.tar.xz -o pixman-0.44.2.tar.xz
  tar xf pixman-0.44.2.tar.xz && (cd pixman-0.44.2 && meson setup _build --cross-file "$TOOLS/cross-android-aarch64.ini" --prefix "$PREFIX" --default-library static -Da64-neon=disabled >/dev/null && ninja -C _build install >/dev/null)

  if [ ! -f "$PREFIX/lib/libucontext.a" ]; then
    [ -d libucontext ] || git clone --depth=1 https://github.com/kaniini/libucontext.git libucontext
    make -C libucontext ARCH=aarch64 CC="$CC" EXPORT_UNPREFIXED=yes >/dev/null
    install -Dm644 libucontext/libucontext.a "$PREFIX/lib/libucontext.a"
    install -Dm644 libucontext/include/libucontext/libucontext.h "$PREFIX/include/libucontext/libucontext.h"
    install -Dm644 libucontext/arch/common/include/libucontext/bits.h "$PREFIX/include/libucontext/bits.h"
  fi
  cat > "$PREFIX/include/ucontext.h" <<'H'
#ifndef WMB_UCONTEXT_H
#define WMB_UCONTEXT_H
#include_next <ucontext.h>
#include <libucontext/libucontext.h>
#define getcontext libucontext_getcontext
#define makecontext libucontext_makecontext
#define setcontext libucontext_setcontext
#define swapcontext libucontext_swapcontext
#endif
H
fi

# --- Bionic 缺 shm_open：memfd_create shim；以及 PAC-free 协程 jmp shim ---
cat > "$PREFIX/include/wmb_shm_shim.h" <<'H'
#ifndef WMB_SHM_SHIM_H
#define WMB_SHM_SHIM_H
extern int shm_open(const char *, int, unsigned);
extern int shm_unlink(const char *);
#endif
H
cat > "$SRC/wmb_shm.c" <<'C'
#include <sys/syscall.h>
#include <unistd.h>
#include <errno.h>
#ifndef SYS_memfd_create
#define SYS_memfd_create 279
#endif
int shm_open(const char *n, int f, unsigned m) {
    (void)f; (void)m;
    while (*n == '/') n++;
    long fd = syscall(SYS_memfd_create, n, 0);
    if (fd < 0) { errno = (int)(-fd); return -1; }
    return (int)fd;
}
int shm_unlink(const char *n) { (void)n; return 0; }
C
"$CC" --sysroot="$LLVM/sysroot" -target aarch64-linux-android26 -c "$SRC/wmb_shm.c" -o "$SRC/wmb_shm.o"
"$AR" rcs "$PREFIX/lib/libwmb_shm.a" "$SRC/wmb_shm.o"

cat > "$PREFIX/include/qemu_jmp.h" <<'H'
#ifndef WMB_QEMU_JMP_H
#define WMB_QEMU_JMP_H
#include <setjmp.h>
extern int _qemu_setjmp(sigjmp_buf);
__attribute__((noreturn)) extern void _qemu_longjmp(sigjmp_buf, int);
#endif
H
cat > "$SRC/wmb_qemujmp.S" <<'S'
.text
.global _qemu_setjmp
.type _qemu_setjmp,%function
_qemu_setjmp:
stp x19,x20,[x0,#0]
stp x21,x22,[x0,#16]
stp x23,x24,[x0,#32]
stp x25,x26,[x0,#48]
stp x27,x28,[x0,#64]
stp x29,x30,[x0,#80]
mov x9,sp
str x9,[x0,#96]
stp d8,d9,[x0,#104]
stp d10,d11,[x0,#120]
stp d12,d13,[x0,#136]
stp d14,d15,[x0,#152]
mov w0,#0
ret
.size _qemu_setjmp,.-_qemu_setjmp
.global _qemu_longjmp
.type _qemu_longjmp,%function
_qemu_longjmp:
ldp x19,x20,[x0,#0]
ldp x21,x22,[x0,#16]
ldp x23,x24,[x0,#32]
ldp x25,x26,[x0,#48]
ldp x27,x28,[x0,#64]
ldp x29,x30,[x0,#80]
ldr x9,[x0,#96]
mov sp,x9
ldp d8,d9,[x0,#104]
ldp d10,d11,[x0,#120]
ldp d12,d13,[x0,#136]
ldp d14,d15,[x0,#152]
cmp w1,#0
csinc w0,w1,wzr,ne
br x30
.size _qemu_longjmp,.-_qemu_longjmp
.section .note.GNU-stack,"",%progbits
S
"$CC" --sysroot="$LLVM/sysroot" -target aarch64-linux-android26 -c "$SRC/wmb_qemujmp.S" -o "$SRC/wmb_qemujmp.o"
"$AR" rcs "$PREFIX/lib/libwmb_qemujmp.a" "$SRC/wmb_qemujmp.o"

# --- QEMU 源码与 Android 补丁 ---
cd "$SRC"
if [ ! -d "qemu-$QEMU_VERSION" ]; then
  [ -f "qemu-$QEMU_VERSION.tar.xz" ] || curl -fL "https://download.qemu.org/qemu-$QEMU_VERSION.tar.xz" -o "qemu-$QEMU_VERSION.tar.xz"
  tar xf "qemu-$QEMU_VERSION.tar.xz"
fi
QEMU_SRC="$SRC/qemu-$QEMU_VERSION"
cd "$QEMU_SRC"
sed -i "s/rt = cc.find_library('rt', required: true)/rt = cc.find_library('rt', required: false)/" meson.build
if ! head -1 fsdev/9p-marshal.h | grep -q WMB_9P_MARSHAL; then
  { printf '#undef st_atime_nsec\n#undef st_mtime_nsec\n#undef st_ctime_nsec\n'; cat fsdev/9p-marshal.h; } > "$SRC/9p-marshal.h"
  mv "$SRC/9p-marshal.h" fsdev/9p-marshal.h
fi
printf '# disabled for Android Bionic\n' > contrib/ivshmem-server/meson.build
printf '# disabled for Android Bionic\n' > contrib/ivshmem-client/meson.build
if ! head -1 util/coroutine-ucontext.c | grep -q qemu_jmp; then
  sed -i '1i#include <qemu_jmp.h>' util/coroutine-ucontext.c
  sed -i -E 's/\bsigsetjmp\(([^,]*), *0\)/_qemu_setjmp(\1)/g; s/\bsiglongjmp\(/_qemu_longjmp(/g' util/coroutine-ucontext.c
fi

if [ ! -f build/build.ninja ]; then
  ./configure --cc="$CC" --cross-prefix="$LLVM/bin/llvm-" \
    --extra-cflags="-fPIC -DANDROID -include $PREFIX/include/wmb_shm_shim.h -I$PREFIX/include -I$PREFIX/include/glib-2.0 -I$PREFIX/lib/glib-2.0/include" \
    --extra-ldflags="-L$PREFIX/lib -Wl,-z,max-page-size=16384 $PREFIX/lib/libucontext.a $PREFIX/lib/libwmb_shm.a $PREFIX/lib/libwmb_qemujmp.a" \
    --prefix="$OUT" --target-list=aarch64-softmmu \
    --enable-tcg --enable-slirp --enable-virtfs --enable-pie \
    --disable-docs --disable-gtk --disable-sdl --disable-vnc --disable-vhost-user --disable-plugins \
    --disable-libusb --disable-usb-redir --disable-opengl --disable-werror --with-coroutine=ucontext
fi
make -j"$JOBS"

# --- 打包为 Android jniLibs 名称：PIE 可执行改名 .so；slirp 改 soname ---
cp build/qemu-system-aarch64 "$OUT/libqemu-system-aarch64.so"
cp build/subprojects/slirp/libslirp.so.0.4.0 "$OUT/libslirp.so"
"$LLVM/bin/llvm-strip" --strip-unneeded "$OUT/libqemu-system-aarch64.so" "$OUT/libslirp.so"
patchelf --set-soname libslirp.so "$OUT/libslirp.so"
patchelf --replace-needed libslirp.so.0 libslirp.so "$OUT/libqemu-system-aarch64.so"
ls -lh "$OUT/libqemu-system-aarch64.so" "$OUT/libslirp.so"
echo "Android QEMU 产物：$OUT"
