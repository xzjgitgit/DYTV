# DYTV 调试日志

应用会自动写诊断日志，方便定位起播慢、卡住、闪退和登录问题。日志只记录播放器状态、CDN host、错误码、设备信息，不记录 Cookie、URL 参数或登录令牌。

## 日志位置

日志落盘在应用私有目录，超过 1MB 自动轮转，重复错误自动节流；在部分 Android 5.1 电视上
外部目录不可写时会回退到内部目录，`adb shell` 无法直接读取。推荐按需通过局域网服务调用：

```sh
curl "http://<电视IP>:8899/api/log?lines=200&t=<令牌>"   # 最近运行日志
curl "http://<电视IP>:8899/api/crash?t=<令牌>"           # 最近一次崩溃堆栈
```

令牌获取：在电视打开「手机遥控与投屏」页，二维码下方地址中的 `t=` 参数即为本次访问令牌（也可在
「我的 → 设置 → 局域网服务」选择「更换令牌并开启」重置）。未带令牌或令牌错误会返回 `401`。
同一设置页可完全关闭局域网服务，关闭后不监听 8899–8909 端口，日志仍由应用自身写入。

## 最快方式：运行采集脚本

电脑安装 [Android SDK Platform-Tools](https://developer.android.com/studio/releases/platform-tools) 后，电视打开 ADB 调试并连上电脑。

Linux / macOS：

```bash
sh tools/adb-debug.sh
# 或指定输出目录
sh tools/adb-debug.sh /tmp/dytv-log
# 传入令牌以额外导出应用诊断日志与崩溃堆栈
DYTV_TOKEN=<令牌> sh tools/adb-debug.sh /tmp/dytv-log
```

Windows：

```bat
tools\adb-debug.bat
tools\adb-debug.bat dytv-debug <令牌>
```

脚本会收集：

- `dytv.log`：应用自身诊断日志（提供令牌时优先从 `/api/log` 导出）
- `crash.txt`：最近一次崩溃堆栈（提供令牌时从 `/api/crash` 导出）
- `logcat.txt`：播放器 / 推荐流 / 登录 / 点赞评论关注 / 直播 / 私信 / 崩溃等模块 logcat（tag 见下文）
- `device.txt`、`package.txt`、`display.txt`、`media-codec.txt`、`media-player.txt`、`network.txt`：设备、屏幕、解码器与网络信息

把生成的目录或压缩包发到 Issue 即可。

## 手动命令

1. 连接电视（网络调试）：

```bash
adb connect 电视IP:5555
adb devices
```

2. 清空旧日志并复现问题：

```bash
adb logcat -c
# 在电视上操作：切换视频、等待转圈、扫码登录等
```

3. 导出：

```bash
adb logcat -d -v threadtime -s dytv-player dytv-feed dytv-crash dytv-login dytvlogin dytv-actions dytv-live dytv-im dytv-img dytv-http dytv-account dytv-search dytv-watch dytv-follow-live dytv-follow-feed dytv-app dytv-update AndroidRuntime > logcat.txt

curl "http://192.168.2.4:8899/api/log?t=<令牌>" > dytv.log

adb shell getprop > device.txt
adb shell dumpsys media.codec > media-codec.txt
adb shell dumpsys media.player > media-player.txt
```

应用私有目录对 `adb shell` 不可读，因此诊断日志优先通过带令牌的 `/api/log` 获取；若应用一打开就闪退导致 HTTP 服务不可用，或局域网服务已关闭，则以 `logcat.txt` 为准。

4. 实时看日志（复现时用）：

```bash
adb logcat -v threadtime -s dytv-player dytv-feed dytv-crash dytv-login dytvlogin dytv-actions dytv-live dytv-im dytv-img dytv-http dytv-account dytv-search dytv-watch dytv-follow-live dytv-follow-feed dytv-app dytv-update AndroidRuntime
```

## 重点日志

| 关键字 | 说明 |
| --- | --- |
| `open idx=... host=...` | 开始加载某个 CDN host 的第几个候选地址 |
| `state=buffering / state=ready` | 播放器缓冲、进入可播放状态 |
| `first-frame elapsed=...` | 从开始加载到真正出首帧的耗时 |
| `startup-watchdog` | 起播长时间无进展 |
| `rebuffer-watchdog` | 播放中重新缓冲长时间无进展 |
| `first-frame-watchdog` | READY 但迟迟没有画面 |
| `error=... host=...` | ExoPlayer 错误码和出问题的 host |
| `software-decoder` | 当前使用了软件解码 |

反馈时请附上：电视型号、系统版本、复现步骤、`dytv.log` 和 `logcat.txt`。
