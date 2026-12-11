# CalcVault — 本地加密相册保险箱（伪装成计算器）

> 纯本地、无网络权限、AES-256-GCM、双密码假空间。
> UI 方案：**传统 XML + ViewBinding**（可逐行肉眼审计，依赖最少）。

## 进度

| 步骤 | 内容 | 状态 |
|---|---|---|
| Step 1 | AndroidManifest.xml / 权限精简 / FLAG_SECURE 基类 / Activity Alias 伪装 / Gradle & R8 | ✅ 已完成 |
| Step 2 | 加密工具类：AES-256-GCM + 文件头防篡改 + EXIF 剥离 + 内存 Bitmap | ✅ 已完成 |
| Step 3 | 导入流水线：选图 → 加密 → 私有目录 → 删原图 → 清 MediaStore | ✅ 已完成 |
| Step 4 | 自绘安全键盘 + 双密码路由（真/假空间） | ✅ 已完成 |
| Step 5 | 计算器外壳 UI + 动态图标切换 + 假空间假照片 | ✅ 已完成 |
| Step 6 | 导出到相册 / 改密码 / 多选删除 / 双指缩放 / 非图片过滤 | ✅ 已完成 |
| Step 7 | 视频支持 / 日期分组 + 时间筛选 / 指纹解锁 / 伪装损坏模式 | ✅ 已完成 |
| 构建验证 | `assembleDebug` + `assembleRelease` + 单元测试 | ✅ 实际编译通过（产物见文末） |

## 加密容器 CVF1（Step 2 产物）

- 格式参考实现：`tools/verify_format.py`（Python，与 Kotlin 逐字节对齐，16 项攻击用例全部拦截）
- JVM 单测：`app/src/test/java/com/tools/simplecalculator/crypto/CvFileTest.kt`
  ```bash
  ./gradlew :app:testDebugUnitTest --tests "com.tools.simplecalculator.crypto.CvFileTest"
  python3 tools/verify_format.py
  ```
- 三把钥匙：PIN→PBKDF2→PK（只解 verifier）；Keystore 密钥（解 vaultKey）；vaultKey（包裹每个文件的 DEK）
- 关键取舍：vaultKey 只绑 Keystore，不绑 PIN。因为 4 位 PIN 只有 1e4 空间，PBKDF2 挡不住离线爆破；
  Keystore 密钥在 TEE 内不可导出，拷走文件也解不开。代价是卸载 App = 数据永久丢失。

## 导入流水线（Step 3 产物）

两段式，顺序不可调换：

```
stage(uri)  → 解码 → 重编码剥元数据 → 流式加密落盘 → 解密回读 SHA-256 比对
                                    ↓ 通过
             commit(stage)  ← 原图确认删除后，才写索引
             rollback(stage) ← 原图没删掉 / 用户取消，密文副本一并撤销
```

全有或全无：原图还在公共相册，就不允许保险箱里留副本，否则用户会误以为"已经安全了"。

删除能力边界（必须写进产品说明）：
- 能删：MediaStore 索引行 + 缩略图缓存（系统媒体库自己维护的那份）
- 不能删：第三方相册 App 自己的缓存目录；已同步到云相册的副本；某些 ROM 只置 IS_TRASHED 标记的行
- 永远不用 createTrashRequest（那只是移进回收站，文件还在系统里躺 30 天）

## 双密码路由（Step 4 产物）

```
输入 PIN（CharArray，不转 String）
        │
        ├─ 限速检查（连续失败 5 次起，30s 起翻倍，上限 30min）
        │
        ├─ 并行验空间 0（真）  ┐  两个永远都跑，
        └─ 并行验空间 1（假）  ┘  耗时取最大值 → 无时序侧信道
                 │
      ┌──────────┴──────────┐
   命中 0                命中 1              都失败
      │                    │                  │
  kr_0.vaultKey()      kr_1.vaultKey()   只提示"密码错误"
      │                    │              （不说有几个空间）
      └────────┬───────────┘
               ▼
      VaultSession.unlock(spaceId, key)   ← 密钥只在内存，60s 空闲自动抹零
```

四条不可让步的约束：

1. **两个密码互斥**：`setupBoth()` 里 `require(!realPin.contentEquals(decoyPin))`。副密码能开真空间 = 假空间没有保护意义。
2. **必须并行双验**：若"先真后假"，进真空间会快一次 PBKDF2（0.5~1.5s），掐表就能判断你在哪个空间。
3. **失败计数只有一个**：真假各一套计数会被"各试 4 次"翻倍爆破。
4. **假空间必须能正常存照片**：只能进不能存的空间，本身就是破绽。

## 安全键盘（Step 4 产物）

`SecureKeypadView` 是纯 Canvas 绘制的 View，不是 `EditText`：

| 攻击面 | 处理方式 |
|---|---|
| 第三方输入法抓按键流 | 全程无 `EditText` / 无 `InputConnection` / 无 `TextWatcher` |
| 无障碍服务读 View 树文字 | Canvas 绘制不产生文本节点 + `importantForAccessibility = NO` |
| 四指同按绕过失败计数 | `pointerCount > 1` 直接丢弃整次触摸 |
| 点击音泄露按键节奏 | `isSoundEffectsEnabled = false` |
| 截屏/录屏 | 宿主 Activity + 弹窗窗口均 `FLAG_SECURE` |

挡不住的：另一台手机对着屏幕拍、root 后读进程内存、物理侧信道（按压力度/声音）。

## 使用流程（这是给你自己看的，App 里一个字都不能出现）

1. 首次安装，桌面显示「计算器」。打开后输入任意 4~8 位数字，按 `=` → 进入初始化。
2. 依次设置 **主密码**、**副密码**（两者必须不同），然后可选地往副空间放 3~5 张照片。
3. 之后每次解锁：在计算器里输入密码，按 `=`。
   - 主密码 → 真空间
   - 副密码 → 假空间（同样能正常导入/浏览/删除，看不出区别）
   - 输错 → 就是一次普通计算：`1234 = 1234`，没有任何错误提示
4. 进相册后：`添加` 选图/选视频导入；列表按天分组（今天 / 昨天 / 本周 / 更早的具体日期）；
   顶部 `全部` 可按时间筛选（全部 / 今天 / 本周 / 本月）；长按缩略图进入多选（批量删除 / 批量导出）；
   点开可双指缩放、双击放大，视频直接播放，底部栏导出或移除；右上角 `密码` 可改当前空间密码。
5. 隐藏入口（都不出现在任何文案里，只有你知道）：
   - **长按标题** → 更多菜单：指纹解锁开关 / 伪装模式开关 / 切换外观；
   - **长按 `添加`** → 快捷切换桌面图标外观；
   - **长按计算器的 `=`** → 指纹解锁（需先在保险箱里开启；没开启时静默无反应）；
   - **伪装模式下长按屏幕中央** → 关闭伪装（逃生口）。
6. 离开保险箱 60 秒后再回来，需要重新输密码（指纹已开启则长按 `=` 直接进）。

## 已实现 / 未实现

已实现：断网、AES-256-GCM 分块加密、EXIF 全剥离、导入后删原图并清 MediaStore、
FLAG_SECURE、自绘键盘、双密码双空间、内存解密渲染、动态图标、空闲自动锁定、失败限速、
导出到相册（API 29+ 走 IS_PENDING，26~28 走公共目录 + MediaScanner）、
改密码（只重算 salt+verifier，不重新加密照片）、多选批量删除、双指缩放、非图片文件明确拒收。

Step 7 补齐的四项（原来列为"未实现"）：
- **视频支持**：`MediaExtractor + MediaMuxer` 重封装（不转码，画质无损）剥掉容器级元数据
  （udta / ©xyz 即 GPS / 拍摄设备 / 创建软件），首帧抽出来单独加密成 `<id>.t.c` 当缩略图，
  播放时才解密到 `cacheDir` 临时文件，退出即删、每次进保险箱再兜底清一遍。
- **日期分组 + 时间筛选**：RecyclerView 双 viewType（header 占满 3 列，靠 SpanSizeLookup），
  按天分组（今天/昨天/本周/具体日期），顶部按钮切 全部/今天/本周/本月。
- **指纹解锁**：平台 `BiometricPrompt`（API 28+，26/27 不提供入口，不降级到已废弃的
  FingerprintManager）+ Keystore `setUserAuthenticationRequired(true)` 的密钥包裹 vaultKey。
  指纹只是"打开这把钥匙的前提"，由 TEE 判定；换指纹/改锁屏 → 密钥作废 → 自动回退密码并关闭开关。
- **伪装损坏模式**：整个列表被"数据已损坏"页面盖住，按钮全部收起；长按该页面可关掉（逃生口）。

仍未实现（明确不做，理由如下）：
- 全文搜索：搜索需要把明文内容/文件名落到某处才能索引，与"不留明文"直接冲突；
- 云端备份 / 换机迁移：vaultKey 绑在 Keystore 上，换机即失效。要做必须另设一套
  "密码独立加密的导出包"格式，属于独立工程；
- 假空间的指纹：副密码的存在意义就是"交出去"，给它加指纹等于白送。

## 目录约定（后续步骤会往这里加文件）

```
app/src/main/
├── AndroidManifest.xml
├── java/com/tools/simplecalculator/
│   ├── VaultApp.kt
│   ├── ui/base/SecureActivity.kt        # FLAG_SECURE 基类
│   ├── ui/calculator/                   # 计算器外壳（Step 5）
│   ├── ui/vault/                        # 相册 / 大图浏览（Step 3、4）
│   ├── ui/setup/                        # 首次设置密码（Step 4）
│   ├── ui/lock/                         # Step 4：SecureKeypadView / PinDotsView / PinPadDialog
│   ├── security/                        # PasswordRouter / VaultSession / BiometricUnlock / SpacePrefs
│   ├── media/                           # MetadataStripper / SecureBitmapLoader / VideoTool / VideoCache
│   ├── crypto/                          # Step 2
│   └── data/                            # Step 3
└── res/
    ├── values/{strings,themes}.xml
    └── xml/data_extraction_rules.xml
```

