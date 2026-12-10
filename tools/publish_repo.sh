#!/bin/bash
# 一次性发布：授权 GitHub → 取构建产物 → 生成 version.json → 推源码 → 发 Release
#
# 为什么不用 Coze 的 GitHub MCP 直接推：
#   那个通道一次只能提交一个**文本**文件，1MB 的 APK 二进制根本推不上去，
#   也没法创建 Release 附件。所以这里走 gh + git。
#
# 断点续传：每一步都幂等，中断后重跑会跳过已完成的部分（已授权就跳过授权、
# 已推过就快进、Release 已存在就只补附件）。
set -u

PROJ="/Coze/Drive/和编程专家的新项目（3）/CalcVault"
ROOT="/Coze/Drive/和编程专家的新项目（3）"
APKDIR="$ROOT/.runtime/apk"          # 这里放 *.apk.bin（云盘会把 .apk 文件清零，见下）
OUTDIR="$ROOT/.runtime/build"
EXTRA="$ROOT/.runtime/repo"
WORK="/tmp/pub"
REPO="linyue404/CalcVault"
TAG="v1.0.16"
LOG="$OUTDIR/publish.log"

# 产物由 GitHub Actions 产出（主人要求：构建部署都在 GitHub 上做），
# 本地只负责把 artifact 拉下来、写 version.json、推源码、挂 Release。
# 云盘（FUSE）会把扩展名为 .apk 的文件内容清成 0，所以本地缓存才改名 .apk.bin。

export GH_CONFIG_DIR="$ROOT/.runtime/gh"
mkdir -p "$GH_CONFIG_DIR" "$OUTDIR" "$WORK" "$APKDIR"
chmod 700 "$GH_CONFIG_DIR" 2>/dev/null
exec >>"$LOG" 2>&1

echo "=== PUBLISH $(date -u +%H:%M:%S) ==="

# ---- 1) 授权 ----------------------------------------------------------------
# 优先用主人给的 PAT：放 .runtime/gh/token（600，且 .runtime 不参与 tar，绝不会进仓库），
# 走 GH_TOKEN 环境变量，不写进 hosts.yml。没有令牌时才退到设备授权。
if [ -s "$ROOT/.runtime/gh/token" ]; then
  GH_TOKEN="$(cat "$ROOT/.runtime/gh/token")"; export GH_TOKEN
fi
if [ -z "${GH_TOKEN:-}" ]; then
  echo "[1/5] 无令牌，改用设备授权：打开 https://github.com/login/device"
  printf '\n' | gh auth login --hostname github.com --git-protocol https --web || {
    echo "AUTH_FAILED"; exit 10; }
fi
gh api user -q .login || exit 11
echo "[1/5] 授权 OK"

# ---- 2) 取产物 --------------------------------------------------------------
echo "[2/5] 取 APK"
ON="$WORK/CalcVault-1.0.16-online.apk"
OFF="$WORK/CalcVault-1.0.16-offline.apk"
if [ "${LOCAL_APK:-0}" = "1" ]; then
  # 兜底：沙箱本地包（LOCAL_APK=1 bash tools/publish_repo.sh）
  cp -f "$APKDIR/CalcVault-1.0.16-offline.apk.bin" "$OFF" || exit 20
  cp -f "$APKDIR/CalcVault-1.0.16-online.apk.bin" "$ON" || exit 20
else
  # 拉最近一次成功的 build-apk 运行的 artifact（最多等 10 分钟，等 CI 出包）
  RUN_ID=""
  for i in $(seq 1 30); do
    RUN_ID=$(gh run list -R "$REPO" -w build-apk -b main -L 5 \
      --json databaseId,status,conclusion \
      -q '[.[] | select(.status=="completed" and .conclusion=="success")][0].databaseId' 2>/dev/null)
    [ -n "$RUN_ID" ] && break
    echo "  等 Actions 出包…（第 $i 次）"
    sleep 20
  done
  [ -n "$RUN_ID" ] || { echo "NO_ACTIONS_ARTIFACT"; exit 22; }
  rm -rf "$WORK/art"; mkdir -p "$WORK/art"
  gh run download "$RUN_ID" -R "$REPO" -n CalcVault-release-apk -D "$WORK/art" || exit 23
  cp -f "$WORK/art/CalcVault-1.0.16-offline.apk" "$OFF" || exit 20
  cp -f "$WORK/art/CalcVault-1.0.16-online.apk" "$ON" || exit 20
  echo "  artifact 来自 run $RUN_ID"
fi
# 防呆：被云盘清零的文件不是 zip（头 4 字节应为 PK\x03\x04）
for f in "$OFF" "$ON"; do
  [ "$(head -c 4 "$f" | od -An -tx1 | tr -d ' \n')" = "504b0304" ] || { echo "BAD_ZIP $f"; exit 21; }
