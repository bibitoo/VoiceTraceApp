# SpeakCoach · 口播训练

Android 口播 / 说话训练 App。练气息、练节奏、练镜头感：提词跟读、逐字评分、数字人循环播报，
支持本地 TTS 与 CosyVoice 声音克隆（v2 / v3）双引擎。

## 功能

| 模块 | 说明 |
|---|---|
| **提词播报** | 按句/按段滚动提词，可跟读或纯播报；速度与字号可调 |
| **跟读评分** | 用克隆音色合成示范音，录一遍后逐字打分：准确度 / 完整度 / 流利度 / 节奏 / 音量 |
| **数字人播报** | 选多篇文稿，数字人按顺序循环播报；支持**暂停 / 继续**（继续从当前这句重念），可让大模型每轮重新整理文稿 |
| **角色扮演** | 整段手动录音提交，适合对白与情景练习 |
| **训练计划** | 计划创建、执行跟踪、打卡统计 |
| **基础练声 / 背诵训练** | 气息、口部操、背诵辅助 |
| **音色管理** | 走 `cosyvoice-voice` AAR：列出 / 试听 / 克隆 / 删除音色，支持局域网自动发现服务 |

## 技术栈

- Kotlin 1.9.22 + AGP 8.2.2，`compileSdk`/`targetSdk` 34，`minSdk` 26，单 `:app` 模块，XML Views
- TTS 双引擎：系统 `TextToSpeech` ↔ CosyVoice（HTTP `/tts`、`/voices`、`/voice/*`）
- 声音克隆：`app/libs/cosyvoice-voice-1.0.3.aar`（`VoiceCenter` 是唯一接入层，统一地址与当前音色）
- 跟读评分：VoiceTrace HTTP 服务（`/score` 等）
- 无第三方 DI / 无 Retrofit：OkHttp + 手写 JSON，UI 全代码构建（`UiKit`）

## 构建

```bash
# 依赖已缓存，可离线构建
./gradlew assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

JDK 17 必需；Android SDK 路径见 `local.properties`（机器相关，不进仓库）。

## 服务地址

App 里「设置 → 语音合成」或「音色管理」页可填 CosyVoice 服务地址，默认
`http://192.168.0.14:50000`（局域网）。服务端见 CosyVoice 仓库的
`runtime/python/fastapi/server.py`：`/voices`、`/tts`、`/voice/add`、`/voice/delete`，
另有 `/` 网页试音台与 `/api/*`（桌面 MCP）。

## 说明

- UI 文案为中文（面向中文口播训练场景），代码标识符为英文。
- 本仓库历史名 `VoiceTraceApp`，与跟读评分服务（VoiceTrace）同源；App 本身叫 **SpeakCoach · 口播训练**。