## Step 1 自检清单（务必自己跑一遍，不要相信任何“应该没问题”）

1. **合并后的 Manifest 里不能有 INTERNET**
   ```bash
   ./gradlew :app:processReleaseManifest
   grep -n "INTERNET\|ACCESS_NETWORK" \
     app/build/intermediates/merged_manifest/release/AndroidManifest.xml
   # 期望：无输出
   ```
2. **成品 APK 的权限表**
   ```bash
   $ANDROID_HOME/build-tools/35.0.0/aapt2 dump permissions app/build/outputs/apk/release/app-release.apk
   # 期望：WRITE_EXTERNAL_STORAGE / READ_EXTERNAL_STORAGE（都带 maxSdkVersion=28）
   #       + USE_BIOMETRIC；没有 INTERNET
   ```
3. **桌面只有一个图标**
   安装后检查 Launcher，确认 4 个 alias 中只有 `Calculator` 生效；切换后再查一次。

## 已知边界（不是 bug，是平台事实）

- 无 INTERNET 权限 ≠ 绝对断网：同设备其他 App、系统媒体扫描、云相册同步不受本 App 控制；照片若曾被云相册同步，删本地不影响云端。
- API 30+ 删除“非本 App 创建”的照片必须走 `MediaStore.createDeleteRequest()`，系统会弹一次确认框，无法静默。
- 第三方相册 App 自己的缩略图缓存无法清除。
- 双密码的“合理推诿”存在侧信道（文件数量、占用空间、使用时长），只能做到 plausible，不是密码学证明。

## 构建（沙箱里实际跑过，不是"应该能编译"）

```bash
# JDK 17 + Android SDK 35 + Gradle 8.9
export JAVA_HOME=/opt/jdk17
export PATH=$JAVA_HOME/bin:/opt/gradle-8.9/bin:$PATH
export ANDROID_HOME=/opt/android-sdk

gradle :app:assembleDebug  --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1500m -XX:MaxMetaspaceSize=384m"
gradle :app:testDebugUnitTest --no-daemon --max-workers=1
# release 建议再省一点内存 / 时间（R8 在 1 核机器上是瓶颈）
gradle :app:assembleRelease -x lintVitalRelease --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1250m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC"
```

两个在低内存机器上踩到的坑，写下来省你一次排查：

1. **`-Xmx1150m` 会在 `mergeExtDexDebug` 阶段被 OOM 杀掉**（进程直接消失、日志停在那一行，不报错）。
   1.5G 才能过 dex 合并。
2. **`packageDebug` 报 `Could not find EOCD`**：上一次打包被中断，留下了半截 APK，
   AGP 的增量打包器读它时会崩。`rm -rf app/build/outputs/apk` 重跑即可，不用 clean 整个 build。

产物：
- **签名 release 包**：`CalcVault-1.0.apk`，**795KB（813,755 字节，md5 `e8d5d573e2aef2432613f81bead11a79`）**，包名 `com.tools.simplecalculator`，
  已用 `signing/calcvault-release.jks` 签名，可直接安装（`apksigner verify` 通过）。
  目录里不放这个二进制 —— 见下面"为什么目录里没有 APK"。
- debug 包：4.0MB，包名带 `.debug` 后缀，只在开发时用。

> 说明：`local.properties` 我故意没放进来 —— 里面是构建机的 SDK 路径，放到你机器上会直接报
> "SDK location not found"。用 Android Studio 打开会自动生成；命令行构建就自己写一行
> `sdk.dir=/你的/Android/sdk`。

## v1.0.1 修复：真机上"导入失败，原图未删除"

这个提示的含义是**第一段（加密落盘）就没通过**，所以按"原图还在 → 回滚"的规则把密文撤了，照片留在相册里——数据没丢，但导入确实失败了。查下来是三个问题叠在一起：

1. **60 秒空闲锁把导入打断了**（主因）。用户在系统相册里挑照片的时间不计入 `dispatchTouchEvent`，
   挑超过 60 秒回到保险箱时 `onStart()` 判定"已超时"→ `lockAndExit()`，紧接着 picker 回调触发
   `import()`，`VaultSession.requireKey()` 抛 `IllegalStateException`，整批变成 `report == null`，
   界面上就是"导入失败，原图未删除"。
   修法：加 `awaitingPick` 标志，在系统相册里停留的时间不算空闲，回来时先 `touch()` 再判断。
2. **OOM 会让整批静默失败**。`OutOfMemoryError` 是 `Error` 不是 `Exception`，原来的
   `catch (e: Exception)` 接不住，直接冒到 `runCatching` 外层。修法：解码逐级降采样重试（最多到 1/16），
   `stage()` / `stageImage()` / `stageVideo()` / `verify()` 全部改成 `catch (Throwable)`，
   `ImportFlow` 里每张也各自 `runCatching`，单张炸不影响整批。
3. **`getType()` 返回 null 的 uri 被误判成"不是图片"**。改成：查不到 MIME 也按图片试一次解码。

顺带把失败原因显示出来了：状态栏不再是笼统的"导入失败"，而是
`导入失败：解码失败 1 张，原图未删除` / `内存不足 1 张` / `写入校验未通过 1 张`，
整批没跑起来时直接带异常类名。这样再出问题，看一眼就知道卡在哪一步。

## v1.0.6：视频画面修复 + 整体视觉重做

### 1. 视频黑屏的真正原因（不是解码，是 Surface）

上一版能播、有声音、进度也在走，就是没画面。原因在 `VideoView`：

- `VideoView` 内部是 `SurfaceView`；
- 本页继承 `SecureActivity`，窗口带 `FLAG_SECURE`；
- **带安全标记的窗口会禁用 SurfaceView 的硬件叠加层** —— 解码器在出帧，合成器不显示。
  症状就是"黑屏 + 有声音 + 进度正常"。

改用 **`TextureView` + `MediaPlayer`**（`ViewerActivity.startPlayer`）：

- TextureView 是普通 View，画面经 GPU 合成进窗口内容，既受 `FLAG_SECURE` 保护，又能正常显示；
- `MediaPlayer.setSurface(Surface(surfaceTexture))`，`prepareAsync()`；
- `setOnVideoSizeChangedListener` 里用 `Matrix` 按真实宽高比做 letterbox，竖屏全屏不会把 16:9 拉扁；
- 自绘控制条：播放/暂停、可拖动进度、`mm:ss / mm:ss`；`onStop` 自动暂停，`onDestroy` 释放。

### 2. 视觉重做（不再是"系统控件堆出来的"）

| 位置 | 改法 |
|---|---|
| 对话框 | 新增 `AppDialog` 主题，`windowBackground` 换成 22dp 圆角 shape，宽度 88%，标题 17sp medium，按钮 15sp medium |
| 键盘 | 全部按键统一圆角方块（半径 = 一格 0.30），统一 `sans-serif-medium`，统一字号（按"一格"算，所以 0 和 = 的字跟别的键一样大），只靠底色区分数字/功能/运算符 |
| 保险箱顶栏 | 56dp 高，标题 17sp medium，操作按钮改成胶囊 chip（`bg_chip`） |
| 保险箱底栏 | 状态文字降为 12sp 次要色；"＋"改成 46dp 圆形实心按钮（`bg_fab`），全屏只留一个强调点 |
| 网格 | item 12dp 圆角 + `clipToOutline`，2dp 间距，容器 6dp 内边距 |
| 空状态 | 大号「＋」+ 说明 + 操作指引三行，不再是一句干巴巴的"还没有内容" |
| 便签页 | 顶栏 chip 化，保存键实心强调色，正文 16sp / 行距 7dp / 20dp 边距 |
| 查看器 | 面板标题 16sp medium，底部操作条改渐变背景 |

### 3. 赞赏码：点击放大 + 长按保存

- 弹窗里的两张码尺寸有限、扫不动 → 点一下进 `QrActivity` 全屏大图；
- 大图页长按保存到相册（`Pictures/加密保险箱/`），API 29+ 走 `IS_PENDING` 事务，26–28 走公共目录 + MediaStore 插记录；
- 这一页**不加 FLAG_SECURE**：收款码是公开信息，加了就截不了也存不了，等于废掉这个功能。

## v1.0.5：应用名 / 左上角入口（介绍 + 赞助）/ 视频真正修好

### 1. 桌面名称

默认别名 label 从「计算器」改为「加密保险箱」（`app_name` 同步改）。

**代价要说清楚**：桌面上一个叫「加密保险箱」的图标，等于直接告诉所有人这里面有东西。
伪装的意义原本是"看起来就是个计算器"。现在这层伪装只剩图标样式和界面本身。
想改回去：保险箱 →「更多」→「外观」→ 选「计算器」即可（别名切换，不用重装）。

### 2. 左上角圆形入口

计算器左上角加了一个 40dp 的浅灰圆形「?」按钮（`bg_help_circle.xml`），
点开是一个二级菜单：**软件介绍** / **支持开发**。

- 软件介绍：`dialog_about.xml` + 可滚动、可选中的长文本（`about_intro`）。
- 支持开发：`dialog_sponsor.xml`，微信赞赏码 + 支付宝收款码（`drawable-nodpi/qr_wechat.png`、`qr_alipay.png`），
  图片按 640px 宽压过，两张合计约 220 KB，不额外增加依赖。

