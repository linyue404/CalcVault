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
LOG="$OUTDIR/publish.log"

# 版本号从 app/build.gradle.kts 读，别再手改脚本里的常量
VERSION=$(grep -m1 'versionName' "$PROJ/app/build.gradle.kts" | sed -E 's/.*"([^"]+)".*/\1/')
VCODE=$(grep -m1 'versionCode' "$PROJ/app/build.gradle.kts" | sed -E 's/[^0-9]*([0-9]+).*/\1/')
TAG="v$VERSION"
NOTES='· 计算器可以连打多个 0 了：密码带前导 0（比如 007）也能输进去
· 数字区支持插入符：点一下任意两位之间，退格就删那一位
· 修掉 CDN 缓存旧清单导致「检查更新」看不到新版本的问题' 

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
if [ "${ONLY_PUSH:-0}" = "1" ]; then
  echo "[2/5] ONLY_PUSH=1，跳过取包与清单，只同步源码"
else
export VERSION VCODE TAG REPO NOTES
echo "[2/5] 取 APK（$TAG）"
ON="$WORK/CalcVault-$VERSION-online.apk"
OFF="$WORK/CalcVault-$VERSION-offline.apk"
if [ "${LOCAL_APK:-0}" = "1" ]; then
  # 兜底：沙箱本地包（LOCAL_APK=1 bash tools/publish_repo.sh）
  cp -f "$APKDIR/CalcVault-$VERSION-offline.apk.bin" "$OFF" || exit 20
  cp -f "$APKDIR/CalcVault-$VERSION-online.apk.bin" "$ON" || exit 20
else
  # 拉"当前 main HEAD"那次成功的 build-apk 运行的 artifact。
  # 必须按 headSha 对齐：否则刚发版时 main 上最新成功的 run 还是上一版，
  # 会把旧包当成新包挂上去（1.0.17 的包名去找 1.0.16 的产物，直接报错）。
  TARGET_SHA=$(gh api "repos/$REPO/commits/main" -q .sha 2>/dev/null)
  RUN_ID=""
  for i in $(seq 1 30); do
    RUN_ID=$(gh run list -R "$REPO" -w build-apk -b main -L 10 \
      --json databaseId,status,conclusion,headSha \
      -q "[.[] | select(.headSha==\"$TARGET_SHA\" and .status==\"completed\" and .conclusion==\"success\")][0].databaseId" 2>/dev/null)
    [ -n "$RUN_ID" ] && break
    echo "  等 Actions 出包…（第 $i 次，等 ${TARGET_SHA:0:7}）"
    sleep 20
  done
  [ -n "$RUN_ID" ] || { echo "NO_ACTIONS_ARTIFACT"; exit 22; }
  rm -rf "$WORK/art"; mkdir -p "$WORK/art"
  gh run download "$RUN_ID" -R "$REPO" -n CalcVault-release-apk -D "$WORK/art" || exit 23
  cp -f "$WORK/art/CalcVault-$VERSION-offline.apk" "$OFF" || exit 20
  cp -f "$WORK/art/CalcVault-$VERSION-online.apk" "$ON" || exit 20
  echo "  artifact 来自 run $RUN_ID"
fi
# 防呆：被云盘清零的文件不是 zip（头 4 字节应为 PK\x03\x04）
for f in "$OFF" "$ON"; do
  [ "$(head -c 4 "$f" | od -An -tx1 | tr -d ' \n')" = "504b0304" ] || { echo "BAD_ZIP $f"; exit 21; }
done
SHA=$(sha256sum "$ON" | awk '{print $1}')
export SHA
echo "[2/5] offline $(stat -c%s "$OFF") / online $(stat -c%s "$ON") bytes sha256=$SHA"

# ---- 3) 生成 version.json ---------------------------------------------------
python3 - "$PROJ/version.json" <<PY
import json, sys, os
notes = os.environ.get("NOTES", "").strip()
data = {
    "versionCode": int(os.environ["VCODE"]),
    "versionName": os.environ["VERSION"],
    "notes": notes,
    "apk": f"https://github.com/{os.environ['REPO']}/releases/download/{os.environ['TAG']}/CalcVault-{os.environ['VERSION']}-online.apk",
    "sha256": os.environ["SHA"],
    "page": f"https://github.com/{os.environ['REPO']}/releases/latest",
}
open(sys.argv[1], "w", encoding="utf-8").write(json.dumps(data, ensure_ascii=False, indent=2) + "\n")
PY
echo "[3/5] version.json 写好"
fi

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

# 仓库版差异：README 换成开源版、开发日志进 docs/
# 赞赏码位图从 2026-12-10 起入库（主人明确要求公开，不然赞赏功能没意义），
# 所以仓库构建和私有构建现在完全一致，只差 README。
mkdir -p docs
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
if [ "${ONLY_PUSH:-0}" = "1" ]; then
  echo "=== PUBLISH DONE（仅推源码） $(date -u +%H:%M:%S) ==="
  exit 0
fi
echo "[5/5] Release $TAG"
if gh release view "$TAG" >/dev/null 2>&1; then
  echo "  已存在，补附件"
  gh release upload "$TAG" "$ON" "$OFF" --clobber || echo "UPLOAD_FAILED"
else
  printf '## CalcVault %s\n\n%s\n\n### 下载\n\n| 文件 | 说明 |\n| --- | --- |\n| CalcVault-%s-offline.apk | 零网络权限，检查更新走浏览器下载页 |\n| CalcVault-%s-online.apk | 含 INTERNET，应用内自动检查更新 |\n\n两个包签名相同，可互相覆盖安装。\n\n```\nsha256(online) = %s\n```\n' \
    "$VERSION" "$NOTES" "$VERSION" "$VERSION" "$SHA" > "$WORK/notes.md"
  gh release create "$TAG" "$ON" "$OFF" \
    --title "CalcVault $VERSION" --notes-file "$WORK/notes.md" || exit 40
fi
gh release view "$TAG" --json url,assets -q '.url' 2>/dev/null
echo "=== PUBLISH DONE $(date -u +%H:%M:%S) ==="
