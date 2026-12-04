# AGENTS.md — 口播训练（原 TeleprompterApp）

给 AI agent 的项目说明。改代码前先读完本文件。

## 路径与别名（最容易搞错的一条）

- 本工程的**唯一**真实源码目录：`/home/sunz/AI/myapp/口播训练`
- 旧名/别名：`TeleprompterApp`、`/home/sunz/AI/myapp/TeleprompterApp`。2026-11-04 已改名，**该路径不存在**。
- ⚠️ 不要到 `/home/sunz/.jiuwenswarm/**/work/` 下找源码去改。那里可能有历史副本（如 `work/提示词训练app/podium-播音/`，一个 HTML 提词页），**不是本 App 的代码，改了不会生效**。要改 App 一律动上面这个真实目录。
- 包名 `cn.jetool.teleprompter`（2026-11-13 由 `com.example.teleprompter` 改来，与 `cn.jetool.trail` 同一命名风格）；`namespace` 与 `applicationId` 一致，桌面名称与 `rootProject.name` 是「口播训练」。
- 改包名等于换应用：旧包数据（`shared_prefs/settings.xml`、`files/scripts.json`、外部目录 `files/Recordings`）不会自动跟随。本次迁移方式：先装新包并启动一次建目录 → `adb exec-out run-as 旧包 cat ...` 取数据、`adb shell "run-as 新包 sh -c 'cat > ...'"` 写回 → 录音目录用 `adb shell cp -r /sdcard/Android/data/旧包/files/Recordings /sdcard/Android/data/新包/files/`。两个包都是 debuggable 时才能这样搬。
- `activity_training.xml` 里自定义 View 的全限定名要跟着改（`<cn.jetool.teleprompter.WaveformView>`），漏了会在 inflate 时崩。

## 构建与验证

- 本机 Android SDK：`/home/sunz/android-sdk`（`local.properties` 已写好，不入库）。
- JDK 17（`sourceCompatibility`/`jvmTarget` 都是 17）。
- 依赖已缓存，**可以完全离线构建**：

