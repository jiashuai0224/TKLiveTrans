# TKLiveTrans — TikTok Live Translator

面向 TikTok 国际版 48.0.4 的 Android + LSPosed 直播字幕工具。

## 当前版本能力

- 在 Android 10+ 上尝试通过 MediaProjection / AudioPlaybackCapture 捕获直播播放音频。
- 使用 Groq Whisper large-v3 自动识别语种，再通过 Google 翻译接口翻译为简体中文。
- 通过独立悬浮窗显示字幕，可拖动位置；原文默认隐藏，字幕外观在 APP 内设置。
- 每次新识别结果直接覆盖上一条原文；新翻译到达后覆盖上一条中文，不累积保存字幕历史。
- 没有可显示的翻译时隐藏字幕文字，不在直播画面上显示“等待识别”“过滤音乐”等状态提示。
- 识别环节采用人声优先提示词、简单音频特征门控和 Whisper 片段置信度过滤，尽量减少背景音乐/歌词误识别。

## 重要限制

- 当前识别仍是 Groq Whisper 云端分段识别（约 4 秒音频片段），不是手机本地真正流式识别；需要网络和用户自己的 Groq API Key。
- 音乐/歌词过滤属于启发式抑制，不是人声与音乐的可靠分离。主播和歌声重叠时仍可能误识别歌词。
- AudioPlaybackCapture 是否能捕获 TikTok 的声音取决于 Android 系统与目标应用的音频策略，必须在目标手机实测。
- LSPosed Hook 的直播页面检测点仍需在 TikTok 48.0.4 真机验证；它不等于音频捕获成功。
- 当前 APK 是调试构建，尚未完成对所有 Android 设备的兼容性验证。

## 构建

GitHub Actions 工作流 **Build TKLiveTrans APK** 使用 JDK 17、Android SDK 35 和 Gradle 8.7 构建 debug APK，并上传为 `TKLiveTrans-debug-apk` 工件。

## 安装与使用

1. 安装 APK。
2. 在 LSPosed 中启用 TKLiveTrans，并将 TikTok 加入作用域。
3. 在 APP 中配置 Groq API Key（不要把密钥发给他人或贴到公开截图）。
4. 允许悬浮窗权限；开始识别时按系统提示授权屏幕/音频捕获。
5. 显示悬浮字幕后打开 TikTok 直播间。字幕只呈现识别到的主播语音翻译内容。
