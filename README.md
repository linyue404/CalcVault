# CalcVault · 加密保险箱

一个**伪装成计算器**的 Android 本地相册保险箱。

照片、视频、便签、任意文件，全部以 **AES-256-GCM 分块加密**存在应用私有目录里；桌面上是一个普通计算器，输入密码按 `=` 才会进保险箱。

不是云盘，不是同步工具，也不打算是。它的全部价值只有一句话：**东西只在你这台手机上，而且只有你能打开。**

---

## 两个版本

| 版本 | 网络权限 | 检查更新 | 适合谁 |
| --- | --- | --- | --- |
| `offline`（默认） | **一个都没有** | 打开下载页，由浏览器去下载 | 要"系统层面就不可能联网"的人 |
| `online` | `INTERNET` + `REQUEST_INSTALL_PACKAGES` | 应用内检测 → 下载 → 校验签名 → 覆盖安装 | 想省事、能接受一个网络权限的人 |

两个包 `applicationId` 与签名都相同，可以互相覆盖安装，**数据不会丢**。

> 为什么会有 `online` 版：应用内自动更新必须联网。这是对"绝不声明 INTERNET"的一次明确取舍，
> 不是悄悄加进去的 —— 代码里碰网络的地方只有 `update/UpdateChecker.kt`（拉一个几十字节的
> `version.json`）和 `update/UpdateInstaller.kt`（下载 APK），可以直接审计。
> 如果你要的是"系统层面不可能联网"，装 `offline` 版。

---

## 七条底线

1. **默认零网络权限。** 主 `AndroidManifest.xml` 里没有 `INTERNET`；`offline` flavor 还会用
   `tools:node="remove"` 把任何依赖偷偷合并进来的网络权限再剥一遍。
2. **加密后才落盘。** 原图先读进内存、剥离元数据、再写进 `filesDir` 的密文文件，公共相册里
   不会出现明文副本。
3. **导入成功即删原图。** 并尽力清理 MediaStore 索引与"最近删除"；删不掉会**明确提示**，
   不制造"假安全"。
4. **展示页防截屏。** 看图/看视频的 Activity 全部 `FLAG_SECURE`，最近任务列表里也不留缩略图。
5. **元数据剥干净。** EXIF、GPS、设备型号、拍摄时间、软件名，逐项清掉；视频走无损重封装，
   丢掉容器里能识别来源的盒子。
6. **不用系统输入法。** 密码键盘是自绘的，不经过 IME，减少被输入法记录/上传的可能。
7. **双密码双空间 + 图标伪装。** 主密码进真空间，副密码进假空间；假空间同样能正常存东西。
   图标和名称可以在计算器 / 天气 / 备忘录 / 扫描仪之间切换。

## 技术要点

- **容器格式 CVF1**：128 字节 header + 64KB 分块 AES-GCM。`AAD` 绑定 header，
  改一个字节就解不开；每块 nonce 由 `baseNonce(8B) ‖ counter(4B)` 组成。
- **三把钥匙**：PIN → `PBKDF2WithHmacSHA256`(210,000 次)；Android Keystore 里的不可导出
  AES-256；以及用后者包裹的 `vaultKey`。每份文件再有自己的 DEK。
- **只用系统 API**：`javax.crypto`、`MediaMetadataRetriever`、`MediaMuxer`。
  没有三方加密库、没有图片加载库、没有 WebView、没有埋点。
- **release 抹 Log**：R8 混淆 + `proguard-rules.pro` 把 `android.util.Log` 的
  `d/i/v/w/e` 全部 `assumenosideeffects`，出包后 `dexdump` 里一处调用都查不到。

---

## 构建

需要 **JDK 17**、**Android SDK Platform 35 + Build-Tools 35.0.0**、**Gradle 8.9**。
（仓库没有提交 `gradle-wrapper.jar`，用本机 gradle 或 Android Studio 打开都可以。）

```bash
# 零网络版
gradle :app:assembleOfflineRelease

# 联网版（自动更新）
gradle :app:assembleOnlineRelease

# 单元测试（加密容器格式 / MP4 净化 / 计算器求值）
gradle :app:testOfflineReleaseUnitTest
```

产物在 `app/build/outputs/apk/<flavor>/release/`。

### 签名

发布包从根目录 `keystore.properties` 读签名信息（该文件**不进仓库**）：

```properties
storeFile=signing/your-release.jks
storePassword=******
keyAlias=your-alias
keyPassword=******
```

没有这个文件时 release 包保持未签名，构建不会失败 —— 方便你 fork 下来自己出包。

> **务必自己备份 keystore。** 换了签名就无法覆盖安装，旧数据只能靠导出再导入搬过去。

### 仓库里的两处差异

- 赞赏二维码位图（`qr_wechat.png` / `qr_alipay.png`）没有入库，`dialog_sponsor.xml`
  指向占位图 `@drawable/qr_placeholder`。放进同名 PNG 就还原了。
- 同理，`gradle/wrapper/` 没有提交，用本机 gradle 即可。

---

## 更新机制

仓库根目录的 [`version.json`](version.json) 就是版本清单：

```json
{
  "versionCode": 17,
  "versionName": "1.0.16",
  "notes": "更新说明",
  "apk": "https://github.com/linyue404/CalcVault/releases/download/v1.0.16/CalcVault-1.0.16-online.apk",
  "sha256": "<APK 的 SHA-256>",
  "page": "https://github.com/linyue404/CalcVault/releases/latest"
}
```

`online` 版按 jsDelivr → GitHub 的顺序拉这个文件（都是只读、匿名、几十字节）。
下载完 APK 后做**两道校验**再交给系统安装器：

1. 比对 `version.json` 里的 SHA-256；
2. 比对 APK 的签名证书和当前安装的包是不是同一张。

任何一项不过就放弃安装 —— 否则中间人换一个包，用户点一下就等于装了个木马。

---

## 目录结构

```
app/src/main/java/com/tools/simplecalculator/
├── crypto/        CVF1 容器、AES-GCM、KDF、Keyring、Keystore
├── data/          导入/导出流程、MediaStore 清理、索引
├── media/         元数据剥离、MP4 无损重封装、安全位图加载
├── security/      密码路由、双空间、会话、生物识别
├── ui/            计算器外壳 / 保险箱 / 查看器 / 便签 / 二维码
└── update/        版本检查、下载、签名校验、安装（仅 online 版）
```

---

## 许可

[MIT](LICENSE)

## 免责

- 密钥绑定设备，**卸载或换机可能导致数据永久丢失**。重要内容请定期导出。
- 系统层面的行为（云相册同步、第三方相册缓存、部分 ROM 的"最近删除"）不受本应用控制。
- 这是一个个人项目，不提供任何形式的担保。用之前先自己跑一遍单元测试和真机验证。