同样要提醒：这个按钮**任何人**点开都能看到"这是加密保险箱"。
如果哪天想恢复伪装，把这个入口改成"进保险箱后才可见"就行，代码里只有一处 `binding.help`。

### 3. 视频黑屏 / 无法播放 —— 这次是从根上换掉方案

上一版用 `MediaExtractor + MediaMuxer` 重封装来"丢元数据"。这条路本身是错的：

- 重封装要自己搬 track、搬 csd（H.264/H.265 的 SPS/PPS）、搬时间戳；
- 任何一处写不对，产物就是"文件存在、系统解不了"的坏视频 —— 表现正好是黑屏或"无法播放"；
- 而用户的原始文件本来是好的，等于我们把它弄坏了。

**现在的做法（`Mp4Sanitizer`）**：只做字节级裁剪，不动画面。

- 顺序解析 MP4/MOV 的 box 链（`ftyp` / `mdat` / `moov` …），`mdat` 原样流式搬运，一个字节不改；
- 只把 `moov` 读进内存（限 32 MB），递归剪掉 `udta` 里的隐私 box：
  `©xyz`(GPS)、`©mak`/`©mod`(厂商/机型)、`©swr`(软件)、`©day`、`©cmt`、`©too`、`loci`、`XMP_`、`meta`；
- 剪完重算 box 长度写回，结构解析失败就**原样保留**，绝不为了"干净"把文件弄坏；
- 不是 ISO-BMFF（mkv/avi/ts）就整份原样加密，能播优先。

播放侧同时改了两处：

1. 临时文件扩展名按真实容器给（`video/quicktime` → `.mov`、`video/3gpp` → `.3gp`），
   不再一律命名成 `.mp4`（部分 OEM 的 MediaPlayer 会先看后缀）。
2. `onError` 不再只弹一个错误码：直接降级成"普通文件"面板，给「用其他应用打开」，
   让外部播放器接手。系统解不了的编码（比如某些 10bit HEVC）不再等于"打不开"。

## v1.0.4 新增：便签 / 任意文件 / 音频 / 分类 / 双指缩放 / 视频修复

### 1. 便签（记事本）

- 入口：保险箱内「＋」→「新建便签」。
- 内容走**同一条加密管线**（CVF1，AES-256-GCM + 每文件 DEK），落在 `filesDir` 私有目录，
  和照片/视频平级，不落任何系统记事本、不写 MediaStore、不写 SharedPreferences 明文。
- 标题取正文第一行（≤40 字），标题本身也**加密旁挂**在 `<id>.n.c`，索引明文 JSON 里只有 id/时间/kind。
- 便签编辑器同样是 `SecureActivity`（`FLAG_SECURE`），截屏/录屏/最近任务预览都是黑的。
- **必须知道的风险**：便签正文用系统输入法打字，第三方输入法能看到你敲的字（它有自己的剪贴板与云联想）。
  这是输入法的权限，不是本 App 能拦的。真要记密码，建议只用数字键盘能输入的字符，或者别用云输入法。

### 2. 任意文件导入（文件管理器 / QQ / 浏览器 / 网盘）

- 「＋」→「从文件导入」，走 `OpenMultipleDocuments` + `*/*`，所以任何能"分享/打开方式"的 App 都能当来源。
- `PhotoImporter.stage()` 按 mime 分流：`video/*` → 视频管线；`image/*` → 图片管线；
  其余（`audio/*`、`application/pdf`、`text/plain`、`application/octet-stream`…）→ **通用管线**：
  流式加密 + `DigestInputStream` 边写边算 SHA-256 + 写完回读校验，全程不把整个文件读进内存。
- 通用文件不解码、不重编码，字节原样封进 CVF1；原始文件名（`OpenableColumns.DISPLAY_NAME`）
  经 `NameStore` 加密旁挂，列表里显示名字而不是 `文件`。
- 这类文件导入**不删原文件**（它可能在你电脑同步目录、下载目录里，删了是你的损失）。
  只有从相册导入的图片/视频才走"删原图 + 清 MediaStore"那条链路。

### 3. 分类

筛选从 4 项扩到 9 项：全部 / 图片 / 视频 / 音频 / 文件 / 便签 / 今天 / 本周 / 本月。
`Filter.accept(entry)` 直接按 `VaultEntry.kind` 判定，不再靠 mime 字符串猜。

### 4. 双指缩放改列数

- `ScaleGestureDetector` 挂在 `RecyclerView` 上：放大（factor > 1.12）列数 −1，缩小（< 0.89）列数 +1，范围 2–6 列。
- 用 `GridLayoutManager.setSpanSizeLookup` 让日期分组标题整行铺满，不会出现"标题只占一格"。

### 5. 视频黑屏（真 bug，已修）

两个原因叠在一起：

1. **`setVideoPath()` 在 `setOnPreparedListener()` 之前调用**。小视频 prepare 可能在监听挂上之前就完成，
   `onPrepared` 永远不回调 → 画面纯黑、不报错、进度条一直转。现在一律**先挂监听再 setVideoPath**，
   并补 `setOnErrorListener` 把 `what/extra` 显示出来（`vault_video_failed_code`）。
2. **`MediaMuxer` 重封装丢旋转角**。竖屏视频 remux 成 mp4 后 `rotation` 元数据丢失，播放器按横屏渲染 → 黑边/黑屏。
   现在 remux 时读 `METADATA_KEY_VIDEO_ROTATION` 并 `muxer.setOrientationHint(r)`。

### 6. 音频播放 + 用其他应用打开

- 音频：解密到 `cacheDir/open/` 临时文件，`MediaPlayer` 播放，退出页面 `releaseAudio()` 并删除临时文件。
- 其它文件：「用其他应用打开」→ `FileProvider`（`${applicationId}.fileprovider`，只开放 `cache-path open/`）
  发 `ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION`。临时明文在 `VaultActivity.onCreate` 里 `OpenCache.purge()`。

### 7. 指纹：不是没做，是入口太隐蔽

上一版把入口做成**在计算器界面长按「=」**，且刻意不给任何视觉提示（否则计算器上出现指纹图标就等于自曝）。
结果就是"开了也用不上"。这一版开启成功后会弹一次说明，明确告诉你：**长按「=」约 1 秒**。

代码上顺手确认了两件事：`VaultSession.unlock()` 存的是 `key.copyOf()`（所以调用方 `key.fill(0)` 不会把会话密钥抹掉）；
`CalcKeypadView` 的长按判定在 `ACTION_UP` 里按 `LONG_PRESS_MS` 算，不依赖 `View.setOnLongClickListener`。

### 8. 关于"伪装（数据损坏）"这个功能

保留，理由写在下面的对话里，不占 README 篇幅：它防的不是截屏，是**旁边的人**和**临时借手机的人**。

## v1.0.3 修复：导入成功了却被回滚（"原图仍在相册，请手动删除"）

这一版改的是**逻辑**，不是解码。

### 错在哪

v1.0.2 及以前，导入是"原图删掉才算导入成功"：

```
stage（加密+校验） → 删原图 → 删掉了？commit : rollback
```

于是"系统不让我删原图"（Android 11+ 需要用户确认、云相册/其他 App 的 uri 根本删不掉）
会被当成"导入失败"，密文被撤销 —— 用户看到的是"导入失败，原图仍在相册，请手动删除"。

这个提示是有毒的：用户照做去相册删掉原图，照片就真的没了（保险箱里已经被回滚）。
**删原图是收尾，不是入场券。**

### 现在

```
stage（加密+校验） → 全部 commit → 尽力删原图 → 删不掉的如实上报
```

- 只要密文写进去且回读校验通过，就一定留在保险箱里；
- 删原图失败只影响"相册里还留着一份明文"，不影响导入结果；
- 弹框明说"照片已经加密存进保险箱了，不用再导一次"，并提供**重试自动删除**按钮；
- 状态栏文案改成 `已导入 3 张；3 张相册原图没能自动删除`，不再是"导入失败"。

### 顺手修掉删不掉的根因

`MediaStore.createDeleteRequest()` 只吃**真 MediaStore uri**。之前只有 Photo Picker 的 uri
做了转换，Android 12 及以下（或没有 picker 的 ROM）走 `ACTION_OPEN_DOCUMENT` 兜底时拿到的是
`content://com.android.providers.media.documents/document/image%3A123`，
直接喂进去会抛 `IllegalArgumentException`，被 `runCatching` 吞掉 → 静默一张都没删。

现在 `MediaUriResolver` 三路归一：
1. 已经是 `content://media/external/images/media/123` → 直接用；
2. API 29+ 调 `MediaStore.getMediaUri()`（picker uri / documents uri 都能换）；
3. 手工解析 documents id（`image:1234`）拼 MediaStore uri；
4. 都不行 → 逐条直接 `ContentResolver.delete()` 兜底，遇 `RecoverableSecurityException` 走授权框。

## v1.0.2 修复：仍然"解码失败" + 外观切不动

v1.0.1 的三条加固没打到真凶，这一版换了思路。

### 1. 解码失败：干脆不解码了

老实现是"解码 → 重编码"来抹元数据，只要解码器不认就必挂。真机上挂的原因可能是 HEIF/AVIF、
厂商私有编码、10bit HDR，也可能是 provider 的流只能开一次（老代码为了"先量尺寸再解码"开了两次流，
第二次直接拿到 null 或空流 —— 这在国产相册/云相册上很常见）。

这一版改成 **路线 A 优先：按容器字节级删元数据段，完全不解码**：

