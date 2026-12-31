#!/bin/sh
# DYTV 诊断日志采集：设备信息 + 应用日志 + logcat，打包成一个目录/压缩包。
# 用法：
#   sh tools/adb-debug.sh                          # 输出到 dytv-debug-时间戳/
#   sh tools/adb-debug.sh /tmp/dytv-log            # 指定输出目录
#   DYTV_TOKEN=<t参数> sh tools/adb-debug.sh       # 额外导出 /api/log 与 /api/crash
set -u

PKG="com.xzjgitgit.dytv"
OUT="${1:-dytv-debug-$(date +%Y%m%d-%H%M%S)}"
TOKEN="${DYTV_TOKEN:-${2:-}}"
LOG="/sdcard/Android/data/$PKG/files/logs/dytv.log"

if ! command -v adb >/dev/null 2>&1; then
    echo "未找到 adb，请先安装 Android SDK Platform-Tools 并加入 PATH" >&2
    exit 1
fi

mkdir -p "$OUT"
echo "输出目录: $OUT"

adb shell getprop > "$OUT/device.txt" 2>&1 || true
adb shell dumpsys package "$PKG" > "$OUT/package.txt" 2>&1 || true
adb shell dumpsys display > "$OUT/display.txt" 2>&1 || true
adb shell dumpsys media.codec > "$OUT/media-codec.txt" 2>&1 || true
adb shell dumpsys media.player > "$OUT/media-player.txt" 2>&1 || true
adb shell ip addr > "$OUT/network.txt" 2>&1 || true
adb shell ip route >> "$OUT/network.txt" 2>&1 || true

# 部分 Android 5.1 电视外部目录不可写，日志回退到内部目录；优先尝试 pull / run-as。
if adb shell "[ -f $LOG ]" >/dev/null 2>&1; then
    adb pull "$LOG" "$OUT/dytv.log" >/dev/null 2>&1 || adb shell cat "$LOG" > "$OUT/dytv.log" 2>/dev/null || true
else
    adb shell run-as "$PKG" cat files/logs/dytv.log > "$OUT/dytv.log" 2>/dev/null || true
fi

# 应用私有目录不可读时，用电视端扫码地址中的令牌走 /api/log 与 /api/crash 获取。
if [ -n "$TOKEN" ] && command -v curl >/dev/null 2>&1; then
    TV_IP="${DYTV_TV_IP:-$(adb shell ip route 2>/dev/null | awk '$1=="default"{print $3; exit} $0 ~ /src /{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}')}"
    BASE=""
    if [ -n "$TV_IP" ]; then
        for p in 8899 8900 8901 8902 8903 8904 8905 8906 8907 8908 8909; do
            if curl -fsS -m 2 "http://$TV_IP:$p/api/status?t=$TOKEN" >/dev/null 2>&1; then
                BASE="http://$TV_IP:$p"
                break
            fi
        done
    fi
    if [ -n "$BASE" ]; then
        curl -fsS -m 5 "$BASE/api/log?lines=400&t=$TOKEN" > "$OUT/dytv.log" 2>/dev/null || true
        curl -fsS -m 5 "$BASE/api/crash?t=$TOKEN" > "$OUT/crash.txt" 2>/dev/null || true
        echo "已从局域网服务导出 dytv.log 与 crash.txt（电视 $TV_IP）"
    else
        echo "警告：未能用 DYTV_TOKEN 连接局域网服务，请确认服务已开启且令牌为最新" >&2
    fi
else
    echo "提示：设置 DYTV_TOKEN=<电视「手机遥控与投屏」页地址中的 t= 参数> 可额外导出应用诊断日志" >&2
fi

# 日志 tag 与 Diag/Log 实际输出保持一致（Diag 会给 tag 自动加 dytv- 前缀）。
LOG_TAGS="dytv-player dytv-feed dytv-crash dytv-login dytvlogin dytv-actions dytv-live dytv-im dytv-img dytv-http dytv-account dytv-search dytv-watch dytv-follow-live dytv-follow-feed dytv-app AndroidRuntime"
adb logcat -d -v threadtime -s $LOG_TAGS > "$OUT/logcat.txt" 2>&1 || true

if command -v tar >/dev/null 2>&1; then
    tar -czf "$OUT.tar.gz" "$OUT" 2>/dev/null || true
    echo "已打包: $OUT.tar.gz"
fi
echo "完成。请把整个目录或压缩包发给开发者。"
