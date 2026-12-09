param(
    [string]$OutputDirectory = "captures"
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$outputPath = Join-Path $projectRoot $OutputDirectory
New-Item -ItemType Directory -Force -Path $outputPath | Out-Null

$deviceState = adb get-state
if ($deviceState -ne "device") {
    throw "没有检测到已授权的 ADB 设备。"
}

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$propsPath = Join-Path $outputPath "device-$timestamp.txt"
$logPath = Join-Path $outputPath "brightness-$timestamp.log"

$props = [ordered]@{
    model = adb shell getprop ro.product.model
    device = adb shell getprop ro.product.device
    android_release = adb shell getprop ro.build.version.release
    sdk = adb shell getprop ro.build.version.sdk
    build_id = adb shell getprop ro.build.display.id
    mi_os_name = adb shell getprop ro.mi.os.version.name
    mi_os_version = adb shell getprop ro.mi.os.version.incremental
    bilibili_version = adb shell dumpsys package com.bilibili.app.in |
        Select-String -Pattern "versionName=" |
        Select-Object -First 1
}

$props.GetEnumerator() |
    ForEach-Object { "{0}={1}" -f $_.Key, $_.Value } |
    Set-Content -LiteralPath $propsPath -Encoding utf8

Write-Host "日志会写入：$logPath"
Write-Host "请在 60 秒内依次操作："
Write-Host "1. 进入 B 站，打开暗视频并把亮度拉高。"
Write-Host "2. 连续退出到桌面两次。"
Write-Host "3. 切换另一个普通 App 再返回桌面。"
Write-Host "4. 保持手机亮屏直到脚本结束。"

$logcat = Start-Process adb -ArgumentList @(
    "logcat",
    "-v",
    "threadtime",
    "-s",
    "LSPosed-Bridge:I",
    "AndroidRuntime:E"
) -RedirectStandardOutput $logPath -PassThru -WindowStyle Hidden

try {
    Start-Sleep -Seconds 60
} finally {
    if (-not $logcat.HasExited) {
        Stop-Process -Id $logcat.Id
    }
}

Write-Host "已保存："
Write-Host "  $propsPath"
Write-Host "  $logPath"

