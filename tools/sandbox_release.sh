#!/bin/bash
# 沙箱里构建签名 release 包。--setup 只装工具链，--build 只构建。
set -e
PROJ="/Coze/Drive/和编程专家的新项目（3）/CalcVault"
export JAVA_HOME=/opt/jdk17
export PATH=$JAVA_HOME/bin:/opt/gradle-8.9/bin:/opt/android-sdk/cmdline-tools/latest/bin:/opt/android-sdk/platform-tools:$PATH
export ANDROID_HOME=/opt/android-sdk
export ANDROID_SDK_ROOT=/opt/android-sdk

setup() {
  [ -x /opt/jdk17/bin/java ] && { echo "toolchain exists"; return; }
  mkdir -p /opt/dl && cd /opt/dl
  curl -sL -o jdk.tgz "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
  tar xzf jdk.tgz -C /opt && mv /opt/jdk-17* /opt/jdk17
  mkdir -p /opt/android-sdk/cmdline-tools
  curl -sL -o cmd.zip "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
  unzip -q cmd.zip -d /opt/android-sdk/cmdline-tools
  mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest
  yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null 2>&1 || true
  /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --install "platform-tools" "platforms;android-35" "build-tools;35.0.0" >/dev/null
  curl -sL -o gradle.zip "https://services.gradle.org/distributions/gradle-8.9-bin.zip"
  unzip -q gradle.zip -d /opt
  echo "setup done"
}

build() {
  rm -rf /tmp/p && mkdir -p /tmp/p
  ( cd "$PROJ" && tar cf - --exclude=./app/build --exclude=./build --exclude=./.gradle . ) | ( cd /tmp/p && tar xf - )
  echo "sdk.dir=/opt/android-sdk" > /tmp/p/local.properties
  mkdir -p /tmp/p/signing
  # 口令从环境变量取，不写在脚本里
  : "${STORE_PASS:?export STORE_PASS=<keystore 口令>}"
  : "${KEY_PASS:=$STORE_PASS}"
  if [ ! -f /tmp/p/signing/calcvault-release.jks ]; then
    keytool -genkeypair -v -keystore /tmp/p/signing/calcvault-release.jks \
      -alias calcvault -keyalg RSA -keysize 2048 -validity 36500 \
      -storepass "$STORE_PASS" -keypass "$KEY_PASS" \
      -dname "CN=CalcVault, OU=Personal, O=Personal, L=Beijing, ST=Beijing, C=CN" 2>&1 | tail -2
  fi
  cd /tmp/p
  gradle :app:assembleRelease --no-daemon --console=plain --max-workers=1 \
    -Dorg.gradle.jvmargs="-Xmx1500m -XX:MaxMetaspaceSize=384m"
  /opt/android-sdk/build-tools/35.0.0/apksigner verify --print-certs \
    app/build/outputs/apk/release/app-release.apk | head -6
  ls -la app/build/outputs/apk/release/
}

case "$1" in
  --setup) setup ;;
  --build) build ;;
  *) echo "usage: $0 --setup|--build"; exit 2 ;;
esac
