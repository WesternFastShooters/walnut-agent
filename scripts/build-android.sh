#!/usr/bin/env bash
# 核桃 AI (Walnut Agent) Android APK 一键构建脚本
# 流程: 构建引擎 -> 编译沙箱原生二进制 -> 打包 Android 运行时 -> Gradle 组装 APK
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="$REPO_ROOT/apps/android"
HARNESS_DIR="$REPO_ROOT/deepseek-harness"

BUILD_TYPE="release"
VERSION_NAME=""
VERSION_CODE=""
SKIP_ENGINE=0
SKIP_NATIVE=0
SKIP_BUNDLE=0
ALLOW_DEBUG_SIGN=0

usage() {
  cat <<'EOF'
Usage: scripts/build-android.sh [options]

Options:
  --build-type <release|debug>   Build variant (default: release)
  --version-name <ver>           Override Android versionName (e.g. 0.1.0)
  --version-code <num>           Override Android versionCode (e.g. 1)
  --allow-debug-sign             Sign release APK with debug keystore if walnutRelease* is not configured
  --skip-engine                  Skip pnpm install & deepseek-harness build
  --skip-native                  Skip building libproot/libproot_loader/libmikarun via Android NDK
  --skip-bundle                  Skip bundling Node.js + walnut-runtime.zip
  -h, --help                     Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --build-type)
      BUILD_TYPE="${2:-}"
      shift 2
      ;;
    --version-name)
      VERSION_NAME="${2:-}"
      shift 2
      ;;
    --version-code)
      VERSION_CODE="${2:-}"
      shift 2
      ;;
    --allow-debug-sign)
      ALLOW_DEBUG_SIGN=1
      shift
      ;;
    --skip-engine)
      SKIP_ENGINE=1
      shift
      ;;
    --skip-native)
      SKIP_NATIVE=1
      shift
      ;;
    --skip-bundle)
      SKIP_BUNDLE=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[build-android] Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

case "$BUILD_TYPE" in
  release|debug) ;;
  *)
    echo "[build-android] Invalid --build-type: $BUILD_TYPE (expected release or debug)" >&2
    exit 2
    ;;
esac

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1"
  else
    shasum -a 256 "$1"
  fi
}

echo "[build-android] Repo root : $REPO_ROOT"
echo "[build-android] Build type: $BUILD_TYPE"

# 1. 构建 deepseek-harness / walnut-agent-engine
if [ "$SKIP_ENGINE" -eq 0 ]; then
  echo "[build-android] Step 1/4: Installing dependencies and building engine..."
  if [ ! -d "$HARNESS_DIR/node_modules" ]; then
    pnpm --dir "$HARNESS_DIR" install --frozen-lockfile
  fi
  pnpm --dir "$REPO_ROOT" run build
else
  echo "[build-android] Step 1/4: Skipped engine build (--skip-engine)"
fi

# 2. 编译 Mika 沙箱原生 arm64 二进制 (libproot.so, libproot_loader.so, libmikarun.so)
if [ "$SKIP_NATIVE" -eq 0 ]; then
  echo "[build-android] Step 2/4: Building Android sandbox native binaries..."
  bash "$ANDROID_DIR/sandbox-tools/build-native.sh"
else
  echo "[build-android] Step 2/4: Skipped native sandbox build (--skip-native)"
fi

# 3. 打包 Android arm64 Node.js + walnut-runtime.zip
if [ "$SKIP_BUNDLE" -eq 0 ]; then
  echo "[build-android] Step 3/4: Bundling Android Node.js runtime..."
  pnpm --dir "$REPO_ROOT" run bundle:android
else
  echo "[build-android] Step 3/4: Skipped Android runtime bundle (--skip-bundle)"
fi

# 4. Gradle 构建 APK
echo "[build-android] Step 4/4: Assembling Android APK..."
GRADLE_ARGS=()
if [ -n "$VERSION_NAME" ]; then
  GRADLE_ARGS+=("-PwalnutVersionName=$VERSION_NAME")
fi
if [ -n "$VERSION_CODE" ]; then
  GRADLE_ARGS+=("-PwalnutVersionCode=$VERSION_CODE")
fi
if [ "$ALLOW_DEBUG_SIGN" -eq 1 ]; then
  GRADLE_ARGS+=("-PwalnutAllowDebugSignRelease=true")
fi
if [ -n "${WALNUT_RELEASE_STORE_FILE:-}" ]; then
  GRADLE_ARGS+=("-PwalnutReleaseStoreFile=$WALNUT_RELEASE_STORE_FILE")
fi
if [ -n "${WALNUT_RELEASE_STORE_PASSWORD:-}" ]; then
  GRADLE_ARGS+=("-PwalnutReleaseStorePassword=$WALNUT_RELEASE_STORE_PASSWORD")
fi
if [ -n "${WALNUT_RELEASE_KEY_ALIAS:-}" ]; then
  GRADLE_ARGS+=("-PwalnutReleaseKeyAlias=$WALNUT_RELEASE_KEY_ALIAS")
fi
if [ -n "${WALNUT_RELEASE_KEY_PASSWORD:-}" ]; then
  GRADLE_ARGS+=("-PwalnutReleaseKeyPassword=$WALNUT_RELEASE_KEY_PASSWORD")
fi

if [ "$BUILD_TYPE" = "release" ]; then
  GRADLE_TASK=":app:assembleRelease"
  OUT_DIR="$ANDROID_DIR/app/build/outputs/apk/release"
else
  GRADLE_TASK=":app:assembleDebug"
  OUT_DIR="$ANDROID_DIR/app/build/outputs/apk/debug"
fi

(
  cd "$ANDROID_DIR"
  chmod +x ./gradlew
  ./gradlew "$GRADLE_TASK" --no-daemon --stacktrace "${GRADLE_ARGS[@]}"
)

echo "[build-android] Build finished. Output APKs in $OUT_DIR:"
ls -lh "$OUT_DIR"/*.apk
for apk in "$OUT_DIR"/*.apk; do
  [ -f "$apk" ] || continue
  sha256_file "$apk"
done
