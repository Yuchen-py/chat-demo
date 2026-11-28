#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# DeepSeek 网页版安卓外壳：纯命令行构建脚本（不需要 Gradle，也不需要联网）
#
#   ./build.sh          直接构建并签名，产物在 dist/DeepSeek-<版本>.apk
#   ./build.sh clean    只清理 build/ 与 dist/
#
# 依赖（全部来自本机已装的 Android SDK + JDK）：
#   aapt2 / zipalign / d8.jar / apksigner.jar  —— build-tools
#   android.jar                                —— platforms
#   javac / jar / java / keytool               —— JDK 8+
# ---------------------------------------------------------------------------
set -euo pipefail

cd "$(dirname "$0")"

VERSION_NAME="0.1.0"
VERSION_CODE="1"
MIN_SDK="24"
TARGET_SDK="34"

KS_FILE="keystore/deepseek.keystore"
KS_ALIAS="deepseek"
KS_PASS="deepseek2024"
KS_DNAME="CN=DeepSeek Demo, OU=Mobile, O=Chat Demo, L=Beijing, ST=Beijing, C=CN"

# ---------------------------------------------------------------- 工具链定位
need() { command -v "$1" >/dev/null 2>&1 || { echo "缺少命令：$1" >&2; exit 1; }; }
need python

if command -v cygpath >/dev/null 2>&1; then
  WINPATH="cygpath -w"
else
  WINPATH="echo"
fi
win() { $WINPATH "$1"; }

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ]; then
  if [ -n "${LOCALAPPDATA:-}" ] && command -v cygpath >/dev/null 2>&1; then
    SDK="$(cygpath -u "$LOCALAPPDATA")/Android/Sdk"
  else
    SDK="$HOME/Android/Sdk"
  fi
fi
if [ ! -d "$SDK" ]; then
  echo "找不到 Android SDK，请设置 ANDROID_SDK_ROOT（当前：$SDK）" >&2
  exit 1
fi

BT_DIR="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -n1)"
if [ -z "$BT_DIR" ]; then
  echo "SDK 里没有 build-tools" >&2
  exit 1
fi
BT_DIR="${BT_DIR%/}"

# 优先用稳定版平台（android-36），跳过预览版（android-37.0 这类带小数的目录），
# 没有稳定版时才回退到任意最新平台。
# 注意：本机 MSYS 的 ls 会把输出转成 Windows 反斜杠路径，所以这里直接对
# shell 通配结果做判断（$SDK 来自 cygpath -u，是 MSYS 路径），不解析 ls 输出。
PLATFORM_JAR=""
PLATFORM_FALLBACK=""
for _p in "$SDK"/platforms/android-*/; do
  [ -f "${_p}android.jar" ] || continue
  PLATFORM_FALLBACK="${_p}android.jar"
  if [[ "$(basename "${_p%/}")" =~ ^android-[0-9]+$ ]]; then
    PLATFORM_JAR="${_p}android.jar"
  fi
done
if [ -z "$PLATFORM_JAR" ]; then
  PLATFORM_JAR="$PLATFORM_FALLBACK"
fi
if [ -z "$PLATFORM_JAR" ]; then
  echo "SDK 里没有 platforms/android-*/android.jar" >&2
  exit 1
fi

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JBIN="$JAVA_HOME/bin"
else
  need javac
  JBIN="$(dirname "$(command -v javac)")"
fi
JAVAC="$JBIN/javac"
JAR_TOOL="$JBIN/jar"
JAVABIN="$JBIN/java"
KEYTOOL="$JBIN/keytool"

AAPT2="$BT_DIR/aapt2"
[ -x "$BT_DIR/aapt2.exe" ] && AAPT2="$BT_DIR/aapt2.exe"
ZIPALIGN="$BT_DIR/zipalign"
[ -x "$BT_DIR/zipalign.exe" ] && ZIPALIGN="$BT_DIR/zipalign.exe"
D8_JAR="$BT_DIR/lib/d8.jar"
APKSIGNER_JAR="$BT_DIR/lib/apksigner.jar"

