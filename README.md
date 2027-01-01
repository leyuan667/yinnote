# 拾音笔记 YinNote · 手机录音 → AI 自动整理

> **一句话**：点一下开始录，说完就有一篇结构化笔记。全程在手机上跑，不联网、不填 Key、不花钱。

手机录一段话（或把手机录音机里的录音导进来），自动转写成文字，再让 AI 整理成
「标题 + 摘要 + 要点 + 待办 + 关键词」的结构化笔记。录音和笔记都存在本地。

## 直接下载

| 文件 | 说明 |
|---|---|
| [YinNote-2.5.apk](https://github.com/leyuan667/yinnote/releases/latest/download/VoiceNote-2.5.apk) | 265 MB，Android 7.0+，**模型已内置，装完即用** |
| [build-assets.zip](https://github.com/leyuan667/yinnote/releases/download/v2.0/build-assets.zip) | 自行构建 APK 才需要（模型 + 原生库） |

装法：手机浏览器打开上面的 APK 链接下载 → 点开安装（首次需允许「未知来源」）→ 打开后等几十秒解包模型 → 直接录。

**2.5 新增**：录音页的「选音频文件 / 手机录音机导入」走端上模型识别——导入 mp3/m4a/amr/wav 后不再需要电脑服务（此前这条路径必须填服务地址，现在完全离线）；同时去掉「不联网、不花钱」和「先填电脑服务地址」两处提示，首屏直接落在录音页。

国内直连 GitHub 慢的话，把链接前面加上 `https://gh-proxy.com/` 走加速镜像：
`https://gh-proxy.com/https://github.com/leyuan667/yinnote/releases/download/v2.5/VoiceNote-2.5.apk`

<img src="screenshots/15-拾音笔记-首页笔记.jpg" width="360" alt="拾音笔记录音页与自动生成的笔记">

主推形态：**Android APK（`dist/VoiceNote-2.5.apk`，265MB）**——语音识别模型和整理逻辑都装在手机里，
**不填 Key、不连电脑也能录能出笔记**。

| 形态 | 适合 | 怎么开始 |
|---|---|---|
| **Android APK**（2.5，模型内置） | 想要能直接用的 App、离线识别、后台挂网课 | 装到手机 → 直接用 |
| **手机浏览器 / PWA** | 不想装东西、临时体验 | 电脑跑 `启动.bat`，手机打开 `http://电脑IP:3000` |

> APK：识别走端上 sherpa-onnx + SenseVoice，整理走本地规则引擎，全程离线；在设置里填了电脑服务地址 + API Key 后，整理自动升级为云端大模型。
> 浏览器形态：转写和整理都走电脑服务（云端 AI）。

---

## 1. 启动服务（电脑）

1. 装 Node.js（18 以上）：https://nodejs.org/zh-cn
2. 双击 **`启动.bat`**，窗口会打印：
   - 本机：`http://localhost:3000`
   - 手机：`http://192.168.x.x:3000` ← APK 里要填的就是这个
3. 关掉黑窗口 = 停止服务。

## 2. 装 APK 到手机

APK 在 `dist/VoiceNote-2.5.apk`（265 MB，Android 7.0 以上；体积大是因为模型内置）。

**装法任选**：

- 微信/QQ 传文件到手机 → 点击安装（第一次要允许「未知来源」）；
- 数据线连电脑，用 adb：
  ```
  C:\Users\ABC\android-build\sdk\platform-tools\adb.exe install -r dist\VoiceNote-2.5.apk
  ```
- 上传到网盘再下载安装。

**装好后第一次打开**：首次启动会先在后台解包端上模型（约 265 MB，几十秒，画面上显示进度），解完就能录。

- 直接录就行：识别和整理都在手机本地完成，不需要电脑、不需要 Key；
- 想让笔记质量更高：在「设置」里填电脑服务地址（`启动.bat` 打印的那串）和硅基流动 API Key（见第 4 节），整理会自动改用 Qwen 大模型。

> 电脑 IP 变了（重连路由器常见）要回 App 里改这一项。

## 3. 页面内录音 vs 手机录音机导入

| 方式 | 在哪里能用 | 说明 |
|---|---|---|
| **页面内直接录** | **只有 APK 里可以** | 点大圆按钮，实时波形、计时、暂停，录完直接进 AI 整理 |
| 手机录音机导入 | APK / 浏览器都行 | 调起系统录音机，录完回来自动上传整理。能后台录、录很久、音质最好 |
| 选音频文件 | 都行 | 从文件管理器挑已有录音（mp3/m4a/wav/amr/ogg…） |

为什么浏览器里不能直接录：浏览器只允许 `https://` 或 `localhost` 页面拿麦克风，
手机访问 `http://192.168…` 会被拦。**APK 里页面是从 `https://appassets.androidplatform.net`
这个安全来源加载的，所以麦克风正常**——这就是专门打这个包的主要理由。

## 4. 配 AI（一次就好）

默认接**硅基流动**（OpenAI 兼容，转写和整理都是标价 0 元的模型）：

1. siliconflow.cn 注册 + 实名（免费模型要实名）；
2. 控制台 → API 密钥 → 新建，复制 `sk-` 开头那串；
3. 填到 App「设置 → API Key」→ 保存 → 测试连接。

默认模型：

- 转写：`FunAudioLLM/SenseVoiceSmall`
- 整理：`Qwen/Qwen2.5-7B-Instruct`

想换别家（阿里百炼 / 火山方舟 / DeepSeek / OpenAI）：改「服务地址」为对方的 `.../v1`，再换两个模型名即可。

## 5. 用起来是什么样

1. 录完 → 点「AI 整理成笔记」；
2. 两步进度：语音转写 → AI 提炼，AI 的字一段段实时出现；
3. 结果：

```
# 录音笔记产品下周节奏

## 摘要
会议确认了「手机录音 → AI 整理」这条主链路要在月底前跑通…

## 要点
- 交互与页面由小周负责，下周三交一版可点击的原型

## 待办
- [ ] 交可点击原型 · 小周 · 下周三

关键词：录音笔记, AI 整理, 第三方转写
```

4 套模板（通用 / 会议纪要 / 课堂学习 / 灵感速记），详情页可「用另一种模板重新整理」，换风格重跑不用重录。
另有搜索、编辑、复制、导出 Markdown、播放原录音、看原始转写、删除。

### 长录音（整节网课、两小时会议）

一步到位的处理：**服务端自动分片**，你不用手动切。

1. 上传先落盘到 `data/tmp/`，用 ffmpeg 读时长；
2. 超过 **20 分钟** 就自动按 20 分钟切段（转成 16 kHz / 单声道 / 32 kbps mp3，每段约 4.7MB）；
3. 逐段调语音识别，界面上显示「识别中 · 第 2/7 段」；
4. 各段文本按顺序拼成一份完整转写；
5. 转写超过 6000 字（约半小时讲话）时，整理阶段改成 **先分段提炼、再合并成一篇笔记**，界面显示「分段提炼 · 第 3/5 段」；
6. 整段处理完自动清理临时文件。

单次上传上限 **400MB**（约 15 小时 32 kbps 音频），足够一整天。想改单段时长：

```
set PART_SECONDS=600
启动.bat
```

需要 `tools/ffmpeg.exe`（已随包提供，64MB）。删掉它也能跑，只是超过 20 分钟的录音会整段送进识别、可能被服务商按 1 小时/50MB 上限拒掉。

## 6. 数据与隐私

- 录音 + 笔记存在手机本地（IndexedDB），清缓存/卸载会丢，重要内容记得导出；
- 只有点「整理」时才上传音频：手机 → 电脑服务 → AI 服务商。电脑端会临时存一份到 `data/tmp/`（切段用），处理完立刻删；
- API Key 存在电脑 `data/config.json`，不下发到手机；写入时已设为仅所有者可读（0o600），请不要把 `data/` 目录拷贝到其他机器或上传到网络；
- API_BASE 等地址配置保存在浏览器/WebView 本地存储中，仅在本机，清缓存会丢失，**不要在公共设备上保存**。

## 7. 连不上电脑时

- 手机和电脑必须在同一 Wi-Fi（别连 5G 访客网络）；
- Windows 防火墙放行 3000（管理员执行一次）：
  ```
  netsh advfirewall firewall add rule name="拾音笔记" dir=in action=allow protocol=TCP localport=3000
  ```
- 电脑 IP 变了，看 `启动.bat` 窗口重新填。

## 8. 重新打包 APK

工具链已经装好：JDK 17（`C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot`）+
Android SDK（`C:\Users\ABC\android-build\sdk`，含 build-tools 34.0.0、platforms;android-34、platform-tools）。

改了 `public/` 里的页面，双击 **`重新打包APK.bat`** 即可重新生成 `dist\VoiceNote-2.5.apk`。
或者手动：

```
powershell -ExecutionPolicy Bypass -File android-v2\build-apk.ps1
```

打包流程没有用 Gradle / Android Studio，纯命令行：aapt2 编译资源和清单 → javac → d8 转 dex →
塞入 assets 和 classes.dex → zipalign → apksigner 签名（v2+v3）→ 校验。

签名证书：`android\keystore\voicenote.jks`，别名 `voicenote`。
> ⚠️ 安全：证书密码**不要写在 README 或任何提交到仓库的文件里**。密码应只存在本地，构建时通过环境变量或交互输入。若此 README 曾在仓库中明文保留过密码，请视为已泄露，重新生成签名证书。
**以后覆盖安装必须用同一个证书**，别删这个文件。

> `dist/` 是本地构建输出（APK、日志、签名文件），已被 `.gitignore` 忽略，不提交到版本控制；`data/` 是运行时数据（含 API Key），同样不进仓库。

改版本号：`android-v2\AndroidManifest.xml` 里的 `versionCode` / `versionName`。

## 9. 端上模型实测（2026-12-30，Redmi 2407FRK8EC / Android 16）

装的是 sherpa-onnx 官方 demo：`sherpa-onnx-1.12.20-arm64-v8a-simulated_streaming_asr-zh_en_ko_ja_yue-sense_voice_2024_07_17_int8.apk`
（包名 `com.k2fsa.sherpa.onnx.simulate.streaming.asr`，166MB，内置 SenseVoiceSmall int8 约 228MB）。

做法：电脑扬声器外放一段 38 秒的讲课音频（含 CNN / RNN / Attention / 92% 等词），手机麦克风拾音识别。

| 指标 | 实测 |
|---|---|
| 内存 | PSS 752MB / RSS 632MB（含模型），这台机器 11.4GB 内存无压力 |
| CPU | 识别时约 3.5% |
| 速度 | 边说边出字，实时（1.7 秒一块） |
| 内容准确率 | 专业词基本都对（CNN、Attention、92%、第三章第二节），开头几句和跨块被切断的词会丢，如「简称 RNN」只出「RN」 |
| 后台录音 | demo 只申请 RECORD_AUDIO，**没有前台服务**，切后台/锁屏录音会被掐 |

准确率偏低的直接原因是 demo 的「模拟流式」把音频按固定 1.7 秒切块，块边界落在词中间。真正做长录音要改成 VAD 断句 + 非流式整段识别，误差会明显更小。

## 只记主讲人说的话（说话人区分）

教室、会议室里总有人插话，还有椅子响、隔壁说话。v2.4 起 App 会判断每句话是谁在说：

- 每个语音段抽一次声纹（3D-Speaker campplus 中文 16k 模型，**内置在安装包里**，约 27 MB），在线聚成最多 4 个「声音」；
- **累计说话时长最长的那个声音就是主讲人**——上课时老师一定说得最多，不用提前指定谁讲；
- 主讲人的话进笔记正文，摘要 / 要点 / 待办只从这些句子里出；其他人的可识别语音单独收在「其他人 / 杂音」里，默认折叠；
- 详情页顶部会显示「2 个说话人，主讲占 83%」，录音过程中也会实时提示忽略了几句；
- 导出 / 存进 Obsidian 时，其他人那段写成 `> [!quote]-` 折叠块，frontmatter 多两个字段：`speakers`、`main_share`。

细节：短于 0.8 秒的句子声纹不可靠，会沿用上一句的归属（避免一声「嗯」把标签打飞）；如果安装包里少了声纹模型，会自动退回"全部当主讲人"，识别本身不受影响。

## 存进 Obsidian

Obsidian 1.x 的「接收分享」只认图片 / 音频 / 视频 / PDF，纯文本分享过去只会打开它、不会建笔记（实测 Obsidian 1.14.4，`md.obsidian` 的 SEND 声明里没有 `text/*`）。所以 App 改成把 `.md` 直接写进库，两条路，都在笔记详情页：

**A. 经插件（不占存储权限，推荐）**
1. App → 设置 → Obsidian → 点「一键装插件」，在弹出的目录选择器里选**库的根目录**（就是能看到 `01 知识库` 的那一层），确认一次授权；
2. 插件文件（内置在 APK 里，约 4 KB）会自己写好 `.obsidian/plugins/yinnote-bridge/main.js`、`manifest.json`，并把 id 登记进 `.obsidian/community-plugins.json`；
3. 打开 Obsidian → 设置 → 第三方插件 → 关掉安全模式 → 打开「拾音笔记导入」的开关（只需这一次）；
4. App 里点「存入 Obsidian」→ Obsidian 在插件设置的文件夹（默认 `01 知识库`）里建好笔记，右下角提示存到哪，重名自动加 ` 2`。

不想让 App 写插件？手动也行：把 [`obsidian-plugin/`](obsidian-plugin/) 里的两个文件放进 `<库>/.obsidian/plugins/yinnote-bridge/`，再走第 3 步。

原理：App 发 `obsidian://yinnote?t=标题&d=base64url(正文)`，插件解码后调 `vault.create()`，全程不碰文件系统权限。

**B. 写入文件夹（不装插件也能用）**
第一次点会在系统里选一次库内文件夹（SAF 授权，之后长期有效），以后一键直接落盘。

写进库的笔记长这样——frontmatter 会变成 Obsidian 属性，关键词变成标签，原始转写折叠在 callout 里：

~~~markdown
---
title: 讲解基神经网络
created: 2026-12-31 20:53
source: 拾音笔记
template: 通用笔记
duration: 00:32
tags: [CNN, 池化]
---
# 讲解基神经网络

## 摘要
...

> [!note]- 原始转写
> ...
~~~

限制：一次一篇；音频不进库（只有文字）。

## 10. 现状说明
- APK 已自带端上识别（SenseVoice int8 + Silero VAD）与本地整理，**不联网也能录能出笔记**；电脑服务只在想用云端大模型整理时才需要；
- App 内录音走原生 `AudioRecord` + 前台服务（`microphone` 类型），**锁屏、切后台、挂网课都能持续录**；
- 断网可用；长网课的整理在手机上按规则抽取，3 小时的课也不会调接口、不耗额度；
- 想继续做：说话人分离、系统「分享」菜单直接把录音丢进 App、飞书/Notion 归档、多端同步。

## 11. 目录结构

```
voice-note-app/
├─ 启动.bat                 # 启动电脑服务（只有想用云端大模型整理时才需要）
├─ 重新打包APK.bat           # 改了页面/原生代码后重新出包
├─ server.js                # 电脑服务：托管页面 + 转写/整理代理 + 长录音切段 + 密钥存储 + CORS
├─ tools/ffmpeg.exe         # 切音频用（网页形态长录音时用）
├─ public/                  # 网页本体（APK 里打包的也是这一套）
├─ android-v2/              # 原生工程（APK 由它构建）
│  ├─ AndroidManifest.xml
│  ├─ src/com/voicenote/app/
│  │  ├─ MainActivity.java   # WebView 壳 + 本地 http 服务 + 真实电平推送
│  │  ├─ RecorderService.java# 前台服务录音（锁屏/后台不断）
│  │  ├─ WavRecorder.java    # AudioRecord 采音、写 WAV
│  │  ├─ AsrEngine.java      # sherpa-onnx + SenseVoice + VAD，首启解包模型
│  │  ├─ LocalServer.java    # 把页面跑在 http://127.0.0.1:51888
│  │  └─ RecorderBus.java
│  ├─ res/                  # 图标、主题
│  ├─ libs/                 # sherpa-onnx.jar + kotlin-stdlib.jar
│  ├─ build-apk.ps1         # 命令行打包脚本（aapt2→javac→d8→zipalign→apksigner）
│  └─ keystore/             # 签名证书（不要删）
├─ android/                 # 只作资源库：模型、jniLibs、备用 keystore（不要删 models/jniLibs）
│  ├─ models/sense-voice/   # SenseVoice int8 + tokens.txt + silero_vad.onnx
│  └─ jniLibs/arm64-v8a/    # libonnxruntime.so + libsherpa-onnx-jni.so
├─ dist/VoiceNote-2.5.apk   # 装到手机上的成品
└─ screenshots/             # 界面截图
```

运行时服务会在项目根自建 `data/config.json`（含 Key，别外传）与 `data/tmp/`（切段临时目录，结束即删）。

---

## v2：真机 APK（原生录音 + 端上识别 + 前台服务）

`android-v2/` 是纯命令行构建的原生工程，产出 `dist/VoiceNote-2.5.apk`（265MB，包名 `com.voicenote.app`）。

**它和 v1 的区别**：录音不再走网页 MediaRecorder，而是原生 `AudioRecord` + 前台服务（`foregroundServiceType=microphone`），所以**锁屏、切后台、挂网课都能持续录音**；识别用端上 `sherpa-onnx + SenseVoice int8 + Silero VAD` 逐句出字，录音文件同时落盘为 WAV。

### 构建

```powershell
pwsh -NoProfile -File voice-note-app\android-v2\build-apk.ps1
```

依赖：JDK 17、Android SDK build-tools 34.0.0（aapt2/d8/zipalign/apksigner）。不需要 Gradle。

模型与原生库不在仓库里（体积大），先从 Release 下载 `build-assets.zip` 解压到**项目根目录**，会得到 `android/models/`、`android/jniLibs/`、`android-v2/libs/`；`tools/ffmpeg.exe` 也需要自己放一份（只在网页形态处理长录音时用到）。

### 模型解包（已内置，安装即用）

三个模型文件（`model.int8.onnx` 239MB + `tokens.txt` + `silero_vad.onnx`）已经打进 APK 的 `assets/models/sense-voice/`，安装包因此约 265MB。首次启动或首次点录音时，`AsrEngine.ensureModel()` 会自动解包到 `/data/data/com.voicenote.app/files/models/sense-voice/`，画面上会显示「准备离线模型 45%」的进度。

**存储占用**：APK 265MB + 解包后约 240MB ≈ 480MB，卸载时一并清掉。

> 打包关键点：assets 里的模型条目必须**不压缩**（`build-apk.ps1` 已按扩展名强制 NoCompression），否则 `AssetManager.openFd()` 拿不到文件长度；判断"安装包里有没有这个模型"只能用 `assets.open()` 是否抛异常，不能拿长度是否为 0 当缺失——早期版本正是这样误报「安装包里缺少模型：tokens.txt」。

需要手动重刷模型（调试机）时仍可 `adb push` 到 `/data/local/tmp/` 再用 `run-as` 拷入，但正式包已关闭 `debuggable`，`run-as` 不再可用。

### 断句踩坑

- `SileroVadModelConfig` 构造参数顺序固定为 `(model, threshold, minSilence, minSpeech, windowSize, maxSpeech)`，`windowSize` 必须 512（16k 采样）。
- 结束录音**必须调用 `vad.flush()`**，靠自己喂静音逼它收尾在连续讲课音频上会一句都不出。
- 连续讲话时 VAD 可能长时间不切句，代码里加了「连续判为语音 16 秒强制 flush」的兜底。
- 麦克风电平会实时推给网页（`__vnOnLevel`），波形是真电平，音量太低会提示「声音太小」。

### 已知限制

- 安装包 265MB，首次安装和首启解包各需要几十秒；APK + 解包后的模型共占约 480MB。
- 正式版已关闭 `debuggable`，`run-as` 不可用；要抓内部文件得用临时开 debuggable 的调试包。
- 端上识别偶有同音字错（CNN→DNN、准确率→总确率），外放拾音时更明显。
- 整理默认走端上规则式抽取；想要更强的归纳改写，在设置里填电脑地址 + API Key，让 Qwen 来做。

### 离线整理（不填 Key 也能出不一样的笔记）

早先的现象：不管录什么，生成的笔记都长一样。当时的原因有两层——电脑端 `server.js --mock`（演示模式）的 `/api/summarize` **完全不看转写内容**，固定返回同一篇笔记；同时页面在没配 Key 时也只会去拿服务端的结果。这版已彻底删掉 mock 与演示模式，不再存在这条路。

现在前端会自己判断：**没有电脑服务地址 / 没有 API Key** 时，直接用 `localSummarize()` 在手机上按转写文字生成标题、摘要、要点、待办、关键词——不联网、不花钱、内容跟录音一致；填了 API Key 且电脑服务通了，自动改用 Qwen 生成（质量明显更好）。右上角也不再挂「未配置 Key」的提示，因为离线本来就能用。

本地抽取是规则式的，能吃住常见讲课/会议口语：

- 标题：取第一个完整短句（按逗号切成 6–14 字的片段），不会截出半句
- 要点：按"命中关键词 + 含数字/英文 + 含动作词 + 句长"打分排序，最多 6 条，跳过标题句
- 待办：必须同时具备「动作词」和「负责人或时间点」，否则不收，避免把陈述句当待办
- 关键词：优先英文/缩写/百分比，中文双字词要出现 ≥3 次且不含虚词（过滤「个是」「经网」这类碎片）
- 局限：只抽取不改写，不做语义归纳；长录音要点会偏多，重要会议还是建议填 Key 走大模型
