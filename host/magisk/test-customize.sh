#!/bin/sh
# HermesSIM host. GPL-3.0-or-later.
# Tests the metamodule check of template/customize.sh: which module.prop files count as an installed mount metamodule
# on APatch and KernelSU. A metamodule says "metamodule=1" or "metamodule=true", in any case, spaces allowed, the way
# KernelSU's daemon reads it; one switched off ("disable") or marked for removal ("remove") mounts nothing.
# Run: sh host/magisk/test-customize.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
script=$here/template/customize.sh
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
fails=0
n=0

# One install with the installer's helpers stubbed: prints what customize.sh stopped with. A set-up that passes the
# metamodule check stops at the Android version check (API 29), the script's next stop.
run() {
  (
    set +u   # the installers source the script without it: KSU, BOOTMODE and the like are often unset
    ui_print() { echo "$1"; }
    abort() { echo "$1"; exit 1; }
    getprop() { echo 10; }
    APATCH=true; API=29; MODPATH=$work/mod; HERMESSIM_ADB=$work/adb
    # shellcheck source=template/customize.sh
    . "$script"
  ) 2>&1
}

# A module.prop in [dir] (modules/<name> or modules_update/<name>) with [text] (printf %b escapes).
prop() { mkdir -p "$work/adb/$1"; printf '%b\n' "$2" > "$work/adb/$1/module.prop"; }

# [name], [expect]: "passes" (a metamodule counts as installed) or "stops"; then the set-up command and its arguments.
check() {
  name=$1; expect=$2; shift 2
  n=$((n + 1))
  work=$root/$n
  mkdir -p "$work/adb/modules" "$work/adb/modules_update" "$work/mod"
  echo "mount metamodule support" > "$work/adb/apd"   # an APatch daemon that knows metamodules
  "$@"
  out=$(run)
  case "$expect:$out" in
    "passes:"*"needs Android 11"*|"stops:"*"none is installed"*) echo "ok   $name" ;;
    *) echo "FAIL $name: expected it $expect, got: $out"; fails=$((fails + 1)) ;;
  esac
}

nothing() { :; }
disabled() { prop modules/meta "metamodule=1"; touch "$work/adb/modules/meta/disable"; }
removed() { prop modules/meta "metamodule=1"; touch "$work/adb/modules/meta/remove"; }
old_daemon() { echo "no such feature" > "$work/adb/apd"; }

check "no module at all" stops nothing
check "metamodule=1" passes prop modules/meta "metamodule=1"
check "metamodule=true" passes prop modules/meta "metamodule=true"
check "spaces and capitals" passes prop modules/meta "  metamodule = TRUE"
check "a Windows line end" passes prop modules/meta "metamodule=1\r"
check "among other lines" passes prop modules/meta "id=meta\nname=Meta\nmetamodule=1\nversion=1"
check "one waiting in modules_update" passes prop modules_update/meta "metamodule=1"
check "metamodule=0" stops prop modules/meta "metamodule=0"
check "metamodule=10" stops prop modules/meta "metamodule=10"
check "metamodule=truex" stops prop modules/meta "metamodule=truex"
check "a commented line" stops prop modules/meta "# metamodule=1"
check "another key ending in metamodule" stops prop modules/meta "nometamodule=1"
check "a switched-off metamodule" stops disabled
check "a metamodule marked for removal" stops removed
check "a daemon that has no metamodules" passes old_daemon

echo "$n checks, $fails failed"
[ "$fails" -eq 0 ]
