# HyperOS Brightness

面向 HyperOS 4 / Android 17 的 LSPosed 视频亮度修复模块。

## 解决的问题

部分 HyperOS 4 版本会把视频窗口的临时亮度覆盖保留到桌面或其他应用，导致：

- 视频内亮度很低，返回桌面后屏幕仍然很暗；
- 调整视频亮度时，控制中心亮度条跟着变化；
- 视频显示 50%，控制中心却显示接近满格；
- 第二次进入视频应用后，退出时无法正确恢复系统亮度。

模块将视频窗口亮度与系统持久亮度解耦。视频内仍可使用应用自己的临时亮度，退出
视频或切换到其他应用后，恢复控制中心最后设置的系统亮度。

## 当前行为

- 视频窗口调节亮度时，不修改控制中心的系统亮度值。
- 视频播放期间，实际屏幕采用视频窗口的临时亮度。
- 手动拖动控制中心亮度条后，立即由控制中心接管实际亮度。
- 返回桌面或切换应用时，恢复控制中心保存的系统亮度。
- 推荐作用域仅为“系统框架 / System Framework”（包名 `android`）。

## 兼容性

当前主要针对 Android 17 与 HyperOS 4 的亮度请求结构开发，并在 Redmi K40
（`alioth`）第三方 ROM 上验证。不同 ROM 版本的内部类和方法可能不同。

## 安装

1. 从 Releases 下载 APK，或自行构建。
2. 安装 APK 并打开一次。
3. 在 LSPosed 中启用模块。
4. 接受推荐的“系统框架”作用域；若无推荐项，手动勾选“系统框架”。
5. 重启手机。

不要勾选视频应用、桌面或 SystemUI 作为作用域。

## 构建

需要 JDK 17 和 Android SDK 35：

```powershell
$env:ANDROID_HOME = "C:\path\to\android-sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:JAVA_HOME = "C:\path\to\jdk-17"

.\gradlew.bat assembleDebug
```

产物位于：

```text
app/build/outputs/apk/debug/app-debug.apk
```

## 调试

模块日志以 `HyperOSBrightnessHook:` 开头：

```powershell
adb logcat -c
adb logcat -s LSPosed-Bridge:I
```

`tools/capture-brightness.ps1` 可用于收集一次亮度复现日志。日志和诊断文件默认被
Git 忽略，不会上传到仓库。