| 格式 | 删掉什么 | 保留什么 |
|---|---|---|
| JPEG | APP1（EXIF/XMP）、APP13（IPTC）、COM | 所有图像数据、APP2（ICC 色彩配置，删了会偏色） |
| PNG | `tEXt` `zTXt` `iTXt` `eXIf` `tIME` | 其余全部 chunk，CRC 原样搬运不用重算 |
| WebP | `EXIF`、`XMP ` 块 | 图像数据，并重算 RIFF 长度 |

纯字节操作：画质零损失、不吃内存、不解码就不会有"解码失败"。GPS、设备型号、拍摄时间、
内嵌缩略图都在这几段里，删段即等于删干净。

只有容器不认识（HEIF/AVIF）才走路线 B：API 28+ 用 `ImageDecoder`（支持 HEIF/AVIF），
再退回 `BitmapFactory` 逐级降采样（最多 1/16）重编码成 JPEG。

另外：
- 整张只 `openInputStream` **一次**，读进内存后再做所有事，不再二次开流；
- `openInputStream` 失败会退到 `openAssetFileDescriptor`；
- 单张上限 128MB，超了直接报"文件过大"而不是把内存吃光。

### 2. 外观切不动：`ComponentName` 的前导点

`IconDisguise` 里写的是 `ComponentName(context.packageName, ".alias.Calculator")`。
`ComponentName(String, String)` 这个构造函数**不会**帮你展开开头的点（只有
`ComponentName.createRelative()` 才会），于是拿到的组件名根本不存在：
`setComponentEnabledSetting` 要么抛 `IllegalArgumentException`、要么静默无效，
`isEnabled()` 也永远返回 false —— 表现就是"点了没反应，对话框里还永远勾着计算器"。

修法：拼成全限定名 `ComponentName(pkg, pkg + ".alias.Calculator")`；
`apply()` 之后回读 `getComponentEnabledSetting` 确认真的生效才返回成功；
`current()` 把 `DEFAULT` 状态按 manifest 声明处理（只有明确 `DISABLED` 才算关）。
切换成功会弹一句"已切换为「XX」，桌面图标可能要几秒后才刷新"。

> 已知限制照旧：图标刷新依赖桌面实现，个别桌面要等几秒甚至重启；已经拖到桌面/文件夹的
> 旧快捷方式可能保留旧图标，删掉重拖即可。

### 3. 失败原因带上第一手异常

状态栏现在会带具体异常，例如
`导入失败：解码失败 1 张（IOException: cannot open source），原图未删除`。
再出问题，截个图就能定位到具体哪一步。

## 在 GitHub 上出包（不用本地装 Android SDK）

仓库里已经放好 `.github/workflows/build.yml`：push 到 `main`/`master`，或手动 `Run workflow`，
Actions 会跑单测 + `assembleDebug`，然后在这次 run 的 **Artifacts** 里给你
`CalcVault-debug-apk.zip`，解开就是能装的 APK。

要出**签名 release 包**：在仓库 Settings → Secrets and variables → Actions 里加四个 secret
（`KEYSTORE_BASE64` = `base64 -w0 your.jks`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`），
再把 workflow 里 `release-apk` 那个 job 的 `if: false` 删掉。

> 仓库里**没有**提交 `gradlew` / `gradle-wrapper.jar`：那是二进制，也没必要。CI 用
> `gradle/actions/setup-gradle` 指定 Gradle 8.9；本地用 Android Studio 打开项目，它会自动生成 wrapper。
> 命令行的话装个 Gradle 8.9，`gradle wrapper` 一条命令就有了。

> 仓库里也**没有** `signing/calcvault-release.jks` 和 `keystore.properties`（`.gitignore` 已挡住）——
> 那是我的签名私钥，不该出现在任何仓库里。你要发版就自己 `keytool -genkeypair` 生成一份。

## Photo Picker 的一个致命坑（已修，但值得单独记）

Photo Picker 返回的 uri 长这样：

```
content://media/picker/0/com.android.providers.media.photopicker/media/1000000033
```

它的 authority 也是 `media`，看起来像 MediaStore，但**不是**。直接喂给
`MediaStore.createDeleteRequest()` 会抛异常 —— 结果是"照片进了保险箱，相册里那张还在"，
也就是最危险的假安全：用户以为删了。

正确做法（`data/MediaUriResolver.kt`）：

- Android 13+：`MediaStore.getMediaUri(context, pickerUri)` 换成真正的
  `content://media/external/images/media/<id>`，再走删除流程；
- Android 12 及以下：换不出来，只能"直接试删 + 删完回查"，查不到就**如实**判定为未删除，
  回滚密文，并告诉用户"原图还在相册"。

配套改了一处更要命的逻辑：原来的导入流程是"全有或全无"（删除失败就整批回滚）。
如果 5 张里删掉 3 张、失败 2 张，整批回滚会把那 3 张已经删掉原图的密文也撤掉 ——
**照片彻底消失**。现在改成逐张判定：

```
原图确认消失 → commit（密文留下）
原图还在     → rollback（撤掉密文，照片仍在原处）
```

不变量从"全有或全无"改成"**每张照片要么在原处、要么在保险箱，绝不允许两边都没有**"。
代价是可能出现"部分导入"，但用户不会丢东西，UI 会明确告诉他有几张没进来。

## 验证记录（实际执行，非声明）

| 项目 | 命令 | 结果 |
|---|---|---|
| 编译 | `gradle :app:assembleDebug` | BUILD SUCCESSFUL，产出 4.0MB APK |
| 单元测试 | `gradle :app:testDebugUnitTest` | 18 个用例全过（含 `0.1+0.2=0.3`、`1234=1234`、除零、括号不配对） |
| 加密容器 | `python3 tools/verify_format.py` | 16 项攻击用例全部拦截 |
| 编译期拦截 | 编译日志 | 首轮 4 个真实编译错误（类型不匹配 / `orEmpty` 用在 CharSequence / 非 inline lambda 里 `return`），已全部修掉 |
| release 打包 | `gradle :app:assembleRelease -x lintVitalRelease` | BUILD SUCCESSFUL，R8 关掉 full mode 后 1~2 分钟（1 核机器） |
| 签名 | `apksigner verify` | 通过，证书 SHA-256 `F3:85:38:0F…2A:4E` |
| 权限 | `aapt2 dump permissions` | 只有 `WRITE_EXTERNAL_STORAGE(maxSdkVersion=28)` + `USE_BIOMETRIC`，**无 INTERNET** |
| 日志抹除 | `dexdump -d classes.dex \| grep -c "Landroid/util/Log;->"` | 自研代码 0 处（详见下方说明） |
| 图标伪装 | `aapt2 dump xmltree` | 4 个 alias 中仅 `alias.Calculator` 的 `enabled=true` |
| 交付链接 | `curl -sI` | 200 / `application/vnd.android.package-archive` / `Content-Length=813755` / `PK..` 头正确 |

真机验收要点（这几条必须你自己点一遍，我无法代跑）：

1. 桌面只有一个图标；长按 `添加` 换外观后仍然只有一个；
2. 输入主密码 `=` → 真空间；输入副密码 `=` → 假空间；输错 → 就是一次普通计算；
3. 导入时系统弹"允许删除" → 允许后**回到相册确认原图真的没了**（这是唯一能验证 picker uri 修复的步骤）；
3.1 导入一个视频 → 缩略图有播放角标、点开能播、播完退出后 `Android/data/…/cache/play/` 里没有残留文件；
4. 导入后立刻杀进程重进，照片还在（说明 commit 落盘了）；
4.1 长按标题 → 开指纹 → 杀掉进程 → 长按 `=` 能直接进；去系统设置加一枚新指纹 → 再长按 `=` 应回到"只能输密码"（密钥已作废）；
4.2 长按标题 → 开伪装模式 → 列表变成"数据已损坏"、按钮全消失 → 长按屏幕中央能关掉；
5. 多任务列表里看不到保险箱界面（`excludeFromRecents` + FLAG_SECURE 双保险）；
6. 截屏/录屏保险箱界面 → 应该是黑的；
7. 改密码后，旧密码打不开、新密码能打开，照片不用重新加密也还在；
8. 导出后相册里出现新图，且**文件名是时间戳**（不含原文件名）。

## release 包的三条实测结论（不是"应该没问题"）

用 `aapt2` + `dexdump` 直接扒 APK 验的：

| 检查项 | 命令 | 结果 |
|---|---|---|
| 有没有联网权限 | `aapt2 dump permissions app-release-unsigned.apk` | 只有 `WRITE_EXTERNAL_STORAGE(maxSdkVersion=28)` + androidx 自带的签名级权限，**没有 INTERNET** |
| 桌面图标 | `aapt2 dump xmltree --file AndroidManifest.xml` | 4 个 alias 都在，只有 `alias.Calculator` 是 `enabled=true`，其余 `false` |
| 日志是否被抹掉 | `dexdump -d classes.dex \| grep "Log;.d:"` | **自研代码 0 处**；`LogX` 类本身被 R8 内联没了，字符串表里搜不到 TAG `Sys` |

> **关于残留的第三方日志**：把 `Log.i` 也算进去，dex 里还有 103 处，全部落在混淆后的
> androidx 类（`O.*`）里，就近字符串是 `FragmentManager` / `ViewCompat`——是 support 库自己打的
> 内部告警，不含任何文件名、路径、密钥或用户数据；它们被 androidx 的 consumer keep 规则钉住，
> `-assumenosideeffects` 删不掉。要连这些也清掉只能上 R8 full mode，代价是构建时间和偶发的
> 优化期失败，我判断不值得。**判定标准是"自研代码零日志"，这一条已实测为 0。**

