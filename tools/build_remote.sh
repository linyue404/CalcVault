#!/bin/bash
# 沙箱里一次性完成：装工具链 + 编译 + 出签名包。
# 环境是临时的，所以必须"装+构建"在同一次运行里做完；每一步都幂等，超时后重跑会跳过已完成部分。
set -u
PROJ="/Coze/Drive/和编程专家的新项目（3）/CalcVault"
OUTDIR="/Coze/Drive/和编程专家的新项目（3）/.runtime/build"
mkdir -p "$OUTDIR"
exec >>"$OUTDIR/build.log" 2>&1
echo "=== RUN $(date -u +%H:%M:%S) ==="

export JAVA_HOME=/opt/jdk17
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT=/opt/android-sdk
export GRADLE_USER_HOME=/opt/gradle-home
mkdir -p /tmp/dl

fetch() {  # url dest
  [ -s "$2" ] && return 0
  echo "  fetch $1"
  curl -L --max-time 900 --retry 5 --retry-delay 2 -C - -o "$2" "$1"
}

# ---- 1) JDK ----------------------------------------------------------------
if [ ! -x /opt/jdk17/bin/javac ]; then
  echo "[1/4] jdk"
  fetch https://cdn.azul.com/zulu/bin/zulu17.46.19-ca-jdk17.0.9-linux_x64.tar.gz /tmp/dl/jdk.tar.gz || exit 11
  rm -rf /opt/jdk17; mkdir -p /opt/jdk17
  tar xzf /tmp/dl/jdk.tar.gz -C /opt/jdk17 --strip-components=1 || exit 12
fi
/opt/jdk17/bin/javac -version || exit 13

# ---- 2) Gradle -------------------------------------------------------------
if [ ! -x /opt/gradle/gradle-8.9/bin/gradle ]; then
  echo "[2/4] gradle"
  fetch https://services.gradle.org/distributions/gradle-8.9-bin.zip /tmp/dl/gradle.zip || exit 21
  rm -rf /opt/gradle; mkdir -p /opt/gradle
  unzip -q -o /tmp/dl/gradle.zip -d /opt/gradle || exit 22
fi

# ---- 3) Android SDK --------------------------------------------------------
if [ ! -d /opt/android-sdk/platforms/android-35 ]; then
  echo "[3/4] platform-35"
  fetch https://dl.google.com/android/repository/platform-35_r02.zip /tmp/dl/platform.zip || exit 31
  rm -rf /tmp/sdkp; mkdir -p /tmp/sdkp
  unzip -q -o /tmp/dl/platform.zip -d /tmp/sdkp || exit 32
  mkdir -p /opt/android-sdk/platforms
  rm -rf /opt/android-sdk/platforms/android-35
  mv /tmp/sdkp/android-35 /opt/android-sdk/platforms/android-35 || exit 33
fi
if [ ! -x /opt/android-sdk/build-tools/35.0.0/aapt2 ]; then
  echo "[3/4] build-tools 35"
  fetch https://dl.google.com/android/repository/build-tools_r35_linux.zip /tmp/dl/bt.zip || exit 34
  rm -rf /tmp/sdkb; mkdir -p /tmp/sdkb
  unzip -q -o /tmp/dl/bt.zip -d /tmp/sdkb || exit 35
  src=$(ls -d /tmp/sdkb/*/ 2>/dev/null | head -1)
  [ -n "$src" ] || exit 36
  mkdir -p /opt/android-sdk/build-tools
  rm -rf /opt/android-sdk/build-tools/35.0.0
  mv "$src" /opt/android-sdk/build-tools/35.0.0 || exit 37
  chmod +x /opt/android-sdk/build-tools/35.0.0/* 2>/dev/null
fi
mkdir -p /opt/android-sdk/licenses
printf '\n24333f8a63b6825ea9c5514f83c2829b004d1fee\nd56f5187479451eabf01fb78af6dfcb131a6481e\n' > /opt/android-sdk/licenses/android-sdk-license

# ---- 4) 构建 ---------------------------------------------------------------
# 两个 flavor 各出一包：
#   offline —— 零网络权限（检查更新 = 打开下载页）
#   online  —— INTERNET + REQUEST_INSTALL_PACKAGES（自动检查/下载/覆盖安装）
echo "[4/4] build $(date -u +%H:%M:%S)"
rm -rf /tmp/bx; mkdir -p /tmp/bx
( cd "$PROJ" && tar cf - --exclude=build --exclude=.gradle --exclude=.git --exclude=.runtime . ) | ( cd /tmp/bx && tar xf - ) || exit 41
cd /tmp/bx
/opt/gradle/gradle-8.9/bin/gradle \
  :app:testOfflineReleaseUnitTest \
  :app:assembleOfflineRelease :app:assembleOnlineRelease \
  --no-daemon --max-workers=1 --console=plain -x lintVitalOfflineRelease -x lintVitalOnlineRelease \
  -Dorg.gradle.jvmargs="-Xmx820m -XX:MaxMetaspaceSize=448m -XX:ReservedCodeCacheSize=80m -XX:+UseSerialGC" \
  -Dkotlin.compiler.execution.strategy=in-process || exit 42

OFF=/tmp/bx/app/build/outputs/apk/offline/release/app-offline-release.apk
ON=/tmp/bx/app/build/outputs/apk/online/release/app-online-release.apk
ls -l "$OFF" "$ON" || exit 43
cp -f "$OFF" "$OUTDIR/CalcVault-1.0.16-offline.apk" || exit 44
cp -f "$ON" "$OUTDIR/CalcVault-1.0.16-online.apk" || exit 44
md5sum "$OFF" "$ON"
echo "=== DONE $(date -u +%H:%M:%S) ==="
