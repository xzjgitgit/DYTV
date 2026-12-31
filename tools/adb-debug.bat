@echo off
setlocal EnableDelayedExpansion
rem DYTV 诊断日志采集（Windows）
rem 用法：tools\adb-debug.bat [输出目录] [令牌]
rem       或设置 DYTV_TOKEN=<电视「手机遥控与投屏」页地址中的 t= 参数>
set PKG=com.xzjgitgit.dytv
set OUT=%~1
if "%OUT%"=="" set OUT=dytv-debug
set TOKEN=%DYTV_TOKEN%
if not "%~2"=="" set TOKEN=%~2
set "TV_IP=%DYTV_TV_IP%"
if not defined TV_IP for /f "tokens=9" %%a in ('adb shell ip route ^| findstr /c:"src "') do set "TV_IP=%%a"
set LOG=/sdcard/Android/data/%PKG%/files/logs/dytv.log

where adb >nul 2>nul
if errorlevel 1 (
    echo 未找到 adb，请先安装 Android SDK Platform-Tools 并加入 PATH
    exit /b 1
)

if not exist "%OUT%" mkdir "%OUT%"
echo 输出目录: %OUT%

adb shell getprop > "%OUT%\device.txt" 2>&1
adb shell dumpsys package %PKG% > "%OUT%\package.txt" 2>&1
adb shell dumpsys display > "%OUT%\display.txt" 2>&1
adb shell dumpsys media.codec > "%OUT%\media-codec.txt" 2>&1
adb shell dumpsys media.player > "%OUT%\media-player.txt" 2>&1
adb shell ip addr > "%OUT%\network.txt" 2>&1
adb shell ip route >> "%OUT%\network.txt" 2>&1

adb pull "%LOG%" "%OUT%\dytv.log" >nul 2>&1
if errorlevel 1 adb shell cat %LOG% > "%OUT%\dytv.log" 2>nul

if not "%TOKEN%"=="" (
    if defined TV_IP (
        for %%p in (8899 8900 8901 8902 8903 8904 8905 8906 8907 8908 8909) do (
            if not defined DYTV_BASE (
                curl -fsS -m 2 "http://!TV_IP!%%p/api/status?t=!TOKEN!" >nul 2>&1
                if not errorlevel 1 set "DYTV_BASE=http://!TV_IP!%%p"
            )
        )
    )
    if defined DYTV_BASE (
        curl -fsS -m 5 "!DYTV_BASE!/api/log?lines=400&t=!TOKEN!" > "%OUT%\dytv.log" 2>nul
        curl -fsS -m 5 "!DYTV_BASE!/api/crash?t=!TOKEN!" > "%OUT%\crash.txt" 2>nul
        echo 已从局域网服务导出 dytv.log 与 crash.txt
    ) else (
        echo 警告：未能用令牌连接局域网服务，请确认服务已开启且令牌为最新
    )
) else (
    echo 提示：设置 DYTV_TOKEN=电视「手机遥控与投屏」页地址中的 t= 参数 可额外导出应用诊断日志
)

rem 日志 tag 与 Diag/Log 实际输出保持一致（Diag 会给 tag 自动加 dytv- 前缀）
adb logcat -d -v threadtime -s dytv-player dytv-feed dytv-crash dytv-login dytvlogin dytv-actions dytv-live dytv-im dytv-img dytv-http dytv-account dytv-search dytv-watch dytv-follow-live dytv-follow-feed dytv-app AndroidRuntime > "%OUT%\logcat.txt" 2>&1

powershell -NoProfile -Command "Compress-Archive -Path '%OUT%' -DestinationPath '%OUT%.zip' -Force" >nul 2>&1
echo 完成。请把整个目录或 %OUT%.zip 发给开发者。
endlocal