> 注：`aapt2 dump badging` 不会把 `activity-alias` 报成 `launchable-activity`，看到"没有启动 Activity"
> 是工具限制，不是真没图标 —— 以 `xmltree` 里 alias 的 `enabled=true` 为准。

## 签名（重要，别把 keystore 弄丢）

```
signing/calcvault-release.jks     ← 签名密钥，丢了就再也无法覆盖升级
keystore.properties               ← 密码，已被 .gitignore 忽略
    storePassword = <你的 keystore 口令>
    keyAlias      = calcvault
    keyPassword   = <你的 key 口令>
```

> 口令不写在这里，也不进任何仓库。原始值在本机 `keystore.properties` 里（该文件被 `.gitignore` 忽略，
> 本次交付的源码包里也不含 `signing/` 与 `keystore.properties`）。

`app/build.gradle.kts` 里的逻辑：`keystore.properties` 存在就用它签 release，
不存在就退回"未签名"，不会让别人的构建直接失败。想换成自己的密钥，改这两处即可。

**换一把自己的密钥（推荐）**：

```bash
keytool -genkeypair -v -keystore signing/calcvault-release.jks \
  -alias calcvault -keyalg RSA -keysize 4096 -validity 10000
```
然后把口令写进 `keystore.properties`（格式见上）。已在手机上装过我给的 APK 的话，
换密钥会导致签名不一致、必须卸载重装——旧 APK 只是给你试用的，不受影响。

## 为什么目录里没有 APK

这台构建机的项目目录挂的是网络盘，**写入的二进制会被填成 0**（795KB 的 APK 拷进去，
`md5sum` 就变了、`unzip -t` 报 EOCD 损坏；64KB 的小文件没事，说明是大文件的问题）。
所以 APK 走文件上传通道单独发，源码留在目录里。你本地 `gradle assembleRelease` 不会遇到这个。

---

## v1.0.7（versionCode 8）— 修复 1.0.6 弹窗内容全空白

1.0.6 把"圆角"做在了主题上：`AppDialog` 里替换了 `android:windowBackground`（九宫格换成纯 shape）、
又加了 `windowMinWidthMajor/Minor=88%`、`windowTitleStyle`、`buttonBar*ButtonStyle`。
结果是弹窗的壳变成了白色圆角块，里面的标题、正文、列表项、按钮全部不见。

根因在 AppCompat 的 `AlertController`：它是按"主题里的 windowBackground 就是它自己那张带 inset 的九宫格"
这个前提来测量内容区的。把背景换成一张没有 inset、没有固有尺寸的 shape 之后，
内容区的测量基准没了，`setContentView` 进去的 `abc_alert_dialog_material` 被算成 0 高。

修复方式——**换皮不改骨架**：

- `AppDialog` 只保留 `colorAccent` 和 `backgroundDimAmount` 两项，其余全部删除，
  `AlertController` 拿到的仍是它预期的默认值。
- 圆角与宽度改到 `show()` 之后做（`ui/base/Dialogs.kt`）：
  `window.setBackgroundDrawableResource(transparent)` + `decorView.setBackgroundResource(bg_dialog)` + `setLayout(88%, WRAP_CONTENT)`。
  只换背景绘制，不参与任何测量。
- 10 处 `AlertDialog` 全部走 `Dialogs.round()`，一处不漏。

顺带修掉两个同类隐患：

- `dialog_about` / `dialog_sponsor` 的根原来是 `ScrollView`，而 AlertDialog 的 custom panel 本身就是
  一个 `ScrollView`，两层嵌套会让内层在 `wrap_content` 下拿到 0 高度。改成 `LinearLayout`，
  滚动交给外层 panel。
- `Theme.Vault` 上的 `android:textColorPrimary` 会一路继承到深色的 `Theme.Vault.Dark`，
  导致保险箱里没显式设色的文字变成"黑底黑字"。现在 `Theme.Vault` 不再设这个属性，
  `Theme.Vault.Dark` 显式设成 `@color/vault_text`。

验证：`aapt2 dump resources` 确认 `style/AppDialog` 只剩 `parent=Theme.AppCompat.Dialog.Alert` 与两个 item；
`layout/dialog_about`、`layout/dialog_sponsor`、`layout/activity_vault`、`layout/activity_viewer` 均在包内；
权限仍无 INTERNET；label 仍为「加密保险箱」。

---

## v1.0.8（versionCode 9）— 弹窗改为自绘，彻底摆脱主题

1.0.7 把主题恢复成默认后，弹窗依旧是"白底白字、看起来全空"，只有右下角按钮可见。
这说明根因不是某一条属性写错，而是**整条主题链路**：系统处于深色模式时，
`Theme.AppCompat.Dialog.Alert` 链上以 `?android:textColorPrimary` 解析出来的文字颜色是白色，
而窗口背景又是我给的白色 shape —— 白底白字，标题和列表项全看不见，
按钮因为用的是 `colorAccent`（蓝色）所以还露着。

结论：不再在 AlertDialog 上打补丁。

新增 `ui/base/SimpleDialog.kt` + `layout/dialog_sheet.xml` / `item_sheet.xml` / `item_sheet_choice.xml`：

- 用 `Dialog` + 自己 inflate 的布局，**完全不走 AlertController**。
- 布局里每个 TextView 的 `android:textColor` 都写死成具体色值（`#17171C` / `#4A4A54` / `#6E6E78` / `#3A7AFE`），
  不引用任何主题属性，所以系统深浅色、DayNight、OEM 换皮都影响不到它。
- `AppDialog` 主题只保留窗口层设置（透明背景、floating、无标题、dim 0.55），
  parent 从 `Theme.AppCompat.Dialog.Alert` 换成 `Theme.AppCompat.Dialog`。
- 宽度 88%、圆角 22dp 由 `bg_dialog` 提供；内容超高时把 ScrollView 压到屏幕 80% 并允许滚动。

10 处弹窗全部迁移：计算器「?」菜单、软件介绍、赞助、添加内容、分类筛选（单选打勾）、
删除确认、更多菜单、指纹说明、原图清理提示、皮肤选择。

验证方式（这次不是只看编译）：`aapt2 dump xmltree` 反查打包后的 `res/Oy.xml`，
确认标题 `#ff17171c`、正文 `#ff4a4a54`、按钮 `#ff6e6e78`/`#ff3a7afe` 都是硬编码色值，没有任何 `?attr` 引用。

---

## v1.0.9（versionCode 10）— 修复"AI 生成的视频黑屏"

现象：同样是 mp4，豆包生成的视频导入后黑屏有声，从别处找来的视频正常。

根因不在编码，在 **moov 的位置**：

- 手机相机、录屏、大多数下载站的视频是 `ftyp + mdat + moov`（moov 在尾部），
  剪辑/流式/AI 工具导出的视频通常是 **faststart**：`ftyp + moov + mdat`（moov 在前）。
- 1.0.5 ~ 1.0.8 的 sanitizer 是"把 udta 里的隐私 box 删掉"，删完 moov 变短了。
- moov 在尾部时无所谓；moov 在前时，后面 mdat 整体前移 N 字节，
  而 moov 里 `stco`/`co64` 记的是每个 chunk 的**绝对偏移** —— 全部失效。
  解码器读到错误的位置：音频勉强出得来，视频轨直接黑屏。

修复：`Mp4Sanitizer` 改成**原地覆盖**——不删、不缩，只把隐私 box 的 payload 填 0。
文件长度、box 结构、每个字节的偏移完全不变，`stco` 永远有效；
GPS / 设备型号 / 软件名 / XMP 已被 0 覆盖，恢复不了。安全收益一样，兼容性从"看运气"变成恒定。

附带两处：

- `ViewerActivity` 去掉 `TextureView.setTransform`。MediaPlayer 的 `SCALE_TO_FIT`
  已经把画面按比例放进 View 并留黑边，再套一层矩阵是双重缩放，横屏视频会被压成一条细缝。
- 加画面看门狗：prepare 后 3.5 秒没收到 `MEDIA_INFO_VIDEO_RENDERING_START`
  就认定"解码器初始化成功但不出帧"（HEVC 10bit / AV1 / Dolby Vision 常见），
  直接给"用其他应用打开"，不再让用户对着一块黑屏等。

新增 `Mp4SanitizerTest`（3 个用例，JVM 单测）：

- `fastStart_keepsLengthAndOffsets`：构造 faststart mp4，断言输出与输入**逐字节同长度**、
  `mdat` 起始偏移相同、`mdat` 内容完全相同、`©xyz` payload 全 0、`mvhd` 原样保留。
- `nonFastStart_alsoKeepsLength`：moov 在尾部的结构同样长度不变。
- `garbage_returnsFalse`：非 ISO-BMFF 返回 false，由调用方回退原文件。

**注意**：1.0.8 及更早导入的黑屏视频，文件本身已经被写坏了，重新导入原视频才能修好。

---

## v1.0.10（versionCode 11）— 修"随机打不开"和"强行铺满"

1.0.9 上线后用户反馈：几十个视频导入，有些能播有些不能，看起来像随机；
同是 AVC 也一半一半；稍长一点的就播不了；画面还被拉伸铺满、比例变形。

三处独立的问题，都不是"认来源/认编码"：

### 1. 画面看门狗误杀（"直接提示打不开"的主因）

1.0.9 加的 `renderWatch`：prepare 后 3.5 秒没收到 `MEDIA_INFO_VIDEO_RENDERING_START`
就判定失败。问题是这个回调**本来就不是所有设备、所有编码都会发**——软解不发、
部分 OEM 硬解不发、`TextureView` 路径下也有不发的情况。于是：