for f in "$AAPT2" "$ZIPALIGN" "$D8_JAR" "$APKSIGNER_JAR"; do
  [ -e "$f" ] || { echo "缺少构建组件：$f" >&2; exit 1; }
done

echo "SDK          : $SDK"
echo "build-tools  : $BT_DIR"
echo "android.jar  : $PLATFORM_JAR"
echo "JDK          : $JBIN"

if [ "${1:-}" = "clean" ]; then
  rm -rf build dist
  echo "已清理 build/ 与 dist/"
  exit 0
fi

# ---------------------------------------------------------------- 0. 准备
rm -rf build
mkdir -p build/res build/gen build/classes build/dex build/apk dist

echo "[0/6] 同步网页产物到 assets/www"
python tools/sync_web.py

echo "[0/6] WebView 83 兼容：降级 ES2021 逻辑赋值运算符（||= &&= ??=）"
python tools/downgrade_js.py --apply | tail -n 3

# 有 node 就顺手做一遍语法自检：assets 里的 JS 若解析不过，宁可构建失败也不要把坏包发出去
if command -v node >/dev/null 2>&1; then
  echo "[0/6] 语法自检（node --check）"
  bad=0
  for js in app/src/main/assets/www/static/js/*.js app/src/main/assets/www/static/js/async/*.js; do
    node --check "$js" >/dev/null 2>&1 || { echo "  语法错误：$js" >&2; bad=1; }
  done
  [ "$bad" -eq 0 ] || { echo "JS 语法自检未通过，已停止构建" >&2; exit 1; }
  echo "  全部通过"
fi

# ---------------------------------------------------------------- 1. 资源
echo "[1/6] aapt2 compile"
"$AAPT2" compile --dir app/src/main/res -o build/res/resources.zip

echo "[2/6] aapt2 link"
"$AAPT2" link \
  -o build/apk/base.apk \
  -I "$(win "$PLATFORM_JAR")" \
  --manifest app/src/main/AndroidManifest.xml \
  -R build/res/resources.zip \
  -A app/src/main/assets \
  --java build/gen \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay

# ---------------------------------------------------------------- 2. 编译
echo "[3/6] javac"
"$JAVAC" --release 8 -encoding UTF-8 \
  -classpath "$(win "$PLATFORM_JAR")" \
  -d build/classes \
  $(find app/src/main/java build/gen -name '*.java' | sort)

echo "[4/6] d8 (dex)"
"$JAR_TOOL" cf build/classes.jar -C build/classes .
"$JAVABIN" -cp "$(win "$D8_JAR")" com.android.tools.r8.D8 \
  --release \
  --min-api "$MIN_SDK" \
  --lib "$(win "$PLATFORM_JAR")" \
  --output build/dex \
  build/classes.jar

# ---------------------------------------------------------------- 3. 打包
echo "[5/6] 打包 + 对齐"
cp build/apk/base.apk build/apk/unaligned.apk
python tools/add_dex.py build/apk/unaligned.apk build/dex/classes.dex
"$ZIPALIGN" -p -f 4 build/apk/unaligned.apk build/apk/aligned.apk

# ---------------------------------------------------------------- 4. 签名
echo "[6/6] 签名"
mkdir -p keystore
if [ ! -f "$KS_FILE" ]; then
  echo "      生成签名证书：$KS_FILE"
  "$KEYTOOL" -genkeypair \
    -keystore "$KS_FILE" \
    -storepass "$KS_PASS" \
    -keypass "$KS_PASS" \
    -alias "$KS_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "$KS_DNAME" >/dev/null 2>&1
fi

OUT_APK="dist/DeepSeek-${VERSION_NAME}.apk"
rm -f "$OUT_APK"
"$JAVABIN" -jar "$(win "$APKSIGNER_JAR")" sign \
  --ks "$KS_FILE" \
  --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --min-sdk-version "$MIN_SDK" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled false \
  --v4-signing-enabled false \
  --out "$OUT_APK" \
  build/apk/aligned.apk

"$JAVABIN" -jar "$(win "$APKSIGNER_JAR")" verify --print-certs "$OUT_APK" | head -n 6

echo
echo "构建完成：$OUT_APK  ($(du -h "$OUT_APK" | cut -f1))"