done
SHA=$(sha256sum "$ON" | awk '{print $1}')
echo "[2/5] offline $(stat -c%s "$OFF") / online $(stat -c%s "$ON") bytes sha256=$SHA"

# ---- 3) 生成 version.json ---------------------------------------------------
cat > "$PROJ/version.json" <<EOF
{
  "versionCode": 17,
  "versionName": "1.0.16",
  "notes": "· 帮助菜单新增「开源仓库」，一键跳到 GitHub\n· 帮助菜单新增「反馈与建议」，可直接发邮件或复制邮箱\n· 新增「检查更新」：发现新版本会弹窗，可直接下载并覆盖安装（数据不丢）\n· 联网版与离线版分开出包，离线版依旧零网络权限\n· 切视频时不再闪一帧被拉伸的旧画面\n· 双指缩放改为精确锚定，放大哪里就停在哪里",
  "apk": "https://github.com/$REPO/releases/download/$TAG/CalcVault-1.0.16-online.apk",
  "sha256": "$SHA",
  "page": "https://github.com/$REPO/releases/latest"
}
EOF
echo "[3/5] version.json 写好"

# ---- 4) 推源码 --------------------------------------------------------------
echo "[4/5] 同步源码"
rm -rf "$WORK/repo"
git clone -q "https://github.com/$REPO.git" "$WORK/repo" || exit 30
cd "$WORK/repo" || exit 31

# 清掉上一轮的旧内容（除了 .git），保证推上去的和本地完全一致
find . -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} +

# 拷本地工程，排除构建产物、签名私钥、临时目录
( cd "$PROJ" && tar cf - \
    --exclude=build --exclude=.gradle --exclude=.git --exclude=.runtime \
    --exclude=keystore.properties --exclude='*.jks' --exclude='*.keystore' \
    --exclude='*.apk' --exclude='*.apk.bin' --exclude='*.aab' --exclude=local.properties . ) \
  | tar xf - || exit 32

# 仓库版差异：二维码位图不入库 → 换成占位图；README 换成开源版；开发日志进 docs/
mkdir -p app/src/main/res/drawable docs
rm -f app/src/main/res/drawable-nodpi/qr_wechat.png app/src/main/res/drawable-nodpi/qr_alipay.png
rmdir app/src/main/res/drawable-nodpi 2>/dev/null
cp "$EXTRA/dialog_sponsor.xml" app/src/main/res/layout/dialog_sponsor.xml
cp "$EXTRA/qr_placeholder.xml" app/src/main/res/drawable/qr_placeholder.xml
[ -f README.md ] && cp README.md docs/DEVLOG.md
cp "$EXTRA/README.md" README.md
cp "$EXTRA/LICENSE" LICENSE

# 双保险：私钥绝不上传
if find . -name '*.jks' -o -name 'keystore.properties' | grep -q .; then
  echo "LEAK_GUARD_TRIPPED"; exit 33
fi

git config user.name "linyue404"
git config user.email "1834235154@qq.com"
git add -A
git commit -q -m "CalcVault 1.0.16：开源仓库入口 / 反馈邮箱 / 检查更新" || echo "nothing to commit"
git branch -M main
git -c credential.helper='!f() { echo username=x-access-token; echo password=$GH_TOKEN; }; f' \
  push -q -u origin main --force || exit 34
echo "[4/5] 推送完成：$(git rev-list --count HEAD) commits, $(git ls-files | wc -l) files"

# ---- 5) 发 Release ----------------------------------------------------------
echo "[5/5] Release $TAG"
if gh release view "$TAG" >/dev/null 2>&1; then
  echo "  已存在，补附件"
  gh release upload "$TAG" "$ON" "$OFF" --clobber || echo "UPLOAD_FAILED"
else
  cat > "$WORK/notes.md" <<EOF
## CalcVault 1.0.16

- 帮助菜单新增「开源仓库」，一键跳转 GitHub
- 帮助菜单新增「反馈与建议」：可直接发邮件，或复制邮箱
- 新增「检查更新」：发现新版本弹窗提示，可直接下载并覆盖安装（数据不丢）
- 拆成离线版 / 联网版两个包，离线版依旧零网络权限
- 切视频时不再闪一帧被拉伸的旧画面
- 双指缩放改为精确锚定，放大哪里就停在哪里

### 下载

| 文件 | 说明 |
| --- | --- |
| CalcVault-1.0.16-offline.apk | 零网络权限，检查更新走浏览器下载页 |
| CalcVault-1.0.16-online.apk | 含 INTERNET，应用内自动检查更新 |

两个包签名相同，可互相覆盖安装。

\`\`\`
sha256(online) = $SHA
\`\`\`
EOF
  gh release create "$TAG" "$ON" "$OFF" \
    --title "CalcVault 1.0.16" --notes-file "$WORK/notes.md" || exit 40
fi
gh release view "$TAG" --json url,assets -q '.url' 2>/dev/null
echo "=== PUBLISH DONE $(date -u +%H:%M:%S) ==="