- 能播的视频，因为没收到那条 info，被看门狗在 3.5 秒时掐掉 → 提示"打不开"；
- 稍长的视频首帧渲染慢，更容易超过 3.5 秒 → 用户感觉"长的都不行"；
- 是否收到 info 取决于编码器和机型 → 用户感觉"像随机、像认 AI"。

处理：**删掉看门狗**。播不播得出来只认 `MediaPlayer.onError`，不再自己猜。

### 2. `moov/udta/meta` 被整块清零（"AI 视频打不开"的次因）

`meta` 是 FullBox：前 4 字节 version/flags，后面才是子 box。旧实现把它当普通隐私 box，
整个 payload 填 0，连子 box 的 size 头一起抹掉，`moov` 里留下一段结构非法的数据。
iPhone 拍摄和豆包/即梦这类 AI 工具导出的文件基本都带 `moov/udta/meta/ilst`，
严格的解码器解析到这里会直接放弃整个文件。

处理：

- `meta` 不再整块清零，改为**递归进去清子 box**（跳过 4 字节 FullBox 头）；
- `ilst` 的每一项保留 `size` 头，只把 body（序号 + data 值）覆盖成 0，
  标题/作者/地点清空，结构仍然合法；
- `scrub` 补上 64 位 `largesize` box 支持（旧代码遇到 `size == 1` 直接 return，
  后面的隐私 box 全部漏清）；
- 顶层 `moov` 是 largesize 时同样读进内存 scrub。

### 3. 画面被拉伸铺满

`MediaPlayer.setVideoScalingMode` 作用在 Surface 的 `ANativeWindow` crop 上，
**`TextureView` 不响应**。1.0.9 删掉 `setTransform` 之后，纹理就被硬拉伸到整个 View：
竖屏手机放 16:9 视频，人被拉成竹竿。

处理：比例只在 `TextureView` 这一层用 `Matrix` 算（`applyAspect`），
并且不再叠加 `setVideoScalingMode`，避免双重缩放。
控制条新增「适应 / 铺满」按钮，默认**适应**（完整显示、留黑边），
想看满屏再点一下，绝不擅自裁画面。

### 4. "用其他应用打开"找不到播放器

`Intent` 的 type 之前直接用嗅探出来的 `e.mime`，个别文件跟真实编码对不上，
系统匹配不到 Activity 就报"没有应用可打开"。改成视频统一交 `video/*`，让系统自己嗅探。

### 验证

`Mp4SanitizerTest` 扩到 5 个用例，全部 PASSED：

- `fastStart_keepsLengthAndOffsets`（保留）
- `nonFastStart_alsoKeepsLength`（保留）
- `metaIlst_keepsStructureAndClearsValues`（新增）：构造 `moov/udta/meta/ilst/©nam`，
  断言文件长度不变、`meta` 的 size 头仍在、`ilst` 条目 body 全 0、同级 GPS 也被清零。
- `largeSizeBox_doesNotAbortScrub`（新增）：`largesize` box 之后的 GPS 仍被清零。
- `garbage_returnsFalse`（保留）

`CvFileTest` 8 项、`CalcEngineTest` 6 项同样全绿。

**注意**：1.0.9 及更早导入的视频，如果当时被 sanitizer 写坏了，需要重新导入原视频。

---

## v1.0.11（versionCode 12）— 回退到"最小侵入"，只保能播

1.0.10 上线后反馈：原本能看的视频反倒黑屏了，适配比之前更少。

复盘：1.0.9 把 `meta` 整块清零，1.0.10 又改成递归进 `meta`/`ilst` 逐项清值。
两次都在动 `moov` 里结构最复杂的那一块。`meta` 是 FullBox，里面套 `hdlr`、`ilst`、
每个 item 又套 `data`，任何一处改动都可能让解码器放弃整个文件 —— 而它里面装的
只是标题、作者这类 iTunes 元数据，隐私价值远低于"视频能播"。

现在的策略是**最小侵入**：

- 只处理 `moov/udta` 的**直接子 box**，命中 `©xyz`/`©mak`/`©mod`/`©swr`/`©day`/
  `©cmt`/`©too`/`loci`/`XMP_` 就把 payload 填 0；
- `trak`/`mdia`/`stbl` 一律不进（那里根本没有隐私字段，递归只是徒增风险）；
- `meta`/`ilst` 一律不碰，逐字节原样保留；
- 改成 **`RandomAccessFile` 原地覆写**，不再产生第二份文件，"写出半截"的风险归零；
- 长度、mdat 偏移、mvhd、meta 全部不变。

顺带修了画面比例：

- `applyAspect` 改到 `view.post {}` 里执行（`onPrepared` 时 TextureView 宽高可能还是 0）；
- 加了比例保护：算出来的缩放比小于 0.05 或大于 20 就干脆不设矩阵 ——
  宁可拉伸，也不能因为一个错误的矩阵把画面缩到看不见（那是"有声音、有进度、纯黑"
  的另一种成因）。

`Mp4SanitizerTest` 4 个用例全 PASSED：

- `fastStart_keepsLengthAndOffsets`：长度、mdat 偏移、mdat 内容、mvhd 全部不变，GPS 清零
- `nonFastStart_alsoKeepsLength`
- `metaInsideUdta_isUntouched`：`meta` 整段逐字节原样，同级 GPS 仍被清
- `garbage_returnsFalse`

**1.0.10 及更早导入的视频已被写坏，必须重新导入原视频。**

---

## v1.0.12（versionCode 13）— 防截屏开关

`FLAG_SECURE` 默认一直开着，导致出问题时没法截图描述。加一个开关：

- 位置：保险箱「更多」→「允许截屏（排障用）」
- 打开前弹风险确认：关闭后保险箱内所有界面都能被截屏、录屏，
  最近任务缩略图也会显示内容，建议只在排障时临时开，反馈完立刻恢复
- 关回去不需要确认，立即生效
- 切换是即时的：`window.clearFlags(FLAG_SECURE)` 立刻生效，不用重建 Activity；
  `SecureActivity` 在 `onCreate`/`onResume`/`onPause` 三处都按开关重新落一次，
  防止个别 ROM 重建 surface 后状态丢失
- 状态存在 `SpacePrefs`（键名 `s`，和其他开关一样单字母，文件管理器看不出含义）

**边界**：密码键盘（`PinPadDialog` / `ChangePinDialog`）不跟随这个开关，
永远自带 `FLAG_SECURE` —— 截密码键盘没有任何排障价值，只有泄露价值。
计算器外壳本来就不继承 `SecureActivity`，不受影响。

默认值 `false` = 防截屏，和之前行为一致；用户不动这个开关，安全性没有任何变化。

## v1.0.13（versionCode 14）— 手势、比例、列表形态

### 视频画面
- **比例基准改成原始比例**，删掉"适应/铺满"按钮。用户要的是"原始什么样就什么样，
  想铺满自己用两根手指放大"，按钮那套是死的。
- **横屏时画面被压成底部一条**：根因是旋转屏幕后 view 尺寸变了，但 `TextureView`
  上的 `setTransform` 矩阵还是竖屏时算的。修复在 `ZoomTextureView.onSizeChanged`
  里按新尺寸重算，旋转/分屏/切多窗口都覆盖到。
- **控制条分层**：原来 `videoCtl` 和 `bar` 各挂一段黑色渐变，铺满模式下能看到两条
  硬边黑带，像画面被切开。改成底部一整块渐变（`bg_bottom_fade`），内部控件自己透明。
- **点屏幕进度条不消失**：`toggleBar()` 只切了 `bar`（导出/移除），没切 `videoCtl`
  （播放/进度），所以进度条一旦出现就再也不消失。现在整块 `bottomPanel` 一起切。
- 播放中 3.5 秒自动收起；暂停时不收起（否则找不到进度条）；拖动进度条期间不收起。

### 手势
- 图片、视频都支持**双指旋转 90° 步进**：两指夹角累计过 55° 翻一次，顺时针加、
  逆时针减，四个方向循环。不做连续跟随旋转 —— 那会让画面歪着停在任意角度。
- 旋转后按"宽高互换"重新算 fit 基准，否则 90° 后画面有一半在屏幕外。
- 缩放/拖动保留：双指缩放以焦点为锚，单指拖动只在放大后生效。

### 列表
- **双指缩放恢复**：改用 `addOnItemTouchListener`。原来的 `setOnTouchListener` 只在
  RecyclerView 自己消费事件时才触发，手指落在格子上会被 item 的点击吃掉，缩放直接失效。
- 每次 `onScale` 的 `scaleFactor` 都接近 1，改成**累积**到 1.22 倍才换一档。
- 列数范围 3~10（原 2~6）。
- 格子高度按"可用宽度 ÷ 列数"算正方形，不再固定 120dp（10 列时那会变成竖长条）。

### 便签 / 音频 / 文档
- 改成**整行细长条**（64dp 高，左符号右名字），不再塞进正方形格子里。
  靠 `SpanSizeLookup` 让它们占满整行，图片视频仍占 1 格。

### 音频
- 加进度条 + 时间 + 可拖动 seek。之前只有播放/暂停按钮，没有进度。

### 其它
- `ViewerActivity` 的 `configChanges` 补上 `smallestScreenSize|screenLayout`，
  横屏/分屏不重建 Activity（重建会重新解密整段视频）。

## v1.0.14（versionCode 15）— 看图/看视频的手感重做

这一版没有新功能，全部是"用起来别扭"的地方。用户给的六条反馈逐条对应如下。

### 一、点开图片位置乱跑（左上全黑、图片贴在右下角）

根因在 `ZoomImageView.applyMatrix()` 的矩阵合成顺序。`Matrix.postScale` 和
`postRotate` 都是**绕当前原点（图片左上角）**变换，不是绕图片中心。原来的写法是：