```bash
cd /home/sunz/AI/myapp/口播训练
./gradlew assembleDebug --offline      # 产物 app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- `./gradlew installDebug` 也可以，但加 `--offline` 更稳（不联网时 Gradle 会卡在仓库探测上）。
- **没有任何测试**（无 `test/`、`androidTest/`），验证方式只有真机跑页面。改完 UI 请装到设备上截图确认。
- Gradle 8.13 wrapper，AGP 8.2.2，Kotlin 1.9.22，单 `:app` 模块，无 product flavor，无 version catalog（版本号直接写在 `build.gradle.kts`）。
- 调试签名用本机 `~/.android/debug.keystore`，覆盖安装不会丢 `SharedPreferences` 数据。
- **2026-11-21 起改用捷兔生态证书**：`signing/jetdesk-release.keystore`（alias `jetdesk`，口令见 `app/build.gradle.kts`），debug 与 release 都用它。和捷兔社区 App / 行迹同一签名，**同签名共享登录才可能生效**。换证等于换应用：覆盖安装会签名冲突，需先备份数据 → 卸载 → 安装 → 恢复（`run-as` tar 内部数据 + 外部 `Android/data/<包>/files`）。

## 架构（刻意保持扁平）

- 一个扁平包 `com.example.teleprompter`，28 个 Kotlin 文件，**没有 ViewModel / Repository 分层 / Hilt**。别引入架构框架、DI 或测试框架。
- 配置全走 `SharedPreferences("settings")`：`analysisBaseUrl`（VoiceTrace 训练服务）、`ttsBaseUrl`（CosyVoice）、`ttsEngine`、`currentScriptId`、`lastText` 等。
- 网络：`HttpURLConnection` + `org.json`，无 Retrofit/OkHttp。
- 捷兔桌面联动：`TeleprompterApp` 里持有 `JetDeskDiscovery` 单例（`applicationId = cn.jetool.teleprompter`），
  `JetDeskBridge` 把发现结果翻译成「VoiceTrace 地址 / CosyVoice 地址 / 桌面下发的大模型」，
  设置页监听组件回调后自动填进对应输入框。组件源码内嵌在
  `app/src/main/java/cn/jetool/jetdesk/discovery/`（见「易踩的坑」里的 Kotlin 版本说明）。
- 后端分工（2026-11 起）：
  - **VoiceTrace** 管训练业务：稿件、录音分析、跟读评分 `/api/readalong/score`、训练计划 `/api/plans`、执行跟踪 `/api/tracking/*`、台风分析。
  - **CosyVoice** 只管 TTS 与音色：`/tts`、`/voices`。
  - 所有朗读/示范音统一走 `TtsEngine.kt`（可在系统 TTS / CosyVoice 间切换）。

### 关键文件

| 文件 | 作用 |
|---|---|
| `HomeActivity.kt` + `res/layout/activity_home.xml` | 首页导航中心（XML 布局，唯一用 XML 的主页面） |
| `MainActivity.kt` | 「提词播报」（写稿、生成文案、跟读提词、麦克风监听） |
| `TeleprompterActivity.kt` | 提词全屏页，黑色主题，锁 `configChanges` |
| `TeleprompterOverlay.kt` | 页内提词弹层（训练中提词用，避免跳页打断录音） |
| `TeleprompterApp.kt` | Application：持有 `JetDeskDiscovery` 单例，挂前后台监听并冷启动发现一次 |
| `JetDeskBridge.kt` | 从发现候选里挑 VoiceTrace / CosyVoice 地址，并用社区 token 换桌面下发的大模型 |
| `cn/jetool/jetdesk/discovery/` | 内嵌的捷兔应用发现组件源码（24 个文件，登录页 `JetDeskLoginActivity` 也是它） |
| `ScriptStore.kt` / `RecordingStore.kt` | 文稿 / 录音本地存储 |
| `VoiceCenter.kt` | **音色管理包唯一接入点**：地址/口令、当前音色、列表、合成落盘（详见「音色管理」一节） |
| `VoiceActivity.kt` | 音色管理页：试听 / 设为当前 / 删除 / 录音克隆 / 改地址 |
| `UiKit.kt` | **代码建 UI 的工具箱**：`UiKit.build()` 给出「紫色标题栏 + 可滚动内容 + 底部状态行」骨架 |
| `TrainingActivity.kt` / `ReadAlongActivity.kt` / `AccentActivity.kt` / `CoachActivity.kt` / `PostureActivity.kt` / `MemoryActivity.kt` / `RoleplayActivity.kt` | 各训练页 |
| `PlanActivity.kt` / `TrackingActivity.kt` / `TaskReporter.kt` | 练声计划（服务端）、执行跟踪、打卡上报 |
| `WarmupActivity.kt` | 基础练声 · 每日22分钟（计划内容写死在文件内，不联网不录音）。字号存 `settings.warmupFontSize`（12–26sp，正文基准 14sp，整页按比例缩放）；综合应用固定《滕王阁序》全文按每段约200字切成 4 段（170/188/186/173 字，末段另附《滕王阁诗》56 字，共 229 字）选段，选段后存成文稿 `滕王阁序·第N段`、设为当前正文并跳 `AccentActivity` 评分；第四环节的 5 条绕口令同样带「用这段练发音」，存成文稿 `绕口令·①…`（两者共用 `WarmupActivity.scoreRow()` 与 `openAccent()`） |
| `AudioMonitorEngine.kt` | 注意：文件里有**两个**顶层类（`WavWriter`、`AudioMonitorEngine`） |
| `BroadcastActivity.kt` | **数字人播报页**：多篇文稿排队循环播报 + 指定音色 + 可选「每轮大模型重新整理」（详见「数字人播报」一节） |
| `DigitalHumanView.kt` | 数字人形象：纯 Canvas 自绘半身主播（口型/眨眼/呼吸/电平条），`setMouth(0~1)` 驱动口型 |
| `SpeechWave.kt` | 从合成出来的 WAV 解出 25fps 响度包络，播放时按 `currentPosition` 取帧做口型同步 |

<!--
2026-12-04 新增数字人播报。要点（改这页之前先看，容易踩）：
- 页面注册照「加一个新页面」4 步：BroadcastActivity + strings + Manifest（singleTop + 锁 configChanges）+ 首页卡片（activity_home 里 btnHomeDigital）。
- 队列是**实时**的：`selected`（LinkedHashMap，插入顺序=播报顺序）主线程改、工作线程读，所有读写走 `synchronized(listLock)`；
  主循环每圈 `snapshot()` 一次，所以播报中勾选/取消/↑↓ 调序立刻生效——当前这篇念完，下一篇按**最新**顺序取。
- 「下一篇」由 `lastFinishedId` 在最新列表里的位置 +1 决定；取不到（被删/到最后）就回到第一条并把轮次 +1。
- 「▶ 从这里播」= 唯一的中断入口：`pendingJumpTo` + `interruptCurrentPlayback()`（releasePlayer + latch.countDown）。
  主循环在整理后、合成后、播放返回后各查一次 `pendingJumpTo`，命中就丢掉当前结果转去目标篇。
  注意：**合成中的 TTS 请求没法取消**（CosyVoice speakSync 是阻塞网络调用），所以正在合成时点切篇，
  要等这次合成返回才会真正切换；播放中点切篇是立刻停声的。
- 「每轮大模型重新整理」：输入永远是 `ScriptStore` 里的**原稿**；`lastVersions` 只作为 prompt 里的「反例」避免措辞重复，
  不会拿来继续改写、也不会被当成本轮文本复用。LLM 失败/内容过短 → 退回原文直读并在底部状态行提示。
- 音色走 `VoiceCenter`：下拉列表来自 `listBlockingWithRetry(false)`，选中即写 `ttsVoice`；开播时再落一次。
  当前音色不在服务列表里（换机器/被删）会退回第一个并在提示里说明，不静默。
- 播报不依赖任何数字人视频服务：形象是本机画的，口型来自我们自己合成的 WAV 包络（见 `SpeechWave`），
  所以**不需要录音权限，也不吃 GPU**。想换成真视频数字人，替换 `DigitalHumanView` 即可，播放/队列逻辑不用动。
- 底部状态行不要被「已开始循环播报」反复覆盖（会盖掉 LLM/合成失败提示）；错误只在出错时写一次。
- 屏幕常亮（`FLAG_KEEP_SCREEN_ON`）；`onPause` 不停播，`onDestroy` 才停（返回/被回收都不留后台播放）。
-->

## 数字人播报（2026-12-04）

首页「🤖 数字人播报」→ `BroadcastActivity`。设好队列，数字人用指定音色一篇接一篇念，念完从头循环。

- **播什么**：勾选文稿即入队（顺序列表可 ↑↓ 调整）；两种方式二选一——
  `原文直读`，或 `每轮用大模型重新整理`（每轮到某篇都从**原稿**重新生成一版再播，上一版只用来避免措辞重复）。
- **播报中改队列**：勾选/取消、调顺序都即时生效，当前这篇念完再按新顺序走；
  点某篇的「▶ 从这里播」= 打断当前稿，立刻从那篇开始（未开播时点它=指定起点直接开播）。
- **音色**：下拉即当前音色（`settings.ttsVoice`，走 `VoiceCenter`）；系统 TTS 引擎下不可选并给提示。
- **依赖**：TTS 走 `TtsEngine` → CosyVoice（失败自动兜底系统 TTS）；大模型走 `LlmClient` + 设置页的 `baseUrl/apiKey/model`。
- **缓存**：合成临时文件写在 `cacheDir/digital/`，播完即删；配置存 `settings.digitalPlaylist`（逗号分隔 id，顺序即播报顺序）与 `settings.digitalRewrite`。
- **正文提词**：「本次播报内容」是个滚动区——播放时按 `position/duration` 线性跟随（`followPlayback()`，在口型 ticker 里每 40ms 更新一次），
  当前进度大致停在视口偏上 35% 处；手动滑动后 3 秒内不抢滚动（`promptHoldUntil`）。「展开 / 收起」把视口从 140dp 换到 380dp，
  展开后整段常常一屏放得下，就不再滚动（`max<=0` 自然不滚）。
- **全屏提词**：标题行的「提词」按钮 → `TeleprompterOverlay.showFollowing(...)`（盖在 decorView 上，不跳页、不打断播报）。
  提词层多了一个 `Follow(text, progress)` 数据源：文字由播报当前稿提供（换篇自动换稿）、滚动按播放进度走，
  所以速度条被隐藏、按钮是「暂停跟随 / 继续跟随」。没在播报时打开就用队列第一篇或 `lastText` 兜底。
  ⚠️ `applySpeed()` 里更新「滚动速度」标签的分支要保留 `if (follow == null)`，否则跟随模式那行说明会被百分比覆盖。
- **播报中切模式**：`onModeChanged()` 在 `running` 时直接改 `rewriteEnabled` 并调 `preparer.invalidate()`（代次 +1、清掉旧成品），
  正在念的这一段不打断，下一篇按新模式重做。`AudioPreparer` 的缓存 key 带 `generation`，在途的旧模式结果会被丢弃——别把 generation 去掉。
- **分段合成（2026-12-04 晚）**：一篇稿子先整理全文，再用 `splitIntoSegments()` 切成「最多 3 句 / 最多 90 字」一段；
  `AudioPreparer` 按段合成（`done` 的 key = `articleKey#segIndex`），播第 i 段时第 i+1/i+2 段已经在做，
  **长稿不用等整篇**（实测 204 字从「等 50 秒」变成 7 秒出声，段间无等待）。切段太大会回到长等待，太小会增加 TTS 请求数和段间换气。
- **提词进度**：`followPlayback()` 现在按**字数**算（`curCharStart + 段内比例×curChars`）/`curTotalChars`，
  比按整篇时间更贴，换段不跳字；`Prepared` 里的 `charStart/chars/totalChars` 就是给它用的，别只留总时长。

### 音频流水线（2026-12-04 加，别改回「边播边合成」）

播放线程只负责播，语音是后台线程**提前**做好的：

- `BroadcastActivity.AudioPreparer`（线程 `digital-prepare`）按顺序准备「当前 + 后面 `PREFETCH_AHEAD=3` 篇」：
  大模型整理 → TTS 合成 → 读 WAV 包络，成品放 `done`（key = `"轮次|文稿id"`），最多几段。
- 主循环每篇开播前调 `preparer.plan(listOf(target to round) + upcoming(items, target, 3))` 刷新计划；
  计划外的成品立刻删掉、失败的（`failed`）本轮不再重试。
- **不要**把 `TtsEngine.synthesize` 再写回主循环：那样两篇之间就要干等一次完整合成（240 字的稿子要 50 秒以上）。
- 冷启动/「短接长」仍会等：合成耗时约等于 0.5×音频时长，当前这篇只有十几秒、下一篇是几百字时，
  下一段来不及做完，只能等它；同长度的连续节目基本无缝。
- 停止/退出：`preparer.shutdown()` 停线程并删掉所有成品；开播时还会先清空 `cacheDir/digital`（进程被强杀会留垃圾）。
- 临时占盘：最多 3 段 WAV（每段几 MB），播完即删，正常不会超过 ~30MB。

## 加一个新页面（照这个来）

现有 5 个训练页都是**代码建 UI**，不为每个页面建 XML。新页面按以下 4 步：

1. 新建 `XxxActivity.kt`，`onCreate` 里：
   ```kotlin
   val screen = UiKit.build(this, getString(R.string.xxx_title)) { finish() }
   // screen.content 里 addView；screen.status.text = "..."
   ```
   可复用的构件：`UiKit.sectionTitle / body / hint / button / metricRow / divider / spacer / edit / hbox`，`ScriptPanel`（稿件正文 + 提词）。
2. `res/values/strings.xml` 加 `xxx_title` 与首页入口文案 `btn_xxx_entry`（入口按钮用 emoji 开头，如 `🎙`、`📖`、`🕐`，与现有风格一致）。
3. `AndroidManifest.xml` 注册：`android:exported="false"` + `android:label="@string/xxx_title"`（只有 HomeActivity 是 exported/LAUNCHER）。
4. `activity_home.xml` 加 `<Button style="@style/HomeGridButton">`（两列等宽用 `layout_weight`；整行独占就单独放一行），并在 `HomeActivity.onCreate` 里 `setOnClickListener { startActivity(Intent(this, XxxActivity::class.java)) }`。

文案要求：UI 文本用**中文**，与现有页面一致；页面内纯内容型文案（如练声计划的动作清单）按现有做法直接写在 Kotlin 里，标题/入口/状态这类需要 `@string` 引用的才进 `strings.xml`。

## 配套服务（.jet 包）

两个后台服务已按捷兔 `.jet` 规范打包，源码在 `/home/sunz/AI/jet-packages/`：

| 包 | 端口 | 用途 |
|---|---|---|
| `VoiceTrace-1.0.0.jet` | 39300 | 分析后台（稿件/转写/跟读评分/音素诊断/计划） |
| `CosyVoice-1.0.0.jet` | 50000 | TTS 与音色（口播训练、行迹、VoiceTrace 三方共用） |

- 端口是对着 App 的默认值定的：`TtsEngine.DEFAULT_COSY_BASE` = `http://…:50000`；
  `SettingsActivity.showAnalysisPresets()` 里 39300 的条目就是给 `.jet` 包用的。
- CosyVoice 的接口约定是**老版** `/voices`、`/tts`（裸 PCM + `X-Sample-Rate`）、`/voice/add`、`/voice/delete`，
  不是 `api.py` 的 `/api/*`。改服务端时两边都要照顾到（`runtime/python/fastapi/server.py` 才是三端共用的那套）。

## 提词滚动速度（2026-12-04 重新标定，别随手改回去）

- 滑块（`seekBar`，0–100）→ 滚动速度 `pxPerSec = progress / 100 * MAX_SCROLL_DP_PER_SEC * density`，
  `MAX_SCROLL_DP_PER_SEC = 48f`（`TeleprompterActivity` 的 `companion object`，`TeleprompterOverlay` **复用这两个常量**，不要各写各的）。
- 标定口径：**滑块 50% = 24dp/s，正好是旧版滑块 10% 的速度**（旧版满格 240dp/s）。用户反馈「稍微一滑就太快」，
  所以把曲线整体压到 1/5：10% 才 4.8dp/s（几乎不动），100% 48dp/s（约 1.5 行/秒），够用不失控。
- 出厂默认 `DEFAULT_SPEED_PROGRESS = 50`（中等）。老用户 `speed` 偏好里存的是旧刻度值，**没有做迁移**：
  存的值会被当作新刻度直接生效（例如旧 30 → 现在 14.4dp/s，偏慢但可调）。
- 同一滑块在「朗读」模式下还决定 TTS 语速（`0.6 + p/100*0.8`，50% = 1.0 倍），这条映射没跟着压，它对应的是真人语速，不是滚动。

## 返回栈（2026-11 修过，别改回去）

- `HomeActivity` 是 `android:launchMode="singleTask"`：从桌面、其他 App、显式 `am start -n` 反复进入时只会复用同一个实例。原来用默认 `standard`，每拉起一次就叠一层一模一样的首页，表现为**要按两次（甚至更多次）返回才退出**。
- 其余 15 个内页全部 `android:launchMode="singleTop"`：快速双击首页入口不会再叠出两个相同页面（例如两个 `WarmupActivity`）。
- 这两条是有意为之，新增 Activity 时请沿用 `singleTop`（`HomeActivity` 保持 `singleTask`），不要为了"让 onNewIntent 更简单"去掉。

## 易踩的坑

- 训练类页面在 `onPause` 会停录音，**训练中不要 startActivity 跳页**，提词请用 `TeleprompterOverlay.show(activity, text)`。
- 设计上「练声计划」是服务端数据（PlanActivity 从 `/api/plans` 拉取），而 `WarmupActivity` 是本地固定内容，两者不是一回事，不要互相替换。
- `AudioMonitorEngine` 只在接了有线/USB/蓝牙耳机时启动监听，拔掉自动停——这是刻意的。
- 麦克风权限在页面里动态申请（`registerForActivityResult`），权限只在 `AndroidManifest.xml` 里声明是不够的。
- 机器路径问题优先怀疑 `local.properties` 里的 SDK 路径，再怀疑代码。
- **捷兔发现组件是内嵌源码，不是 AAR**：官方 `jetdesk-discovery-release.aar` 用 Kotlin 2.1 编译（metadata 2.1.0），本工程 Kotlin 1.9.22 读不了（`incompatible version of Kotlin`）。改成源码模块又会在离线构建时卡在 `extractDebugAnnotations`（缺 lint-gradle 31.2.2），所以直接把 24 个 `.kt` 放进 `app` 模块。内嵌后对组件做过四处小改：① `JetDeskDiscovery.kt` 两处 `session!!.token`（Kotlin 1.9 不做该智能转换）；② 新增 `sharedLoginAllowed`，`logout()` 后连在途刷新也不再"补共享登录"；③ `JetDeskSharedSession.read()` 先按契约取 `json` 列，拿不到游标再退化为不带 projection；④ 共享登录失败只打 `w` 日志，不打印 token。
- **同签名共享登录必须同时满足三件事**（缺一个就静默失败，表现是 `resolveContentProvider ... return null` 或 `cursor=null`）：
  1. 用 `signing/jetdesk-release.keystore` 签名（与社区 App 证书一致）；
  2. 清单声明 `<uses-permission android:name="cn.jetool.jetdesk.permission.READ_SESSION" />`；
  3. Android 11+ 包可见性：`<queries>` 里加社区包名（`com.jetdesk.community` / `cn.jetool.commune`）与两个 authority。
- 共享登录入口：`TeleprompterApp.adoptSharedLoginIfAllowed()` 在冷启动与设置页 `onResume` 调用；用户主动「退出登录」写 `jetdeskSharedLoginOptOut=true` 并跳过 `discovery.start()`，下次启动不会再借社区登录态；点「登录捷兔账号」会清掉该标记（组件登录页随后自动复用共享会话，不出现账号密码表单）。
- 设置页的「捷兔桌面联动」只允许出现：状态一行 + 登录 / 退出按钮。**不要**加社区地址、token、轮询间隔、探测超时、刷新发现、换模型配置这类开发者选项（组件文档的界面红线）。登录页用组件自带的 `JetDeskLoginActivity`，不要自己画。
  状态行在已登录时以「已登录：昵称」开头（`JetDeskBridge.SyncResult.userName`，取自 `session.user.displayName`：昵称 → 登录名 → id；
  这是 2026-12-04 加的，仍然只占那一行，没有新增控件）。
- 自动填充链路：`Connected.candidates` 里按名字（训练 / CosyVoice）/ 端口（39300 / 50000）挑出两个后端 → 写 `analysisBaseUrl`、`ttsBaseUrl`；再带社区 token 调 VoiceTrace 的 `GET /jetdesk/models` 取 `models.llm` → 写 `baseUrl/apiKey/model`。正在编辑的输入框不覆盖。
- ⚠️ **访问凭证只能用 `GET /vapi/user/user/info` 返回的 `data.token`（社区 JWT，三段 235 字符左右，5 天有效期），不能用同签名共享登录拿到的会话 token**（Casdoor JWE，五段 400+ 字符，几十分钟就过期）。2026-11-21 修的就是这个：`loginWithSharedSession` / `adoptSharedSessionIfNeeded` 现在统一走 `CommunityApi.userInfo()` 把会话换成 JWT 再落盘（`upgradeToCommunityJwt`），`SsoLoginManager.exchangeTicket` 换票后也再取一次 `user/info` 覆盖；`JetDeskDiscovery.isLoggedIn()` 只认三段 JWT，遇到旧版留下的五段会话直接清掉。**别再把 `discovery.session().token` 当成任意 token 用**——它不是长期凭证。
- ⚠️ **入口地址可能带 `/?key=xxx`**：`Connected.candidates` 的 `baseUrl` 会带访问口令 query。拼 `/jetdesk/models` 前必须先 `AnalysisClient.normalizeBase()`，否则变成 `http://host:39300?key=xx/jetdesk/models`，打到首页 HTML 上，表现为「HTTP 200 但 `JSONException`」。`JetDeskBridge.fetchLlm()` 已加这层规范化，失败原因也按 401（分「账号/机器不匹配」「登录过期」）与 404（桌面没下发）分开提示，别再统一报「桌面还没有下发」。
- **桌面大模型的前提**：`.jet` 的 `jdconfig.models.requires` 必须声明 `llm`，否则 `/jetdesk/models` 返回 404「这套后端还没有配置模型」。2026-11-21 已把 VoiceTrace 源码 `jetdesk/jdconfig` 改成 `["llm"]`，并基于 1.4.4 打出补丁包 `VoiceTrace-1.4.5.jet`（只改 requires + 版本号）；装到捷兔桌面并重启服务后，桌面才会把 LLM 推给容器，App 设置页才能自动回填。CosyVoice 包目前仍是 `[]`（它不需要 LLM）。
- **1.5.2（2026-11-21）**：ASR 改成「按请求选规格」——`/api/asr`（角色扮演聊天转写）默认走 `small + beam=1 + 关 VAD`，评分链路（`readalong/score`、`accent/analyze`、`coach/chunk`）仍用容器默认 `medium`，避免为聊天提速把评分口径改掉。服务端 `asr_service/app.py` 按 size 缓存多个模型（`loaded_models` 见 `/health`），规格不在白名单会回退默认。`.env` 新增 `CHAT_ASR_MODEL/CHAT_ASR_BEAM/CHAT_ASR_VAD/VT_ASR_THREADS`。另加可选 GPU 版：`.env` 里 `COMPOSE_PROFILES=asr-gpu` + `VT_ASR_URL=http://asr-gpu:8000` 启用，CUDA 运行库由 `app/asr_service/start_gpu.sh` 首次启动装进 `models/asr/cudalibs`（不进镜像）。
- ⚠️ **1.5.0（带台风训练的那版）打包时 `requires` 掉了，又变回 `[]`**：装 1.5.0 后 App「大模型」三项收不到回填、`/jetdesk/models` 返回 404「这套后端还没有配置模型」。已打 `VoiceTrace-1.5.1.jet`（内容与 1.5.0 完全一致，只把 `models.requires` 补成 `["llm"]`、版本号与 compose 的 `JETDESK_VERSION` 一起改成 1.5.1）。**以后每次出包前先 `grep requires` 确认，别只看源码**——`.jet` 里的 jdconfig 才是桌面读的那份。
- ⚠️ **角色扮演页（`RoleplayActivity`）是「一段一段说」，不是豆包式连续对话**（2026-11-21 按用户要求改的）：
  选场景 → 「开始对话」（AI 开场白读完就停）→ 点麦克风开始录音 → 说完整段再点「说完了，提交」→
  这一整段 WAV **一次性整段**上传 `/api/asr` 转写 → 文本发给 `/api/roleplay/{id}/turn` → 显示并（按「自动朗读」开关）朗读回复 → 停下等下一次手动点击。
  **不要**加回 `SILENCE_MS` 停顿断句、`NO_SPEECH_MS`、`continuous` 自动续听或「连续对话」开关；
  页面上只有「自动朗读 AI 回复」一个开关，右侧「每段手动提交」只是说明文字。单段录音上限 3 分钟（`MAX_RECORD_MS`），只做兜底，不参与断句。
- 音素诊断页（`AccentActivity`）页脚有一条**警告色**后台状态提示，由 `refreshBackendWarn()`（`onResume` 时刷新）控制三种状态：地址为空 → `accent_no_backend`；地址有值但 `AnalysisClient.health()` 探测失败 → `accent_backend_unreachable`（带地址与失败原因）；探测通过 → 隐藏。**只判断地址是否为空是不够的**（服务停了页面会显得一切正常），改这页时别把探测去掉、也别降级成普通提示色。
- 「当前正文」是三个 key 联动：`currentScriptId`（指向 `ScriptStore` 里的文稿）+ `lastText`（草稿兜底）。音素诊断/陪练/背词页都按 `currentScriptId → lastText` 的顺序取稿，所以「设为当前正文」必须同时写这两个 key（见 `MainActivity.loadScript` 与 `WarmupActivity.openAccentFor`）。
- **`ScriptsActivity` 有两类入口，别再用 `setResult + finish` 一刀切**：提词播报页用 `startActivityForResult` 打开（要拿 `EXTRA_NEW` / `EXTRA_SCRIPT_ID`），首页用 `startActivity` 直接打开（没人接结果）。后者若走 `setResult + finish`，表现就是「点新建文稿 / 设为当前文稿 → 直接退回首页，什么也没发生」。现在用 `callingActivity != null` 区分：有调用方回结果，没有就自己 `startActivity(MainActivity)`——新建传 `MainActivity.EXTRA_NEW_SCRIPT`，设为当前文稿则先写 `currentScriptId` + `lastText` 再进写稿页。

## 音色管理（2026-11-22 接入音色管理包 AAR）

App 里「列音色 / 试听 / 克隆 / 删除 / 选当前音色」全部来自 `app/libs/cosyvoice-voice-1.0.3.aar`
（源码与文档：`/home/sunz/.jiuwenswarm/agent/workspace/work/音色管理包/`，README 里有完整接口表与真机验收记录）。

- 依赖：`implementation(files("libs/cosyvoice-voice-1.0.3.aar"))`。**不要**写成 maven 坐标（没发布到任何仓库），
  换版本时把 aar 一起替换并改这里的文件名。库 minSdk 21、零第三方依赖，清单会合并进 `INTERNET` + `ACCESS_NETWORK_STATE`；
  明文 HTTP 本工程本来就放开了（`usesCleartextTraffic` + `network_security_config`），不需要额外改。
- **`VoiceCenter.kt` 是唯一接入点**，规则只有两条：
  1. 地址以 `settings.ttsBaseUrl` 为准（可以带 `/?key=xxx`，由库拆成基址 + `X-Access-Key`）。改动地址后必须调
     `VoiceCenter.saveAddress()` / `applyAddress()`，库内地址才会跟着变；App 里没存过地址时**不要**钉默认值，
     交给库的「内置默认 + 局域网发现」兜底。
  2. 当前音色以 `settings.ttsVoice` 为准，统一走 `VoiceCenter.setCurrentVoice()`（同时写库与偏好两份）。
     库自己还有一份 `cosyvoice_sdk` 偏好，**别绕过 VoiceCenter 直接写它**。
- `TtsEngine.synthesize()` 的 cosyvoice 分支现在走 `VoiceCenter.synthesizeToFile()`（库的 `speakSync` + `toWavBytes()`）：
  长文本由库按 300 字分句、采样率取响应头、默认 `stream=0`（`stream=1` 会 1.84 倍速、音调发尖）。系统 TTS 分支没动。
- `VoiceActivity`（首页「🎤 音色管理」/ 设置页「音色管理」进入）：地址保存与自动发现、音色列表（当前/内置/克隆标记）、
  试听（可停）、设为当前、删除（二次确认，内置不给入口）、克隆（页内 `AudioRecord` 16k 单声道 WAV + 逐字文本）。
  克隆录音写在 `cacheDir/voice/`，不占用户录音目录。
- 设置页只展示「当前音色」并提供跳转，改音色一律去音色页；`onResume` 会回读一次地址/引擎，避免 `onPause` 保存时把旧值写回去。
- 跟读页的音色下拉：原来 `currentVoice()` 根本没人用（选了不生效），现在选中即写 `ttsVoice`，生成示范音前也会再落一次。

### 接这个包踩到的坑（别再踩）

- ⚠️ **库的「自动发现」要服务端有 `/api/discover`**。本机这套 50000 端口的老服务（`/voices`、`/tts`、`/voice/add`、`/voice/delete`）
  **没有** `/api/discover`，所以 `discover()` 一定失败；App 侧本来就靠捷兔桌面下发/手填地址，这没问题，
  但别指望「自动发现」能找到它。给用户的表现是「局域网里没找到可用的声音克隆服务」。
- ⚠️ **发现失败时库仍会返回兜底地址（`CosyVoiceEndpoint.SOURCE_DEFAULT`）**，那不是找到服务。
  音色页据此判断：`SOURCE_DEFAULT` 只提示、不落库，否则会把错地址钉死。
- ⚠️ 克隆音色服务端返回的 `type` 仍是 `builtin`（只有 `deletable=true`），**内置/克隆一律按 `deletable` 判定**。
- ⚠️ 服务端会把音色名里「字母数字与 `-` `_`」以外的字符全丢掉，所以页面先校验名字，避免克隆完 id 变了。
- `ttsBaseUrl` 现在保留 `?key=`，但同步给 VoiceTrace 后台时必须 `CosyVoiceClient.normalizeBase()`（后台不吃 query）。
- 库的所有异步回调都在主线程；`speakSync/listSync` 是阻塞的，只能在子线程调（`TtsEngine` 的调用方本来就是工作线程）。
