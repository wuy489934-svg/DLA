#!/usr/bin/env bash
# 交叉编译内置 busybox（arm64-v8a、静态、16KB 页对齐），产物写进 jniLibs。
#
# 为什么要自己编：Android 10+ 只允许执行 nativeLibraryDir 里的文件，busybox 必须
# 随 APK 安装；而 bionic 与 glibc 不兼容，Termux/Debian 的现成包不能直接用。
#
# 依赖：curl、tar、make、宿主 gcc；解压用 unzip（没有就用 python3）。
# 首次运行会下载约 640 MB 的 NDK（缓存在 $DLA_BUSYBOX_WORK，默认 ~/.dla-busybox）。
#
# 产物：android/app/src/main/jniLibs/arm64-v8a/libbusybox.so
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${DLA_BUSYBOX_WORK:-$HOME/.dla-busybox}"
NDK_VERSION="${DLA_NDK_VERSION:-r27c}"
BB_VERSION="${DLA_BUSYBOX_VERSION:-1_36_1}"
OUT="$ROOT/android/app/src/main/jniLibs/arm64-v8a"

mkdir -p "$WORK"
cd "$WORK"

NDK_ZIP="android-ndk-$NDK_VERSION-linux.zip"
NDK_DIR="android-ndk-$NDK_VERSION"
NDK="$WORK/$NDK_DIR"
if [ ! -d "$NDK" ]; then
  if [ ! -f "$NDK_ZIP" ]; then
    echo "== downloading NDK $NDK_VERSION =="
    curl -fL --retry 3 -o "$NDK_ZIP" \
      "https://dl.google.com/android/repository/android-ndk-$NDK_VERSION-linux.zip"
  fi
  echo "== unzipping NDK =="
  rm -rf "$NDK"
  if command -v unzip >/dev/null 2>&1; then
    unzip -q "$NDK_ZIP"
  else
    python3 -m zipfile -e "$NDK_ZIP" "$WORK"
    # python 解压不保留可执行位
    chmod -R u+x "$NDK/toolchains/llvm/prebuilt/linux-x86_64"
  fi
fi

TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
echo "== compiler =="
"$TC/aarch64-linux-android21-clang" --version | head -n 1

if [ ! -f "busybox-$BB_VERSION.tar.gz" ]; then
  echo "== downloading busybox $BB_VERSION =="
  curl -fL --retry 3 -o "busybox-$BB_VERSION.tar.gz" \
    "https://codeload.github.com/mirror/busybox/tar.gz/refs/tags/$BB_VERSION"
fi
rm -rf "busybox-$BB_VERSION"
tar xzf "busybox-$BB_VERSION.tar.gz"
cd "busybox-$BB_VERSION"

# bionic（API 21+）自带这些符号，busybox 的兜底实现会与 libc 重复 -> duplicate symbol
sed -i 's|^//kbuild:lib-y += missing_syscalls.o$|//kbuild: (disabled on Android: bionic provides these)|' \
  libbb/missing_syscalls.c
sed -i 's/^#ifndef HAVE_STRCHRNUL$/#if 0 \/* bionic provides strchrnul *\//' libbb/platform.c

make defconfig >/dev/null
sed -i 's/^# CONFIG_STATIC is not set/CONFIG_STATIC=y/' .config

# bionic 缺的接口 / 与 Android 冲突的 applet：直接关掉。
# 保留的 applet 覆盖 wget/unzip/bzip2/xz/less/telnet/ftpget/httpd/ash 等常用命令。
DISABLE="CONFIG_HOSTID CONFIG_LOGNAME CONFIG_WHO CONFIG_USERS CONFIG_LAST CONFIG_WHOAMI
CONFIG_CROND CONFIG_CRONTAB CONFIG_SU CONFIG_LOGIN CONFIG_PASSWD CONFIG_ADDUSER
CONFIG_DELUSER CONFIG_CHPASSWD CONFIG_VLOCK CONFIG_FEATURE_UTMP CONFIG_FEATURE_WTMP
CONFIG_LOADFONT CONFIG_SETFONT CONFIG_SYNC CONFIG_TC CONFIG_INIT CONFIG_LINUXRC CONFIG_ADJTIMEX
CONFIG_IPCS CONFIG_IPCRM CONFIG_SWAPON CONFIG_SWAPOFF CONFIG_CONSPY CONFIG_SEEDRNG CONFIG_ETHER_WAKE
CONFIG_HOSTNAME CONFIG_IFCONFIG CONFIG_NSLOOKUP CONFIG_NTPD CONFIG_UDHCPC6 CONFIG_SYSLOGD CONFIG_LOGREAD
CONFIG_FSCK_MINIX CONFIG_MKFS_MINIX CONFIG_MDEV CONFIG_MOUNT CONFIG_HUSH CONFIG_HEXEDIT
CONFIG_SHELL_HUSH CONFIG_DNSDOMAINNAME CONFIG_ARP CONFIG_IFENSLAVE CONFIG_PIVOT_ROOT
CONFIG_FEATURE_SUID CONFIG_FEATURE_SUID_CONFIG CONFIG_FEATURE_SUID_CONFIG_QUIET"
for sym in $DISABLE; do
  sed -i "s/^${sym}=y/# ${sym} is not set/" .config
done
yes "" | make oldconfig >/dev/null 2>&1 || true

echo "== build =="
make -j"$(nproc 2>/dev/null || echo 4)" \
  ARCH=arm64 \
  CROSS_COMPILE=aarch64-linux-android21- \
  CC="$TC/aarch64-linux-android21-clang" \
  AR="$TC/llvm-ar" \
  NM="$TC/llvm-nm" \
  RANLIB="$TC/llvm-ranlib" \
  STRIP="$TC/llvm-strip" \
  EXTRA_CFLAGS="-O2 -fPIE -D_GNU_SOURCE" \
  EXTRA_LDFLAGS="-Wl,-z,max-page-size=16384" \
  busybox

echo "== verify =="
"$TC/llvm-readelf" -h busybox | grep -E 'Class|Machine|Type'
if "$TC/llvm-readelf" -l busybox | grep -q INTERP; then
  echo "ERROR: busybox 不是静态链接（存在 PT_INTERP）" >&2
  exit 1
fi

mkdir -p "$OUT"
cp busybox "$OUT/libbusybox.so"
chmod 644 "$OUT/libbusybox.so"
echo "== installed =="
ls -l "$OUT/libbusybox.so"
sha256sum "$OUT/libbusybox.so" || true