```
postScale(k) -> postRotate(angle) -> postTranslate(cx, cy)
```

`cx, cy` 是视图中心，这一步把**图片左上角**搬到视图中心，整张图就落到了右下角，
左上大片黑。正确顺序要先平移到原点：

```
postTranslate(-dw/2, -dh/2)   // 图片中心 -> 原点
postScale(k, k)               // 绕原点缩放
postRotate(angle)             // 绕原点旋转
postTranslate(cx, cy)         // 原点 -> 视图中心 + 用户平移
```

顺带把"任意角度下的轴对齐包围盒"用上：

```
boxW = dw*|cosθ| + dh*|sinθ|
boxH = dw*|sinθ| + dh*|cosθ|
```

0° 退化成 (dw, dh)，90° 正好互换，中间角度连续 —— 旋转动画的每一帧都按真实外框
算 fit，不会中途跳尺寸。

### 二、"放大、转方向、伸缩都很僵硬，不流畅"

原来每一步都是**瞬时跳变**：手指一过阈值，`userScale` 直接从 A 跳到 B。现在：

- **缩放**：`ScaleGestureDetector` 的单帧 `scaleFactor` 都接近 1，改成逐帧累积到
  `userScale`，跟手；松手后不再有任何"补正"动作。
- **旋转**：累计过 55° 触发一次 90° 步进，用 `ValueAnimator` 240ms 插值，
  `DecelerateInterpolator` 缓出。**旋转不复位缩放**（原来的 `rotateBy` 顺手把
  `userScale` 清回 1，等于每次转方向都在偷偷缩小一次）。
- **双击**：220ms 焦点锚定动画，放大到 2.5x，再双击回 1x。
- **惯性滑行**：放大后单指甩一下，`VelocityTracker` 取松手速度，
  `ValueAnimator` 340ms 缓出滑行（位移 = 速度 × 0.18s），每帧走同一套边界钳制，
  撞到边缘自然停住。捏合/旋转手势松手不触发惯性（`wasMulti` 标志）。

### 三、网格捏合改列数时"直接闪一下"

两处叠加：

1. `notifyDataSetChanged()` 全量重绑，`bindCell` 里先清空 ImageView 再异步重载，
   每次改列数整屏缩略图闪白。修法是 `Holder.boundId`：同一条目重新 bind 时
   如果图已经在位就跳过重载。
2. 动画时机选错。原来用 `binding.list.post {}`，它排在下一帧遍历**之前**执行，
   那时 child 还是旧尺寸，`if (child.layoutParams.height != newSize) continue`
   把整段动画全部跳过 —— 动画等于没做。`onLayoutChange` 也不可靠（列表自身
   边界没变时不回调）。改用 `ViewTreeObserver.OnGlobalLayoutListener`，在整棵树
   布局完成之后才动手，200ms `scale` 从旧比例回到 1。

同时捏合灵敏度从 1.22 倍调成 **1.12 倍**换一档，原来要捏很大幅度才动一格。

### 四、视频暂停后不能缩放

`TextureView.setTransform()` 靠**新帧驱动重绘**：播放时每秒几十帧所以生效，
一暂停就没有新帧，矩阵变了画面不动 —— 表现就是"手势失灵"。

改成用 **View 属性**（`scaleX/scaleY/rotation/translationX/translationY/pivotX/pivotY`）
做变换。这是渲染管线直接合成的属性，跟有没有新帧无关，暂停、播完、缓冲中都能动。

### 五、放大时焦点不跟手，"想放大脸，结果跳到胳膊"

这条和第一条是同一个病根：图片实际位置和代码假设的中心差了半个屏幕，
焦点锚定公式 `dx' = dx + (F - C - dx)(1 - k)` 里的 `C`（视图中心）是错的，
算出来的位移自然把画面甩到别处。居中修好之后公式才成立，手指按住哪里就放大哪里。

另外补了 `reset()` 清 fling 动画，避免上一次惯性还没停就叠上新的缩放。

### 六、视频的黑边区域手势失效

画面要按原始比例 contain，就必须把 TextureView 在某个轴上缩小，而**缩小后的 View
触摸命中区也跟着缩小** —— 黑边上的点按、捏合全部丢事件。

改成外面包一层 `videoStage`（全屏 `FrameLayout`，不参与任何变换），手势由它接，
转发进 `ZoomTextureView.handleTouch()`。

这里有个更深的坑：View 一旦被 `scaleX/scaleY` 变换，系统派发事件时会先乘逆矩阵，
`event.getX()` 已经是"未变换坐标系"里的值，`event.rawX - event.x` 之差随缩放变化，
**不能**用来推原点。如果 TextureView 自己 `isClickable = true` 消费了 DOWN，
而黑边区域的事件又落到外层 stage 上，两套坐标系混用必然跳。所以最终让
TextureView `isClickable = false` 完全不接事件，`event.x/y` 与 `pivotX/pivotY`、
`dx/dy` 天然同空间，可以直接相减/求中点/求夹角。

### 七、左右滑动翻页（新功能）

看大图/看视频时左右滑切上一个、下一个：

- 滑动距离过屏宽 **18%** 或速度过 **0.9 px/ms**（快速轻扫）才翻页；
- 竖直分量占优（`|dy| > |dx| / 1.4`）不翻，避免和上下的手势打架；
- 已经放大（`userScale > 1`）时不翻页 —— 那时横向拖动是看图，不是换页；
- 双指手势期间不翻页（`swipeMulti`）；
- 到头了给 toast：`已经是第一张了` / `已经是最后一张了`。
- 翻页直接 `open(id)` 复用同一个 Activity，不重新解密整段视频、不重进页面。

### 八、翻页不再黑闪

`open()` 原来无条件 `setImageDrawable(null) + GONE`，每翻一页纯黑一下再亮。
现在分两种情况：

- 上一屏是**图**：旧图继续垫底，新位图直接贴上去，等于换一张纸；
- 上一屏是**视频/便签**：那张图已经过期了，留着反而会闪一张不相干的画面，才清掉。

换视频时 `resetView()` 显式把 `videoW/videoH/scaleX/scaleY/rotation/translation`
全清零 —— 新视频尺寸还没报到时 `apply()` 会提前 return，不清就会先歪着闪一下。

## v1.0.15（versionCode 16）— 切视频的拉伸残帧 + 捏合锚定重做

### 一、左右滑切下一个视频时，画面被上下拉长一瞬间

不是动画，是一帧**旧画面的残影**。

`TextureView` 底下的 `SurfaceTexture` 会一直留着上一支视频的最后一帧，`MediaPlayer.release()`
并不会把它清掉。切视频时 `resetView()` 为了防"歪着闪一下"把 `scaleX/scaleY` 清成 1，
接着 `videoStage` 设成 VISIBLE —— 这一瞬间屏幕上是「上一支视频的最后一帧 + 被拉伸铺满整屏」
的比例，等到 `onPrepared` 里 `setVideoSize()` 把比例算回来才恢复正常。整个过程几十到几百毫秒，
肉眼刚好能扫到一眼，而且只在"有上一支视频"的时候出现 —— 正好就是左右滑的时候。

修法是**把画面藏到新视频第一帧真的画出来为止**：

- `resetView()` 里 `alpha = 0f`；
- `TextureView.surfaceTextureListener.onSurfaceTextureUpdated`（唯一"新帧真的上屏"的信号）
  在 `hasVideoSize()` 成立时调 `revealFirstFrame()` 把 `alpha` 放回 1；
- 纹理回调改成在 `onCreate` 里挂一次，不再按"纹理是否就绪"分支临时挂。

这样任何一个比例不确定的帧都不会被显示，切视频是干净的直切。图片本来就没有这个问题，
因为图片是解码完再 `setImageBitmap`，不存在"上一张的残影"。

### 二、捏合放大不跟手、位置会飘、两指挪不动

三个问题，同一个根因：**锚定公式只用了"缩放比"，没用"焦点位移"**。

旧实现（图片走 `ScaleGestureDetector`，视频是手写的）都是这样：
每帧取一个缩放比例 `f`，然后 `dx += (F - C)(1 - f)`。这条公式的前提是**两指中点没动**。
一旦两指一起平移（间距不变、焦点在动），`f` 恒等于 1，公式退化成什么都不做 ——
画面纹丝不动，就是"捏着挪不动、有阻碍"。

另外 `ScaleGestureDetector` 有个 `spanSlop`：两指间距要变化超过一个阈值才 `onScaleBegin`，
开头那一小段完全没反应，所以"先有那么一点不听使唤"。

现在两边统一成**逐帧精确锚定**，同时记住上一帧的两指中点 `F0` 和间距：

```
C1 = F1 - r·(F0 - C0)        C = 画面中心在视图里的位置，r = 本帧缩放比
=> dx1 = fx - cx - r·(prevFocusX - cx - dx)
```

- 焦点不动、只有间距变 → 退化成"绕焦点缩放"，按住眼睛放大，眼睛就钉在手指中点下；
- 间距不动、只有焦点动 → 退化成纯平移，两指可以直接拖着画面走；
- 两者同时发生 → 一次算清，不会互相打架。

图片这边同时把 `ScaleGestureDetector` 整个去掉，改成和视频完全一样的手写逻辑
（`beginPinch` / `handlePinch` / `pinchDist` / `pinchFocus`），不再有 `spanSlop` 那段死区，
两边的捏合手感也终于一致了。旋转仍然是累计夹角过 55° 翻一格。

