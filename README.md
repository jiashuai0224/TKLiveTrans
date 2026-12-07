# TKLiveTrans — TikTok Live Translator prototype

当前交付是**第一阶段源码原型**，不是可直接安装的 APK。目标 TikTok：国际版 48.0.4，包名 `com.zhiliaoapp.musically`。

## 已从用户提供的 .apks 静态确认的内容

- 包内 `base.apk` 字符串包含版本 `48.0.4` 和包名 `com.zhiliaoapp.musically`。
- 发现直播 Activity：`com.ss.android.ugc.aweme.live.LivePlayActivity`。
- 发现直播播放 Fragment：`com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment`。
- 发现直播容器 Fragment：`com.bytedance.android.livesdk.LiveRoomFragment`。
- 发现播放器类：`com.ss.ttvideo.TTKPlayerV2`。
- `.apks` 中包含 `split_df_live_cast`、`split_df_live_cmaf`、`split_df_live_p2p`、`split_df_live_quic`、`split_df_live_rtmglobal` 等直播相关 split。

这些是静态包分析结果，不代表已在真机验证 Hook 点，也不能据此断定 TikTok 允许 Android Playback Capture。

## 原型做什么

- 在 TikTok 进程中 Hook `Instrumentation.callActivityOnResume/Pause`，识别 `LivePlayActivity` 前后台变化。
- 尝试 Hook `LivePlayFragment` 的 `onResume/onPause/onReveal/onConceal/startRoom/endRoom`。
- 尝试 Hook `LiveRoomFragment` 的 `onResume/onPause/setup`。
- 将检测事件通过显式包广播发送给配套 APK。
- 配套 APK 展示最近一次检测事件。

## 构建

使用 Android Studio 打开项目根目录。安装 Android SDK 35、JDK 17。构建 `app` 的 debug APK。依赖 Xposed API 82（编译期依赖）。

安装 APK 后，在 LSPosed 中启用 TKLiveTrans，并将作用域勾选为 TikTok，然后重启 TikTok。

## 下一步

1. 在真机上查看 LSPosed 日志，验证 Activity / Fragment Hook 是否命中。
2. 记录滑动到下一位主播时触发的事件顺序，并定位 roomId 字段。
3. 单独制作 MediaProjection + AudioPlaybackCapture 诊断流程，确认 TikTok 播放音频是否允许被系统捕获。
4. 如果系统捕获被 TikTok 禁止，再基于播放器链路评估进程内 PCM Hook；静态字符串 `TTKPlayerV2` 还不足以确定可用的 PCM 回调。
5. 音频通路稳定后再接入离线/免费优先 ASR 与翻译服务、字幕 UI。

## 重要限制

目前没有音频采集、语音识别、翻译、悬浮字幕功能。Fragment 方法 Hook 是基于静态字符串线索的候选点，必须通过目标设备运行日志验证。不要将本原型当作已完成的直播翻译工具。
