#!/usr/bin/env bash
#
# pack.sh - 一次性打包所有源码（含 .git）并生成清单
# 用法：./pack.sh
# 说明：把本脚本放在项目根目录；dist 会生成在项目同级目录（<name>-dist/）
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NAME="$(basename "$SCRIPT_DIR")"
PARENT_DIR="$(dirname "$SCRIPT_DIR")"
STAMP="$(date +%Y%m%d-%H%M%S)"

DIST_DIR="${PARENT_DIR}/${NAME}-dist"
STAGING="${DIST_DIR}/.staging-${STAMP}"
PROJECT_COPY="${STAGING}/${NAME}"
ARCHIVE="${DIST_DIR}/${NAME}-${STAMP}.tar.gz"
MANIFEST_NAME="MANIFEST.txt"

# 不进入包的内容（构建产物 / IDE 文件）
EXCLUDE_DIRS=(build out .gradle .idea)
EXCLUDE_FILES=(.DS_Store)
EXCLUDE_GLOBS=('*.iml')

mkdir -p "$DIST_DIR" "$PROJECT_COPY"

# ---- 1. 复制源码到 staging（-a 会带上 .git） ----
echo "[1/3] copying source -> $PROJECT_COPY"
cp -a "$SCRIPT_DIR/." "$PROJECT_COPY/"

for d in "${EXCLUDE_DIRS[@]}"; do
    rm -rf "${PROJECT_COPY:?}/$d"
done
for f in "${EXCLUDE_FILES[@]}"; do
    find "$PROJECT_COPY" -name "$f" -delete
done
for g in "${EXCLUDE_GLOBS[@]}"; do
    find "$PROJECT_COPY" -name "$g" -delete
done

# ---- 2. 生成清单 ----
echo "[2/3] generating manifest"
MANIFEST_PATH="${PROJECT_COPY}/${MANIFEST_NAME}"
{
    echo "# Project  : ${NAME}"
    echo "# Generated: ${STAMP}"
    echo "# Format   : SIZE_BYTES | MTIME | PATH (relative to project root)"
    echo "# NOTE     : .git is included on purpose."
    echo "--------------------------------------------------------------"
    (
        cd "$PROJECT_COPY"
        # 注意 ! -name "$MANIFEST_NAME"：排除清单自身，避免自引用
        find . -type f ! -name "$MANIFEST_NAME" -print \
            | LC_ALL=C sort \
            | while IFS= read -r p; do
                size=$(stat -c '%s' "$p")
                mtime=$(date -r "$p" '+%Y-%m-%d %H:%M:%S')
                printf '%12d | %s | %s\n' "$size" "$mtime" "$p"
            done
    )
} > "$MANIFEST_PATH"

# ---- 3. 打包 ----
echo "[3/3] packing -> $ARCHIVE"
(
    cd "$STAGING"
    tar -czf "$ARCHIVE" "$NAME"
)

# 在 dist 里留一份清单副本，方便直接查看
cp "$MANIFEST_PATH" "${DIST_DIR}/${NAME}-${STAMP}-${MANIFEST_NAME}"

rm -rf "$STAGING"

echo
echo "OK"
echo "  archive : $ARCHIVE"
echo "  manifest: ${NAME}/${MANIFEST_NAME}  (inside archive)"
echo "  copy    : ${DIST_DIR}/${NAME}-${STAMP}-${MANIFEST_NAME}"