> 还有一点是物理限制、改不掉：照片在某个方向上比屏幕小时（比如竖图上下留黑边），
> 那个方向必须保持居中，否则会露出不对称的黑边。所以捏合的最初一小段，
> 该方向的位移会被边界钳住、暂时跟不上手指；等放大到画面盖满那个方向之后就完全跟手了。
> 主流看图应用也是这个行为。

---

# v1.0.16 —— 开源仓库入口 / 反馈邮箱 / 检查更新

这一版加的是"软件之外的三件套"：让人找得到源码、找得到人、拿得到新版本。

## 一、帮助菜单从 2 项扩到 5 项

计算器页面左上角的「?」原本只有「关于」「赞赏」两项，现在是：

| 序号 | 菜单项 | 行为 |
| --- | --- | --- |
| 1 | 关于 | 版本、七条底线说明 |
| 2 | 开源仓库 | 打开 `https://github.com/linyue404/CalcVault` |
| 3 | 反馈与建议 | 优先 `mailto:1834235154@qq.com`（带版本号主题），无邮件客户端则复制邮箱 |
| 4 | 检查更新 | 见下文 |
| 5 | 赞赏 | 原二维码弹窗 |

菜单文案、弹窗文案全部走 `strings.xml`，不硬编码。

## 二、更新链路怎么设计的

**清单**：仓库根目录放一个 `version.json`，客户端只认它。

```json
{
  "versionCode": 17,
  "versionName": "1.0.16",
  "notes": "更新说明",
  "apk": "https://github.com/linyue404/CalcVault/releases/download/v1.0.16/CalcVault-1.0.16-online.apk",
  "sha256": "…",
  "page": "https://github.com/linyue404/CalcVault/releases/latest"
}
```

**四级降级**：GitHub 在国内经常抽风，所以清单依次从这四个地址取，任一成功即停：

1. `cdn.jsdelivr.net/gh/linyue404/CalcVault@main/version.json`
2. `fastly.jsdelivr.net/gh/linyue404/CalcVault@main/version.json`
3. `raw.githubusercontent.com/linyue404/CalcVault/main/version.json`
4. `github.com/linyue404/CalcVault/raw/main/version.json`

网络层只用 `HttpURLConnection`：连接 6s、读取 8s、64KB 上限、`useCaches=false`，
不引 OkHttp/Retrofit —— 这个 App 的全部联网代码就是这几十行，越少越好审。

**双校验后才安装**：

1. 下载到 `cacheDir/apk/update.apk`（先写 `.part`，下完再 rename，避免半截包）；
2. SHA-256 比对 `version.json` 里的值；
3. 用 `PackageManager` 取新包证书集合与已装包的证书集合逐字节比对（API 28+ 走
   `signingInfo.apkContentsSigners`，26/27 走 `signatures`），任何一张对不上就放弃。

任一校验不过：不装、删包、Toast 提示、退到浏览器下载页。不给"将就着装"的选项。

**弹窗位置是安全决策，不是体验决策**：

自动检查只在 `VaultActivity.onCreate` 末尾触发 —— 也就是**已经输对密码、进到保险箱之后**。
在计算器页弹「发现新版本」等于当着旁边人的面喊"这个计算器要更新了"，伪装当场破功。
节流：全局 6 小时一次；同一版本点过「稍后」，3 天内不再提。

## 三、为什么拆成 offline / online 两个 flavor

「绝不声明 INTERNET 权限」是七条底线里的第一条。但「自动检查更新」在物理上必须联网。
两条诉求直接冲突，只能拆包：

```kotlin
flavorDimensions += "net"
productFlavors {
    create("offline") { dimension = "net"; buildConfigField("boolean", "HAS_NET", "false") }
    create("online")  { dimension = "net"; buildConfigField("boolean", "HAS_NET", "true") }
}
```

- `app/src/offline/AndroidManifest.xml`：`<uses-permission android:name="android.permission.INTERNET" tools:node="remove" />`
- `app/src/online/AndroidManifest.xml`：`INTERNET` + `REQUEST_INSTALL_PACKAGES`

两个包 **applicationId 相同、签名相同**，所以可以互相覆盖安装、数据不丢。
离线版里 `UpdateGate.maybePrompt()` 第一行就是 `if (!BuildConfig.HAS_NET) return`，
一个请求都不会发出去；点「检查更新」也只是打开下载页。

用 `aapt2 dump permissions` 复核过：offline 包里确实没有 INTERNET，online 包才有。

## 四、签名与覆盖安装

两个包都用 `signing/calcvault-release.jks`（`CN=CalcVault`）签，
证书 SHA-256 `f385380f550ee6cd701b36716f3e790083bb6be78792a9ede5e083e074792a4e`，
和 1.0.15 完全一致，所以从 1.0.15 直接覆盖升级即可。

## 五、构建产物

产物由 **GitHub Actions** 产出（run 48589484125），不是本机打的：

```
CalcVault-1.0.16-offline.apk   1,093,496 B   sha256 a4e140abba07c008e625c0d8bc01d9235ad31c830678f38c23cc054f59c268ff
CalcVault-1.0.16-online.apk    1,098,932 B   sha256 49c19b9dc1cf011083751a505695b66b9f611cffefe8acc1e172d294d46e24c7
```

`versionCode 17 / versionName 1.0.16`，`testOfflineReleaseUnitTest` 全绿。

> 2026-12-10 起两张赞赏码位图也进了仓库（主人要求公开：不放进去赞赏功能就没意义），
> 所以仓库构建和私有构建已经完全一致，只差 README 一份。

## 六、构建管线：全部在 GitHub 上

`.github/workflows/build.yml`：

| 触发 | 行为 |
| --- | --- |
| push 到 main | 出两个签名 release 包，存成 artifact |
| 打 tag `v1.0.x` | 额外自动建 Release，把两个 APK 挂上去 |
| 手动 `workflow_dispatch` | 只出 artifact |

签名私钥不入库，走仓库 Secrets：`KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`。

两个坑：

- 别用 `android-actions/setup-android@v3`：它内部执行 `sdkmanager "tools"`，新版 runner 镜像已经
  没有这个包，会直接 `Failed to find package 'tools'` + exit 1。runner 自带 Android SDK，
  自己 accept licenses、装 `platforms;android-35` + `build-tools;35.0.0` 就行。
- `lintVital` 是 flavor 维度的，`-x lintVitalRelease` 会歧义报错，要写成
  `-x lintVitalOfflineRelease -x lintVitalOnlineRelease`。

发版一条命令：`bash tools/publish_repo.sh` —— 拉最近一次成功的 Actions artifact →
按实际产物写 `version.json` 的 sha256 → 推源码 → `gh release upload --clobber`。

> 同一份代码每次构建出来的 APK **字节并不相同**（zip 内条目时间戳不同，大小可能一模一样）。
> 所以 `version.json` 里的 sha256 必须按当次实际产物生成，绝不能复用上一次的值，
> 否则客户端下载完校验不过，更新会一直失败。`publish_repo.sh` 每次都会重算。

> 踩坑记录：Coze 云盘（FUSE）会把扩展名为 `.apk` 的文件内容清成全 0（大小对、内容全零，
> 连 `cp` / `dd` / `cat >` 都一样）。落盘时改名 `.apk.bin` 就正常，发 Release 前再还原成 `.apk`。

## 七、v1.0.17（versionCode 18）— 连打多个 0 + 插入符

### 问题

计算器有个沿用了三十年的习惯：`0` 后面直接接数字，就把前导 `0` 替换掉（`0` → 按 `5` → `5`）。
放在真计算器里没问题，放在这个 App 里是致命的：密码如果是 `007`，用户按 `0`、`0`、`7`，
表达式会变成 `07`，`looksLikePin` 照样通过但算出来的 PIN 是错的 —— 于是 App **永远打不开**，
而且没有任何提示，因为屏幕上看起来"我明明输了三位"。

顺带一个操作缺陷：原来只能从末尾退格。密码打到第 6 位发现第 3 位按错了，
只能全删重来。

### 改法

1. **删掉前导 0 替换逻辑**。`onDigit()` 里那段
   `if (expr.length == 1 && expr[0] == '0' && digit != ".") expr.setLength(0)` 直接去掉。
   输入什么就是什么，多几个 0 顶多难看，比打不开强。
2. **显示区换成自绘视图** `CalcDisplayView : AppCompatTextView`，画一根插入符：
   - 点一下数字区 → `Layout.getOffsetForHorizontal(0, x)` 反算出最近的那个字符间隙，光标挪过去；
   - 光标位置 → `Layout.getPrimaryHorizontal(offset)` 求 x，画一根 2.4dp 橙色（`#FF8A00`）竖线，
     `Handler` 每 550ms 闪一次，和系统输入框一个节奏；
   - 退格删的是**光标左边那一位**（`deleteCharAt(caret - 1)`），不再固定删末尾；
   - 数字从光标处插入，`expr.insert(caret, digit)`；
   - 小数点按"光标所在数字段"判断是否已存在，避免 `1.2.3`。
3. **运算符统一接到末尾**。光标停在 `12|3` 中间按 `+`，如果就地插入会得到 `12+3`，
   用户以为只是"接着算"，结果整串都变了 —— 所以按运算符先把光标跳到末尾。
4. 光标只在输入状态出现；按 `=` 立刻隐藏（否则和"结果是算出来的"这件事冲突）。

### 为什么不用 EditText

`EditText` 一行代码就能有光标，但会带出输入法、长按选中、复制粘贴菜单、`ActionMode` 那套浮层。
一个"计算器"弹出输入法，伪装当场破功。所以宁可自己画线、自己算坐标。

`SetupActivity` 那边不用改：PIN 全程走 `CharArray`，从来没有 `toInt()`，
前导 0 天然保留（`"007".toCharArray()` 就是三个字符）。
