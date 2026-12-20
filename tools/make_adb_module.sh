#!/usr/bin/env bash
# 把 android/magisk/adb-tcp 打成可刷入的 Magisk / KernelSU 模块 zip。
#
# 用法：tools/make_adb_module.sh [模块源码目录] [输出目录]
#   默认：tools/make_adb_module.sh android/magisk/adb-tcp bin
#   产物：<输出目录>/frpeasy-adb-tcp-<module.prop 里的 version 去掉 v>.zip
#
# 用 Python 的 zipfile 是为了保留 unix 权限位（update-binary 与 *.sh 需要 0755）
# 并强制 LF 换行 —— 在 Windows 上编辑过的脚本如果带 CRLF，sh 会报
# "bad interpreter" 或语法错。仓库已有 Python 依赖（tools/check_docs_links.py），
# 所以不引入新依赖；没有 python3 时退回 python。
set -eu

SRC=${1:-android/magisk/adb-tcp}
OUT=${2:-bin}

PY=${PYTHON:-python3}
command -v "$PY" >/dev/null 2>&1 || PY=python

[ -f "$SRC/module.prop" ] || {
    echo "找不到 $SRC/module.prop（请在仓库根目录执行）" >&2
    exit 1
}

VER=$(sed -n 's/^version=//p' "$SRC/module.prop" | head -n 1 | tr -d '\r')
VER=${VER#v}
[ -n "$VER" ] || {
    echo "module.prop 里缺 version" >&2
    exit 1
}

NAME="frpeasy-adb-tcp-$VER.zip"
mkdir -p "$OUT"

"$PY" - "$SRC" "$OUT/$NAME" <<'PY'
import os
import sys
import zipfile

src, out = sys.argv[1], sys.argv[2]
if os.path.exists(out):
    os.remove(out)

files = []
for root, dirs, names in os.walk(src):
    dirs.sort()
    for n in sorted(names):
        # 文档与示例配置不进 zip：Magisk 只关心 module.prop / 脚本 / META-INF
        if n.endswith((".md", ".zip")) or n == ".DS_Store" or n.endswith(".example"):
            continue
        files.append(os.path.join(root, n))

with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for path in files:
        rel = os.path.relpath(path, src).replace(os.sep, "/")
        data = open(path, "rb").read()
        if rel.endswith(".sh") or rel == "META-INF/com/google/android/update-binary":
            data = data.replace(b"\r\n", b"\n")
        executable = rel.endswith(".sh") or rel == "META-INF/com/google/android/update-binary"
        mode = 0o100755 if executable else 0o100644
        zi = zipfile.ZipInfo(rel, date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = mode << 16
        z.writestr(zi, data)

print("%s: %d 个文件, %d 字节" % (out, len(files), os.path.getsize(out)))
PY

# 自检：必需文件齐全、zip 完整。
"$PY" - "$OUT/$NAME" <<'PY'
import sys
import zipfile

name = sys.argv[1]
need = {
    "module.prop",
    "post-fs-data.sh",
    "service.sh",
    "action.sh",
    "uninstall.sh",
    "META-INF/com/google/android/update-binary",
    "META-INF/com/google/android/updater-script",
}
with zipfile.ZipFile(name) as z:
    got = set(z.namelist())
    missing = sorted(need - got)
    if missing:
        sys.exit("模块缺文件: " + ", ".join(missing))
    bad = z.testzip()
    if bad:
        sys.exit("zip 损坏: " + bad)
print("自检通过: %s" % name)
PY
