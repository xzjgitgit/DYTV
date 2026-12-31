package com.xzjgitgit.dytv.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

import com.xzjgitgit.dytv.App;
import com.xzjgitgit.dytv.model.Aweme;
import com.xzjgitgit.dytv.net.DouyinApi;
import com.xzjgitgit.dytv.ui.widget.RoundFrame;
import com.xzjgitgit.dytv.util.Async;
import com.xzjgitgit.dytv.util.Diag;
import com.xzjgitgit.dytv.util.Images;
import com.xzjgitgit.dytv.util.PlayRoute;
import com.xzjgitgit.dytv.util.PlaybackMemory;
import com.xzjgitgit.dytv.util.VideoCache;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** 全屏视频页：Media3 ExoPlayer (TextureView 无感切集预热 + SimpleCache) + 自动隐藏控制层。 */
public class VideoPage extends FrameLayout {
    public interface Listener {
        void onProgress(VideoPage page, long positionMs, long durationMs);
    }

    public interface Actions {
        void onLike();
        default void onFollow() {}
        void onCollect();
        void onComments();
        void onShare();
        void onProfile();
        void onControls();
        void onPlaybackSettings();
        void onDanmakuSettings();
        void onSeek(int seconds);
        void onPlayPause();
        void onReplay();
        void onRotate();
        void onToggleFullscreen();
        void onExitToNavigation();
        void onPlaybackError(Aweme a);
        void onVideoPlaying();
        default void onQueuedNextAutoAdvanced(String mediaId, long oldPosMs) {}
        void onChromeHidden();
        void onChromeVisibilityChanged(boolean visible);
    }

    /** 抖音原生标志点赞红与收藏金星色。 */
    public static final int DOUYIN_RED = 0xFFFE2C55;
    public static final int DOUYIN_GOLD = 0xFFFACE15;

    private static final long CHROME_TIMEOUT_MS = 4500L;
    private static final long INFO_PREVIEW_TIMEOUT_MS = 4500L;
    private static final long LONG_LOADING_DELAY_MS = 1500L;
    /** 起播首次零流量死链快检窗口；若完全无字节返回则立即切源，有数据增长则按 STARTUP_WATCHDOG_MS 续期。 */
    private static final long STARTUP_FAST_FAIL_MS = 4500L;
    private static final long STARTUP_WATCHDOG_MS = 5500L;
    private static final long STARTUP_MAX_WAIT_MS = 25000L;
    /** 已起播后重新缓冲：真实字节与缓冲时长均无有效进展时才换源。 */
    private static final long REBUFFER_WATCHDOG_MS = 8500L;
    /** READY 但迟迟不出首帧（解码器/TextureView 异常）的兜底。 */
    private static final long FIRST_FRAME_WATCHDOG_MS = 8000L;
    private static final long MIN_BYTE_PROGRESS = 96L * 1024L;
    private static final long MIN_BUFFER_MS_PROGRESS = 1500L;
    /** 抖音 Web 时间轴弹幕按 32 秒分片，播放至分片末尾前 8 秒自动预取下一分片。 */
    private static final long DANMAKU_SEGMENT_MS = 32000L;
    private static final long DANMAKU_PREFETCH_AHEAD_MS = 8000L;

    /** 双解码器预热自适应开关：旧平台/低内存禁用；后台预热失败或软解降级仅在本会话降级，重启进程后重新探测。 */
    private static boolean standbyDecoderAllowed = true;
    private static int standbyDecoderErrors = 0;
    private static String standbyDisabledDecoder = "";
    private static String standbyDisabledReason = "";

    private static void disableStandbyForSession(String reason, String decoderName) {
        standbyDecoderAllowed = false;
        standbyDisabledReason = reason == null ? "" : reason;
        if (decoderName != null && !decoderName.isEmpty()) standbyDisabledDecoder = decoderName;
        Diag.w("player", "standby-disabled-session reason=" + standbyDisabledReason
                + " decoder=" + standbyDisabledDecoder);
    }

    /** 双播放器预热：新平台且非低内存设备默认开启，旧平台/低内存禁用；失败只本会话降级，不写持久开关。 */
    public static boolean canUseStandbyDecoder() {
        if (!standbyDecoderAllowed || App.isLegacyPlatform() || App.isLowRamDevice()) return false;
        return App.get() != null;
    }

    public Aweme item;
    private String lastDecoderName = "";
    private final SurfaceView surfaceView;
    /** 双解码预热/新平台直接创建；单页老机仅在用户手动旋转画面时按需创建。 */
    private TextureView textureView;
    /** 老机懒创建的 TextureView 一旦启用就固定走它，避免 SurfaceView/TextureView 反复切换引发硬解重配卡顿。 */
    private boolean keepTextureSurface;
    private final ProgressBar spinner;
    private final LinearLayout centerControls;
    private final FrameLayout centerToggle;
    private final IconView centerToggleIcon;
    private long seekPreviewPos = -1L;
    private boolean centerOkDown;
    private boolean centerOkRepeated;
    private boolean chromeBackDown;
    private final TextView author;
    private final TextView qualityBadge;
    private final TextView desc;
    private final TextView meta;
    private final AvatarRailButton avatarButton;
    private final DouyinRailButton followLabel;
    private final DouyinRailButton diggLabel;
    private final DouyinRailButton collectLabel;
    private final DouyinRailButton commentLabel;
    private final DouyinRailButton shareLabel;
    private final DouyinRailButton moreLabel;
    private final LinearLayout rightRail;
    private final List<View> controlButtons = new ArrayList<>();

    private int rotationDegrees = 0;
    private int videoW = 0, videoH = 0;
    private final TextView time;
    private TextView errorTitle;
    private TextView errorHint;
    private final LinearLayout bottomText;

    private final SeekLine seek;
    private final View errorBox;
    private final DanmakuView danmaku;
    private final List<DouyinApi.DanmakuEntry> timelineDanmaku = new ArrayList<>();
    private final Set<String> loadedDanmakuIds = new HashSet<>();
    private final Set<Integer> loadedDanmakuBuckets = new HashSet<>();
    private final Set<String> emittedDanmakuKeys = new HashSet<>();
    private final ArrayDeque<String> recentDanmakuTexts = new ArrayDeque<>(8);
    private int danmakuCursor;
    private long lastDanmakuMediaPos = -1L;
    private long danmakuServerTotal = -1L;
    private long danmakuGeneration;

    private ExoPlayer player;
    private List<String> urls = new ArrayList<>();
    private int urlIndex = 0;
    private String queuedNextId = "";
    private Aweme queuedNextAweme;
    private List<String> queuedNextUrls;
    private boolean prepared;
    private volatile boolean playingState;
    private boolean renderedFirstFrame;
    private boolean firstFrameReported;
    private boolean failed;
    private boolean wantPlay;
    private boolean userPaused;
    private boolean standbyMode;
    private boolean detailRefreshed;
    private boolean auto4kDowngraded;
    private int playbackRebuffers;
    private long itemGeneration;
    private long restorePosition;
    private boolean released;
    private long attemptStarted;
    private final AtomicLong transferredBytes = new AtomicLong();
    /** 首屏 HTTP 等待期预建、尚未 prepare 的 ExoPlayer，交货时直接复用，省掉主线程约 230ms 构造。 */
    private ExoPlayer warmPlayer;
    private long lastStartupBytes;
    private long lastBufferedPosition;
    private long rebufferStartBytes;
    private long rebufferStartPosition;
    private long lastTickSec = -1;
    private boolean tickerRunning;
    private boolean chromeVisible = false;
    private boolean navigationOpen = false;
    private boolean infoPreviewVisible = false;
    private boolean topBarVisible = false;
    private boolean spinnerScheduled;
    public boolean liked;
    public boolean collected;

    private Listener listener;
    private Actions actions;
    private Runnable ended;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideChromeTask = () -> {
        if (chromeVisible && !userPaused && wantPlay) hideChrome();
    };
    private final Runnable hideInfoPreviewTask = () -> {
        if (infoPreviewVisible && !chromeVisible && !userPaused) hideInfoPreview();
    };
    private final Runnable delayedSpinner = this::showDelayedSpinner;

    private void scheduleLoadingSpinner() {
        if (released || standbyMode || !wantPlay || failed
                || spinnerScheduled || spinner.getVisibility() == VISIBLE) return;
        spinnerScheduled = true;
        handler.postDelayed(delayedSpinner, LONG_LOADING_DELAY_MS);
    }

    private void showDelayedSpinner() {
        spinnerScheduled = false;
        if (released || standbyMode || !wantPlay || failed) return;
        if (!renderedFirstFrame || (player != null && player.getPlaybackState() == Player.STATE_BUFFERING)) {
            spinner.setVisibility(VISIBLE);
        }
    }

    private void hideLoadingSpinner() {
        spinnerScheduled = false;
        handler.removeCallbacks(delayedSpinner);
        spinner.setVisibility(GONE);
    }

    private final Runnable startupTimeout = () -> {
        if (player == null || released || standbyMode || !wantPlay || failed) return;
        if (prepared) return; // READY 后交给首帧 watchdog
        long now = SystemClock.elapsedRealtime();
        long elapsed = now - attemptStarted;
        long buffered = safeBufferedPosition(player);
        long bytes = transferredBytes.get();
        boolean zeroTraffic = bytes == 0L && buffered == 0L;
        boolean progressing = (bytes - lastStartupBytes >= MIN_BYTE_PROGRESS)
                || (buffered - lastBufferedPosition >= MIN_BUFFER_MS_PROGRESS);
        if (!zeroTraffic && progressing && elapsed < STARTUP_MAX_WAIT_MS) {
            lastStartupBytes = bytes;
            lastBufferedPosition = buffered;
            scheduleStartupWatchdog(STARTUP_WATCHDOG_MS);
            return;
        }
        Diag.w("player", "startup-watchdog buffered=" + buffered + "ms bytes=" + bytes
                + " idx=" + urlIndex + " elapsed=" + elapsed);
        PlayRoute.recordFailure(currentUrl());
        tryNextUrl();
    };
    private final Runnable bufferTimeout = () -> {
        if (player == null || !wantPlay || released || standbyMode || failed) return;
        if (player.getPlaybackState() != Player.STATE_BUFFERING) return;
        long buffered = safeBufferedPosition(player);
        long bytes = transferredBytes.get();
        if ((bytes - rebufferStartBytes >= MIN_BYTE_PROGRESS)
                || (buffered - rebufferStartPosition >= MIN_BUFFER_MS_PROGRESS)) {
            rebufferStartBytes = bytes;
            rebufferStartPosition = buffered;
            scheduleRebufferWatchdog();
            return;
        }
        Diag.w("player", "rebuffer-watchdog buffered=" + buffered + "ms bytes=" + bytes + " idx=" + urlIndex);
        PlayRoute.recordFailure(currentUrl());
        restorePosition = Math.max(restorePosition, position());
        tryNextUrl();
    };
    private final Runnable firstFrameTimeout = () -> {
        if (player == null || released || standbyMode || !wantPlay || renderedFirstFrame || failed) return;
        int state = player.getPlaybackState();
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return;
        Diag.w("player", "first-frame-watchdog state=" + state
                + " prepared=" + prepared + " idx=" + urlIndex);
        if (prepared) restorePosition = Math.max(restorePosition, position());
        tryNextUrl();
    };

    private void scheduleStartupWatchdog(long delayMs) {
        handler.removeCallbacks(startupTimeout);
        handler.postDelayed(startupTimeout, delayMs);
    }

    private void scheduleRebufferWatchdog() {
        handler.removeCallbacks(bufferTimeout);
        handler.postDelayed(bufferTimeout, REBUFFER_WATCHDOG_MS);
    }

    private void scheduleFirstFrameWatchdog() {
        handler.removeCallbacks(firstFrameTimeout);
        if (released || standbyMode || !wantPlay || renderedFirstFrame || failed) return;
        handler.postDelayed(firstFrameTimeout, FIRST_FRAME_WATCHDOG_MS);
    }

    private static long safeBufferedPosition(ExoPlayer p) {
        try {
            long v = p.getBufferedPosition();
            return v == C.TIME_UNSET || v < 0 ? 0 : v;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean isSoftwareDecoder(String decoderName) {
        if (decoderName == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
                for (MediaCodecInfo info : list.getCodecInfos()) {
                    if (decoderName.equals(info.getName())) return !info.isHardwareAccelerated();
                }
            } catch (Throwable ignored) {
            }
        }
        String n = decoderName.toLowerCase(Locale.US);
        return n.startsWith("c2.android.") || n.contains(".sw.") || n.contains("software");
    }

    private static boolean isDecoderError(PlaybackException error) {
        if (error == null) return false;
        int code = error.errorCode;
        return code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FAILED;
    }

    public static final float[] SPEEDS = {1f, 1.25f, 1.5f, 2f};
    public static final String[] SPEED_LABELS = {"1.0x", "1.25x", "1.5x", "2.0x"};
    public static final int[] ROTATIONS = {0, 90, 180, 270};
    public static final String[] ROTATION_LABELS = {"默认 (0°)", "顺时针 90°", "翻转 180°", "逆时针 270°"};

    public static String rotationLabel(int deg) {
        int norm = ((deg % 360) + 360) % 360;
        for (int i = 0; i < ROTATIONS.length; i++) {
            if (ROTATIONS[i] == norm) return ROTATION_LABELS[i];
        }
        return ROTATION_LABELS[0];
    }

    public static int speedIndex() {
        int v = App.get().store().speedIndex();
        return Math.max(0, Math.min(SPEEDS.length - 1, v));
    }

    public static String speedLabel() {
        return SPEED_LABELS[speedIndex()];
    }

    public VideoPage(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        setClipChildren(false);

        surfaceView = new SurfaceView(c);
        surfaceView.setVisibility(GONE);
        addView(surfaceView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));

        if (canUseStandbyDecoder()) ensureTextureView();

        danmaku = new DanmakuView(c);
        danmaku.setTopInsetPx(Ui.dp(c, 6));
        addView(danmaku, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        spinner = new ProgressBar(c);
        LayoutParams sp = new LayoutParams(Ui.dp(c, 36), Ui.dp(c, 36));
        sp.gravity = Gravity.CENTER;
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.VIDEO_TEXT));
        spinner.setVisibility(GONE);
        addView(spinner, sp);

        // 中间控制按钮组：只保留播放/暂停；进度快进快退由遥控器左右键长按完成
        centerControls = Ui.row(c);
        centerControls.setGravity(Gravity.CENTER);
        centerControls.setClipChildren(false);
        centerControls.setClipToPadding(false);

        centerToggle = new FrameLayout(c);
        centerToggle.setId(View.generateViewId());
        centerToggle.setFocusable(false);
        centerToggle.setClickable(true);
        if (android.os.Build.VERSION.SDK_INT >= 26) centerToggle.setDefaultFocusHighlightEnabled(false);
        centerToggle.setContentDescription("播放或暂停");
        centerToggleIcon = new IconView(c, IconView.PAUSE, 44);
        centerToggle.addView(centerToggleIcon, new LayoutParams(Ui.dp(c, 44), Ui.dp(c, 44), Gravity.CENTER));
        centerToggle.setOnClickListener(v -> {
            if (actions != null) actions.onPlayPause();
            resetChromeTimeout();
        });
        centerToggle.setOnFocusChangeListener((v, has) -> {
            paintCenterToggle();
            if (has) resetChromeTimeout();
        });
        centerControls.addView(centerToggle, Ui.margin(Ui.dp(c, 72), Ui.dp(c, 72),
                Ui.dp(c, 22), 0, Ui.dp(c, 22), 0));

        paintCenterToggle();
        addView(centerControls, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        errorBox = buildError();
        LayoutParams ep = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        ep.gravity = Gravity.CENTER;
        errorBox.setVisibility(GONE);
        addView(errorBox, ep);

        bottomText = Ui.column(c);
        bottomText.setClipChildren(false);
        Ui.padding(bottomText, 28, 16, 120, 18);

        LinearLayout authorRow = Ui.row(c);
        authorRow.setGravity(Gravity.CENTER_VERTICAL);
        author = Ui.text(c, "", 17.5f, 0xFFFFFFFF, true);
        author.setSingleLine(true);
        author.setEllipsize(android.text.TextUtils.TruncateAt.END);
        author.setShadowLayer(Ui.dp(c, 4), 0, Ui.dp(c, 1.5f), 0xB3000000);
        author.setIncludeFontPadding(false);
        authorRow.addView(author, Ui.lp(-2, -2));

        qualityBadge = Ui.text(c, "", 10.5f, 0xF2FFFFFF, true);
        qualityBadge.setIncludeFontPadding(false);
        qualityBadge.setPadding(Ui.dp(c, 6), Ui.dp(c, 2), Ui.dp(c, 6), Ui.dp(c, 2));
        qualityBadge.setBackground(Ui.roundStroke(c, 0x38000000, 5, 0x55FFFFFF, 0.8f));
        qualityBadge.setVisibility(GONE);
        authorRow.addView(qualityBadge, Ui.margin(-2, -2, Ui.dp(c, 9), 0, 0, 0));
        bottomText.addView(authorRow, Ui.lp(-2, -2));

        desc = Ui.text(c, "", 14.5f, 0xF0FFFFFF, false);
        desc.setMaxLines(2);
        desc.setLineSpacing(Ui.dp(c, 3), 1f);
        desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        desc.setShadowLayer(Ui.dp(c, 3.5f), 0, Ui.dp(c, 1.2f), 0xA6000000);
        desc.setIncludeFontPadding(false);
        bottomText.addView(desc, Ui.margin(-1, -2, 0, Ui.dp(c, 7), 0, 0));

        LinearLayout details = Ui.row(c);
        details.setGravity(Gravity.CENTER_VERTICAL);
        meta = Ui.text(c, "", 12f, 0xCCFFFFFF, false);
        meta.setSingleLine(true);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.setIncludeFontPadding(false);
        meta.setShadowLayer(Ui.dp(c, 3), 0, Ui.dp(c, 1), 0x99000000);
        details.addView(meta, new LinearLayout.LayoutParams(-2, -2));

        time = Ui.text(c, "00:00 / 00:00", 12f, 0xE0FFFFFF, false);
        time.setSingleLine(true);
        time.setIncludeFontPadding(false);
        time.setFontFeatureSettings("tnum");
        time.setShadowLayer(Ui.dp(c, 3), 0, Ui.dp(c, 1), 0x99000000);
        details.addView(time, Ui.margin(-2, -2, Ui.dp(c, 14), 0, 0, 0));
        bottomText.addView(details, Ui.margin(-1, -2, 0, Ui.dp(c, 8), 0, 0));
        addView(bottomText, new LayoutParams(-1, -2, Gravity.BOTTOM));

        rightRail = Ui.column(c);
        rightRail.setGravity(Gravity.CENTER_HORIZONTAL);
        rightRail.setClipChildren(false);
        rightRail.setClipToPadding(false);

        avatarButton = new AvatarRailButton(c, () -> {
            resetChromeTimeout();
            if (actions != null) actions.onProfile();
        });
        avatarButton.setOnFocusChangeListener((v, has) -> {
            avatarButton.repaint();
            if (has) resetChromeTimeout();
        });
        controlButtons.add(avatarButton);
        rightRail.addView(avatarButton, Ui.margin(-2, -2, 0, 0, 0, Ui.dp(c, 6)));

        followLabel = railButton(rightRail, "关注", "关注作者", IconView.PLUS, 24, DOUYIN_RED,
                () -> actions.onFollow());
        diggLabel = railButton(rightRail, "点赞", "点赞", IconView.HEART, 30, DOUYIN_RED,
                () -> actions.onLike());
        collectLabel = railButton(rightRail, "收藏", "收藏", IconView.STAR, 29, DOUYIN_GOLD,
                () -> actions.onCollect());
        commentLabel = railButton(rightRail, "评论", "查看评论", IconView.COMMENT, 28, 0,
                () -> actions.onComments());
        shareLabel = railButton(rightRail, "分享", "分享视频", IconView.SHARE, 28, 0,
                () -> actions.onShare());
        railButton(rightRail, "重播", "从头播放", IconView.REFRESH, 24, 0,
                () -> actions.onReplay());
        moreLabel = railButton(rightRail, "更多", "播放与弹幕设置", IconView.MORE, 24, 0,
                () -> actions.onControls());

        LayoutParams railLp = new LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        railLp.rightMargin = Ui.dp(c, 24);
        railLp.bottomMargin = Ui.dp(c, 18);
        addView(rightRail, railLp);

        seek = new SeekLine(c);
        seek.setEdgeToEdge(true);
        addView(seek, new LayoutParams(-1, Ui.dp(c, 3), Gravity.BOTTOM));

        applyChromeVisibilityNow(false, false);
    }

    private void paintCenterToggle() {
        Context c = getContext();
        boolean showPlay = userPaused || !wantPlay;
        centerToggleIcon.setType(showPlay ? IconView.PLAY : IconView.PAUSE);
        centerToggle.setContentDescription(showPlay ? "播放" : "暂停");
        // 选中白底深图标、未选中半透明黑底白图标，均用无描边纯矢量圆；焦点移到右侧栏时保留明确未选中态，不缩放
        boolean focused = centerToggle.hasFocus();
        centerToggle.setBackground(Ui.circle(c, focused ? 0xFFF6F4EF : 0x59000000));
        centerToggleIcon.setColor(focused ? 0xFF0B0C10 : 0xFFFFFFFF);
        centerToggle.setScaleX(1f);
        centerToggle.setScaleY(1f);
    }

    /** 中心播放/暂停键只在用户主动暂停时出现；播放态任何操作界面都不显示，避免白圆压在画面中央。 */
    private void syncCenterControls() {
        if (centerControls == null) return;
        centerControls.animate().cancel();
        boolean show = userPaused;
        centerControls.setAlpha(show ? 1f : 0f);
        centerControls.setVisibility(show ? VISIBLE : INVISIBLE);
        paintCenterToggle();
    }

    public void setNavigationOpen(boolean open) {
        navigationOpen = open;
        syncCenterControls();
    }

    private DouyinRailButton railButton(LinearLayout col, String fallbackText, String description,
                                        int iconType, int iconDp, int activeColor, Runnable action) {
        Context context = getContext();
        final DouyinRailButton button = new DouyinRailButton(context, iconType, iconDp,
                fallbackText, description, activeColor);
        button.setOnClickListener(v -> {
            resetChromeTimeout();
            if (actions != null) action.run();
        });
        button.setOnFocusChangeListener((v, hasFocus) -> {
            button.repaint();
            if (hasFocus) resetChromeTimeout();
        });
        controlButtons.add(button);
        col.addView(button, Ui.margin(-2, -2, 0, Ui.dp(context, 7), 0, 0));
        return button;
    }

    /** 抖音原生顶部圆形作者头像入口（白边圆环 + 底部小徽标，聚焦亮环放大）。 */
    private static final class AvatarRailButton extends FrameLayout {
        private final RoundFrame ring;
        private final TextView initialTv;
        private final android.widget.ImageView avatarIv;

        AvatarRailButton(Context c, Runnable onClick) {
            super(c);
            setFocusable(true);
            setClickable(true);
            setClipChildren(false);
            setClipToPadding(false);
            if (Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false);
            setContentDescription("作者主页");

            ring = RoundFrame.circle(c);
            ring.setBackgroundColor(0xFF28302D);
            initialTv = Ui.bold(c, "抖", 16, Color.WHITE);
            initialTv.setGravity(Gravity.CENTER);
            ring.addView(initialTv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

            avatarIv = new android.widget.ImageView(c);
            avatarIv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            ring.addView(avatarIv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            addView(ring, new LayoutParams(Ui.dp(c, 44), Ui.dp(c, 44), Gravity.CENTER));

            setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(c, 54), Ui.dp(c, 48)));
            setOnClickListener(v -> { if (onClick != null) onClick.run(); });
            repaint();
        }

        void bind(Aweme a) {
            String name = (a == null || a.authorName == null || a.authorName.trim().isEmpty())
                    ? "抖" : a.authorName.trim();
            String first = name.substring(0, name.offsetByCodePoints(0, 1));
            initialTv.setText(first);
            avatarIv.setTag(null);
            avatarIv.setImageDrawable(null);
            if (a != null && a.authorAvatar != null && !a.authorAvatar.isEmpty()) {
                Images.load(a.authorAvatar, avatarIv, Ui.dp(getContext(), 52), 0);
            }
            setContentDescription("作者主页：" + name);
        }

        void repaint() {
            boolean f = hasFocus();
            animate().cancel();
            float s = f ? 1.12f : 1f;
            animate().scaleX(s).scaleY(s).setDuration(120).setInterpolator(Ui.ease()).start();
            ring.setRing(true, f ? 0xFFF6F4EF : 0xEBFFFFFF, f ? 2.6f : 1.8f);
        }
    }

    /** 抖音原生右侧无底框实心立体图标 + 真实互动数字（点赞红心 #FE2C55 / 收藏黄星 #FACE15）。 */
    private static final class DouyinRailButton extends LinearLayout {
        private final FrameLayout iconBox;
        private final IconView icon;
        private final TextView label;
        private final String fallbackText;
        private final int activeColor;
        private boolean active;

        DouyinRailButton(Context c, int iconType, int iconDp,
                         String fallbackText, String description, int activeColor) {
            super(c);
            this.fallbackText = fallbackText;
            this.activeColor = activeColor;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setFocusable(true);
            setClickable(true);
            setClipChildren(false);
            setClipToPadding(false);
            if (Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false);
            setContentDescription(description);
            setMinimumWidth(Ui.dp(c, 56));

            iconBox = new FrameLayout(c);
            iconBox.setClipChildren(false);
            icon = new IconView(c, iconType, iconDp);
            icon.setFilled(true);
            iconBox.addView(icon, new FrameLayout.LayoutParams(
                    Ui.dp(c, iconDp), Ui.dp(c, iconDp), Gravity.CENTER));
            addView(iconBox, Ui.lp(Ui.dp(c, 42), Ui.dp(c, 38)));

            label = Ui.text(c, fallbackText, 12f, 0xF5FFFFFF, true);
            label.setSingleLine(true);
            label.setGravity(Gravity.CENTER);
            label.setIncludeFontPadding(false);
            label.setFontFeatureSettings("tnum");
            addView(label, Ui.margin(-2, -2, 0, Ui.dp(c, 1), 0, 0));
            repaint();
        }

        void setCountAndState(long count, boolean isActive, boolean popAnimate) {
            this.active = isActive;
            label.setText(count > 0 ? Ui.count(count) : fallbackText);
            repaint();
            if (popAnimate) animatePop();
        }

        void setStaticLabel(String text, boolean isActive) {
            this.active = isActive;
            label.setText(text == null ? "" : text);
            repaint();
        }

        void setCount(long count) {
            label.setText(count > 0 ? Ui.count(count) : fallbackText);
            repaint();
        }

        void animatePop() {
            icon.animate().cancel();
            icon.setScaleX(0.62f);
            icon.setScaleY(0.62f);
            icon.animate().scaleX(1.24f).scaleY(1.24f).setDuration(135)
                    .withEndAction(() -> icon.animate().scaleX(1f).scaleY(1f)
                            .setDuration(115).setInterpolator(Ui.ease()).start())
                    .start();
        }

        void repaint() {
            Context c = getContext();
            boolean f = hasFocus();
            // 聚焦不做 View 级缩放：避免 API 22 非整数倍缩放导致图标边缘锯齿
            animate().cancel();
            setScaleX(1f);
            setScaleY(1f);

            boolean colored = active && activeColor != 0;
            if (f) {
                // 圆形白底 + 黑色图标，与中心播放键一致
                iconBox.setBackground(Ui.circle(c, 0xFFF6F4EF));
                icon.setColor(0xFF0B0C10);
                label.setTextColor(0xFFF6F4EF);
            } else {
                iconBox.setBackground(null);
                icon.setColor(colored ? activeColor : 0xF2FFFFFF);
                label.setTextColor(0xF5FFFFFF);
            }
            label.setTypeface(Typeface.defaultFromStyle(Typeface.BOLD));
        }
    }

    private View buildError() {
        LinearLayout col = new LinearLayout(getContext());
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(getContext(), 32), Ui.dp(getContext(), 24),
                Ui.dp(getContext(), 32), Ui.dp(getContext(), 24));
        col.setBackground(Ui.roundStroke(getContext(), Ui.SURFACE, 18, Ui.SEPARATOR, 1));
        errorTitle = Ui.bold(getContext(), "这段视频暂时播不了", 18, Ui.TEXT);
        errorHint = Ui.text(getContext(), "按 ↑ ↓ 切换视频", 13, Ui.TEXT_3, false);
        errorHint.setPadding(0, Ui.dp(getContext(), 8), 0, Ui.dp(getContext(), 16));
        TextView retry = Ui.text(getContext(), "重新加载", 14, Ui.ACCENT_TEXT, true);
        retry.setGravity(Gravity.CENTER);
        retry.setPadding(Ui.dp(getContext(), 22), Ui.dp(getContext(), 9),
                Ui.dp(getContext(), 22), Ui.dp(getContext(), 9));
        retry.setBackground(Ui.pill(getContext(), Ui.TINT_PRIMARY));
        retry.setClickable(true);
        retry.setFocusable(false);
        retry.setOnClickListener(v -> retryCurrent());
        col.addView(errorTitle);
        col.addView(errorHint);
        col.addView(retry);
        return col;
    }

    private void retryCurrent() {
        if (item == null) return;
        failed = false;
        errorBox.setVisibility(GONE);
        hideLoadingSpinner();
        detailRefreshed = false;
        standbyMode = false;
        urlIndex = 0;
        urls = item.playCandidates(App.get().store().quality());
        if (urls.size() > 1) urls = PlayRoute.sort(urls);
        if (wantPlay) {
            scheduleLoadingSpinner();
            if (!urls.isEmpty()) openFirstCandidate();
            else refreshDetailOrFail();
        }
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void setActions(Actions a) {
        actions = a;
    }

    public void setOnEnded(Runnable r) {
        ended = r;
    }

    /** 倍速在播放中即时生效，暂停时等下一次起播应用。 */
    public void applySpeedSetting() {
        applySpeed();
    }

    private void applySpeed() {
        if (player == null) return;
        try {
            player.setPlaybackSpeed(SPEEDS[speedIndex()]);
        } catch (Exception ignored) {}
    }

    public synchronized void setAweme(Aweme a, boolean autoPlay) {
        if (a != null) App.get().api().applyKnownInteractions(a);
        boolean sameItem = item != null && a != null && item.id.equals(a.id);
        item = a;
        itemGeneration++;
        detailRefreshed = false;
        if (!sameItem) {
            rotationDegrees = 0;
            auto4kDowngraded = false;
        }
        videoW = a == null ? 0 : a.videoWidth;
        videoH = a == null ? 0 : a.videoHeight;
        wantPlay = autoPlay;
        userPaused = false;
        standbyMode = false;
        lastTickSec = -1;
        seekPreviewPos = -1L;
        long savedPos = a == null ? 0L : PlaybackMemory.get(a.id);
        long initDur = a == null ? 0L : a.durationMs;
        if (initDur > 0L && savedPos >= initDur) savedPos = 0L;
        restorePosition = savedPos;
        liked = a != null && a.userDigged == 1;
        collected = a != null && a.userCollected == 1;
        prepared = false;
        renderedFirstFrame = false;
        firstFrameReported = false;
        playbackRebuffers = 0;
        failed = false;
        urlIndex = 0;
        errorBox.setVisibility(GONE);
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        applyChromeVisibilityNow(false, false);
        hideLoadingSpinner();
        bindAwemeMetadata(a);
        seek.setProgress(initDur > 0L && restorePosition > 0L
                ? (int) Math.min(1000L, restorePosition * 1000L / initDur) : 0);
        time.setText(fmt(restorePosition) + " / " + fmt(initDur));
        if (!sameItem) {
            danmakuGeneration++;
            timelineDanmaku.clear();
            loadedDanmakuIds.clear();
            loadedDanmakuBuckets.clear();
            emittedDanmakuKeys.clear();
            recentDanmakuTexts.clear();
            danmakuCursor = 0;
            lastDanmakuMediaPos = -1L;
            danmakuServerTotal = -1L;
            danmaku.clear();
        } else {
            lastDanmakuMediaPos = -1L;
            recentDanmakuTexts.clear();
            if (restorePosition <= 0L) {
                emittedDanmakuKeys.clear();
                danmakuCursor = 0;
                danmaku.clear();
            }
        }
        danmaku.setTopInsetPx(Ui.dp(getContext(), topBarVisible ? 56 : 6), false);
        danmaku.applySettings();
        danmaku.setPaused(!autoPlay);
        handler.removeCallbacks(danmakuPump);
        releasePlayer();
        String q = a == null ? "720p" : App.get().store().quality();
        urls = a != null ? a.playCandidates(q) : new ArrayList<>();
        if (urls.size() > 1) urls = PlayRoute.sort(urls);
        paintCenterToggle();
        if (!autoPlay) return;
        if (a != null) showInfoPreview();
        scheduleLoadingSpinner();
        if (!urls.isEmpty()) {
            openFirstCandidate();
        } else if (a != null) {
            refreshDetailOrFail();
        }
    }

    private String currentUrl() {
        return urlIndex >= 0 && urlIndex < urls.size() ? urls.get(urlIndex) : null;
    }

    /** 直接按 PlayRoute 打分顺序开播；失败由 openUrl 的候选回退链处理，不再额外探测等待。 */
    private void openFirstCandidate() {
        if (!urls.isEmpty()) {
            Diag.i("player", "open first host=" + Diag.host(urls.get(0))
                    + " score=" + PlayRoute.scoreOf(urls.get(0)));
            openUrl();
        }
    }

    /** 后台预热下一条视频的首帧与缓冲，切入时直接起播实现无感切换。 */
    public synchronized void prepareStandby() {
        if (released || !canUseStandbyDecoder() || item == null || player != null || failed) return;
        if (urls.isEmpty()) urls = item.playCandidates(App.get().store().quality());
        if (urls.isEmpty()) return;
        if (urls.size() > 1) urls = PlayRoute.sort(urls);
        standbyMode = true;
        wantPlay = false;
        urlIndex = 0;
        openUrl();
    }

    public void setStandby(boolean value) {
        if (value) {
            standbyMode = false;
            hideLoadingSpinner();
            releasePlayer();
        }
    }

    /** 首屏 HTTP 等待期预建 ExoPlayer（未 prepare、未绑 Surface，不占解码器），交货时直接复用。 */
    public synchronized void warmUpPlayer() {
        if (warmPlayer != null || released) return;
        try {
            boolean wasStandby = standbyMode;
            standbyMode = false;
            warmPlayer = buildExoPlayer();
            standbyMode = wasStandby;
        } catch (Throwable e) {
            Diag.w("player", "warm-build failed " + e.getClass().getSimpleName());
        }
    }

    private ExoPlayer buildExoPlayer() {
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(getContext())
                .setEnableDecoderFallback(true)
                .setMediaCodecSelector((mime, secure, tunneling) -> {
                    List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> codecs =
                            new ArrayList<>(androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                                    .getDecoderInfos(mime, secure, tunneling));
                    if (!androidx.media3.common.MimeTypes.VIDEO_H265.equals(mime)) return codecs;
                    List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> hw = new ArrayList<>();
                    for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo c : codecs) {
                        if (c.hardwareAccelerated && !c.softwareOnly && !isSoftwareDecoder(c.name)) {
                            hw.add(c);
                        }
                    }
                    return hw.isEmpty() ? codecs : hw;
                });
        boolean lowRam = App.isLowRamDevice();
        DefaultLoadControl loadControl = standbyMode
                ? new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(2000, 4000, 300, 500)
                        .setTargetBufferBytes(3 * 1024 * 1024)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build()
                : lowRam
                        ? new DefaultLoadControl.Builder()
                                .setBufferDurationsMs(6000, 12000, 1500, 3000)
                                .setTargetBufferBytes(8 * 1024 * 1024)
                                .setPrioritizeTimeOverSizeThresholds(false)
                                .build()
                        : new DefaultLoadControl.Builder()
                                .setBufferDurationsMs(5000, 10000, 400, 800)
                                .setTargetBufferBytes(10 * 1024 * 1024)
                                .setPrioritizeTimeOverSizeThresholds(true)
                                .build();
        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();
        androidx.media3.exoplayer.source.DefaultMediaSourceFactory msf =
                new DefaultMediaSourceFactory(VideoCache.dataSourceFactory(getContext(), transferredBytes))
                        .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(1));
        return new ExoPlayer.Builder(getContext(), renderers)
                .setMediaSourceFactory(msf)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttributes, !standbyMode)
                .build();
    }

    private synchronized void openUrl() {
        if (item == null || urlIndex >= urls.size() || released) return;
        final String url = urls.get(urlIndex);
        final long gen = itemGeneration;
        final ExoPlayer prebuilt = warmPlayer;
        warmPlayer = null;
        if (standbyMode) VideoCache.cancelPreloadFor(url);
        else VideoCache.cancelPreload();
        releasePlayer();
        attemptStarted = SystemClock.elapsedRealtime();
        transferredBytes.set(0L);
        lastStartupBytes = 0L;
        lastBufferedPosition = 0L;
        rebufferStartBytes = 0L;
        rebufferStartPosition = 0L;
        firstFrameReported = false;
        playbackRebuffers = 0;
        Diag.i("player", "open idx=" + urlIndex + "/" + urls.size()
                + " host=" + Diag.host(url) + " standby=" + standbyMode
                + " quality=" + App.get().store().quality());

        try {
            final ExoPlayer exo;
            if (prebuilt != null) {
                exo = prebuilt;
                Diag.i("player", "warm-hit");
            } else {
                exo = buildExoPlayer();
            }
            player = exo;
            attachVideoSurface(exo);
            exo.setVolume(standbyMode ? 0f : 1f);
            exo.setRepeatMode(App.get().store().autoNext() ? Player.REPEAT_MODE_OFF : Player.REPEAT_MODE_ONE);
            exo.setPlaybackSpeed(SPEEDS[speedIndex()]);
            exo.addAnalyticsListener(new AnalyticsListener() {
                @Override public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                                                                long initializedTimestampMs,
                                                                long initializationDurationMs) {
                    Diag.i("player", "decoder=" + decoderName);
                    lastDecoderName = decoderName == null ? "" : decoderName;
                    if (isSoftwareDecoder(decoderName)) {
                        disableStandbyForSession("software-decoder", decoderName);
                    }
                }

                @Override public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
                    if (droppedFrames >= 5) {
                        Diag.w("player", "dropped-frames=" + droppedFrames + " elapsed=" + elapsedMs + "ms");
                    }
                    if (!standbyMode && wantPlay && droppedFrames >= 25 && !auto4kDowngraded
                            && "auto".equals(App.get().store().quality())
                            && (videoW >= 2560 || videoH >= 2560)) {
                        auto4kDowngraded = true;
                        Aweme.markAuto4kCongested();
                        Diag.w("player", "auto-4k heavy frame drop -> downgrade to 1080p");
                        handler.post(() -> {
                            if (!released && player == exo) reloadQuality();
                        });
                    }
                }
            });
            exo.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (player != exo || released) return;
                    if (playbackState == Player.STATE_BUFFERING && wantPlay && !standbyMode) {
                        if (prepared && renderedFirstFrame) {
                            VideoCache.cancelPreload();
                            spinner.setVisibility(VISIBLE);
                            playbackRebuffers++;
                            if (playbackRebuffers >= 2 && !auto4kDowngraded
                                    && "auto".equals(App.get().store().quality())
                                    && (videoW >= 2560 || videoH >= 2560)) {
                                auto4kDowngraded = true;
                                Aweme.markAuto4kCongested();
                                Diag.w("player", "auto-4k rebuffered twice -> downgrade to 1080p");
                                handler.post(() -> {
                                    if (!released && player == exo) reloadQuality();
                                });
                                return;
                            }
                        } else {
                            scheduleLoadingSpinner();
                        }
                        rebufferStartPosition = safeBufferedPosition(exo);
                        rebufferStartBytes = transferredBytes.get();
                        scheduleRebufferWatchdog();
                        Diag.i("player", "state=buffering buffered=" + rebufferStartPosition
                                + " bytes=" + rebufferStartBytes + " idx=" + urlIndex);
                    } else if (playbackState == Player.STATE_READY) {
                        prepared = true;
                        handler.removeCallbacks(startupTimeout);
                        handler.removeCallbacks(bufferTimeout);
                        Diag.i("player", "state=ready elapsed=" + (SystemClock.elapsedRealtime() - attemptStarted)
                                + " idx=" + urlIndex + " frame=" + renderedFirstFrame);
                        if (!standbyMode && wantPlay && !renderedFirstFrame) scheduleFirstFrameWatchdog();
                        if (renderedFirstFrame && !standbyMode) hideLoadingSpinner();
                        applyVideoSize(exo.getVideoSize());
                        if (restorePosition > 0) {
                            long target = restorePosition;
                            if (!standbyMode) restorePosition = 0;
                            long dur = exo.getDuration();
                            if (dur > 0 && dur != C.TIME_UNSET && target >= dur - 1000L) {
                                if (item != null) PlaybackMemory.clear(item.id);
                                exo.seekTo(0);
                            } else if (exo.getCurrentPosition() + 5000L < target) {
                                exo.seekTo(target);
                            }
                            if (!standbyMode && dur > 0 && dur != C.TIME_UNSET) {
                                updateProgress(Math.max(0, exo.getCurrentPosition()), dur);
                            }
                        }
                        if (!standbyMode && (exo.isPlaying() || (wantPlay && exo.getPlayWhenReady()))) {
                            startTicker();
                        }
                    } else if (playbackState == Player.STATE_ENDED) {
                        stopTicker();
                        if (!standbyMode && item != null) {
                            PlaybackMemory.clear(item.id);
                        }
                        Diag.i("player", "state=ended idx=" + urlIndex);
                        if (!standbyMode && wantPlay && App.get().store().autoNext() && ended != null) {
                            ended.run();
                        }
                    }
                }

                @Override public void onIsPlayingChanged(boolean isPlaying) {
                    if (player != exo || released) return;
                    playingState = isPlaying && !standbyMode;
                    if (isPlaying && !standbyMode) {
                        if (renderedFirstFrame) hideLoadingSpinner();
                        startTicker();
                    } else {
                        stopTicker();
                    }
                }

                @Override public void onVideoSizeChanged(VideoSize videoSize) {
                    if (player == exo && !released && videoSize != null) {
                        androidx.media3.common.Format vf = exo.getVideoFormat();
                        String mime = vf != null && vf.sampleMimeType != null ? vf.sampleMimeType : "?";
                        String color = vf != null && vf.colorInfo != null ? vf.colorInfo.toLogString() : "sdr";
                        Diag.i("player", "video-size=" + videoSize.width + "x" + videoSize.height
                                + " mime=" + mime + " color=" + color);
                        applyVideoSize(videoSize);
                    }
                }

                @Override public void onRenderedFirstFrame() {
                    if (player != exo || released) return;
                    if (standbyMode) {
                        renderedFirstFrame = true;
                        handler.removeCallbacks(firstFrameTimeout);
                        standbyDecoderErrors = 0;
                        return;
                    }
                    markFirstFrameReady("callback");
                }

                @Override public void onPositionDiscontinuity(Player.PositionInfo oldPos,
                                                              Player.PositionInfo newPos, int reason) {
                    if (player != exo || released || standbyMode) return;
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                            && oldPos.mediaItemIndex != newPos.mediaItemIndex
                            && newPos.mediaItem != null
                            && newPos.mediaItem.mediaId != null
                            && newPos.mediaItem.mediaId.equals(queuedNextId)) {
                        String mid = newPos.mediaItem.mediaId;
                        long oldMs = Math.max(0L, oldPos.positionMs);
                        Diag.i("player", "auto-transition -> " + mid);
                        if (actions != null) actions.onQueuedNextAutoAdvanced(mid, oldMs);
                    }
                }

                @Override public void onPlayerError(PlaybackException error) {
                    if (player != exo || released) return;
                    if (standbyMode) {
                        Diag.w("player", "standby-error " + error.getErrorCodeName());
                        standbyMode = false;
                        if (isDecoderError(error)) {
                            disableStandbyForSession("standby-" + error.getErrorCodeName(), lastDecoderName);
                        } else {
                            standbyDecoderErrors++;
                            if (standbyDecoderErrors >= 2) {
                                disableStandbyForSession("standby-errors-" + standbyDecoderErrors, lastDecoderName);
                            }
                        }
                        handler.post(() -> { if (player == exo) releasePlayer(); });
                        return;
                    }
                    String failedUrl = currentUrl();
                    final long errGen = itemGeneration;
                    Diag.e("player", "error=" + error.getErrorCodeName()
                            + " idx=" + urlIndex + " host=" + Diag.host(failedUrl));
                    String code = error.getErrorCodeName();
                    if (code.startsWith("ERROR_CODE_IO_") || code.startsWith("ERROR_CODE_PARSING_")) {
                        PlayRoute.recordFailure(failedUrl);
                    }
                    if (isDecoderError(error)) {
                        disableStandbyForSession("decoder-" + code, lastDecoderName);
                    }
                    if (prepared) restorePosition = Math.max(0, exo.getCurrentPosition());
                    handler.post(() -> {
                        if (!released && itemGeneration == errGen && player == exo) tryNextUrl();
                    });
                }
            });

            MediaItem mi = new MediaItem.Builder()
                    .setUri(url)
                    .setMediaId(item != null && item.id != null ? item.id : url)
                    .build();
            if (restorePosition > 0) {
                exo.setMediaItem(mi, restorePosition);
            } else {
                exo.setMediaItem(mi);
            }
            exo.setPlayWhenReady(!standbyMode && wantPlay && !userPaused);
            exo.prepare();
            if (!standbyMode) scheduleStartupWatchdog(STARTUP_FAST_FAIL_MS);
        } catch (Throwable e) {
            Diag.e("player", "openUrl-failed " + e.getClass().getSimpleName()
                    + " host=" + Diag.host(url), e);
            PlayRoute.recordFailure(url);
            if (standbyMode) {
                standbyMode = false;
                disableStandbyForSession("standby-init-" + e.getClass().getSimpleName(), lastDecoderName);
                releasePlayer();
            } else {
                handler.post(() -> {
                    if (!released && itemGeneration == gen) tryNextUrl();
                });
            }
        }
    }

    private void tryNextUrl() {
        urlIndex++;
        releasePlayer();
        if (item != null && urlIndex < urls.size() && !released) {
            if (wantPlay) scheduleLoadingSpinner();
            openUrl();
            return;
        }
        refreshDetailOrFail();
    }

    private void refreshDetailOrFail() {
        final Aweme target = item;
        if (target == null || released) {
            markPlaybackFailed(target);
            return;
        }
        if (detailRefreshed || target.id == null || target.id.isEmpty()) {
            markPlaybackFailed(target);
            return;
        }
        detailRefreshed = true;
        final long gen = itemGeneration;
        final String q = App.get().store().quality();
        if (wantPlay) scheduleLoadingSpinner();
        Async.run(() -> App.get().api().detail(target.id), (fresh, err) -> {
            if (released || item != target || itemGeneration != gen) return;
            if (fresh != null) {
                List<String> refreshed = fresh.playCandidates(q);
                if (!refreshed.isEmpty()) {
                    target.copyStreamsFrom(fresh);
                    urls = refreshed;
                    if (urls.size() > 1) urls = PlayRoute.sort(urls);
                    urlIndex = 0;
                    failed = false;
                    errorBox.setVisibility(GONE);
                    if (wantPlay) openFirstCandidate();
                    else hideLoadingSpinner();
                    return;
                }
            }
            markPlaybackFailed(target);
        });
    }

    private void markPlaybackFailed(final Aweme target) {
        Diag.e("player", "give-up id=" + (target == null ? "?" : target.id)
                + " idx=" + urlIndex + "/" + urls.size());
        failed = true;
        standbyMode = false;
        hideLoadingSpinner();
        errorTitle.setText("当前视频暂时无法播放");
        errorHint.setText("按 ↑ ↓ 切换视频");
        errorBox.setVisibility(VISIBLE);
        if (actions != null && item == target && target != null) {
            post(() -> {
                if (item == target && actions != null) actions.onPlaybackError(target);
            });
        }
    }

    private void applyVideoSize(VideoSize size) {
        if (size == null || size.width <= 0 || size.height <= 0) return;
        int vw = size.pixelWidthHeightRatio != 1f
                ? Math.max(1, Math.round(size.width * size.pixelWidthHeightRatio))
                : size.width;
        int vh = size.height;
        post(() -> fitMedia(vw, vh));
    }

    /** 主线程同步按真实解码尺寸重排，须先于撤封面执行，避免露出比例错位的一帧。 */
    private void applyVideoSizeNow(VideoSize size) {
        if (size == null || size.width <= 0 || size.height <= 0) return;
        int vw = size.pixelWidthHeightRatio != 1f
                ? Math.max(1, Math.round(size.width * size.pixelWidthHeightRatio))
                : size.width;
        fitMedia(vw, size.height);
    }

    private TextureView ensureTextureView() {
        if (textureView != null) return textureView;
        TextureView tv = new TextureView(getContext());
        tv.setVisibility(GONE);
        // 与构造期顺序一致：SurfaceView 之后、弹幕/控制层之前，避免懒创建盖住 UI
        addView(tv, 1, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));
        textureView = tv;
        if (!canUseStandbyDecoder()) keepTextureSurface = true;
        return tv;
    }

    private boolean shouldUseSurfaceView() {
        if (textureView == null) return true;
        if (keepTextureSurface) return false;
        return rotationDegrees == 0 && !standbyMode && !canUseStandbyDecoder();
    }

    private void attachVideoSurface(ExoPlayer exo) {
        if (exo == null) return;
        if (shouldUseSurfaceView() || textureView == null) {
            if (textureView != null) {
                textureView.setVisibility(GONE);
                try { exo.clearVideoTextureView(textureView); } catch (Throwable ignored) {}
            }
            surfaceView.setVisibility(VISIBLE);
            exo.setVideoSurfaceView(surfaceView);
            Diag.i("player", "surface=SurfaceView" + (textureView == null ? " single" : ""));
        } else {
            surfaceView.setVisibility(GONE);
            textureView.setVisibility(VISIBLE);
            try { exo.clearVideoSurfaceView(surfaceView); } catch (Throwable ignored) {}
            exo.setVideoTextureView(textureView);
            Diag.i("player", "surface=TextureView rot=" + rotationDegrees + " standby=" + standbyMode);
        }
    }

    public int getRotationDegrees() {
        return rotationDegrees;
    }

    public void setRotationDegrees(int deg) {
        boolean surfaceBefore = shouldUseSurfaceView();
        rotationDegrees = ((deg % 360) + 360) % 360;
        // API 22 SurfaceView 不支持 View 旋转变换，老机只有真正旋转时才补建 TextureView
        if (rotationDegrees != 0) ensureTextureView();
        boolean surfaceChanged = shouldUseSurfaceView() != surfaceBefore;
        if (player != null && surfaceChanged) {
            long pos = prepared ? Math.max(0L, player.getCurrentPosition()) : -1L;
            attachVideoSurface(player);
            // 换底层 Surface 后硬解需重配；主动 seek 当前进度触发关键帧解码，避免长时间 buffering
            if (prepared && pos > 0L) {
                try { player.seekTo(pos); } catch (Throwable ignored) {}
            }
        }
        fitMedia(videoW, videoH);
    }

    public int rotateNext() {
        setRotationDegrees(rotationDegrees + 90);
        return rotationDegrees;
    }

    private void fitMedia(int vw, int vh) {
        if (vw > 0 && vh > 0) {
            videoW = vw;
            videoH = vh;
        }
        if (textureView != null) textureView.setRotation(rotationDegrees);
        int width = -1, height = -1;
        int pw = getWidth(), ph = getHeight();
        if (videoW > 0 && videoH > 0 && pw > 0 && ph > 0) {
            boolean swapped = (rotationDegrees % 180) != 0;
            float scale = swapped
                    ? Math.min(pw / (float) videoH, ph / (float) videoW)
                    : Math.min(pw / (float) videoW, ph / (float) videoH);
            width = Math.max(1, Math.round(videoW * scale));
            height = Math.max(1, Math.round(videoH * scale));
        }
        LayoutParams slp = (LayoutParams) surfaceView.getLayoutParams();
        if (slp == null || slp.width != width || slp.height != height) {
            surfaceView.setLayoutParams(new LayoutParams(width, height, Gravity.CENTER));
        }
        if (textureView != null) {
            LayoutParams tlp = (LayoutParams) textureView.getLayoutParams();
            if (tlp == null || tlp.width != width || tlp.height != height) {
                textureView.setLayoutParams(new LayoutParams(width, height, Gravity.CENTER));
            }
        }
    }

    public boolean hasRenderedFrame() {
        return renderedFirstFrame && !released;
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (player != null) applyVideoSize(player.getVideoSize());
        else if (item != null) fitMedia(item.videoWidth, item.videoHeight);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopTicker();
    }

    private void bindAwemeMetadata(Aweme a) {
        String authorStr = (a == null || a.authorName == null || a.authorName.trim().isEmpty())
                ? "抖音作者" : a.authorName.trim();
        author.setText("@" + authorStr);

        String badge = a == null ? "" : a.resolutionBadge();
        if (badge.isEmpty()) {
            qualityBadge.setVisibility(GONE);
        } else {
            qualityBadge.setText(badge);
            qualityBadge.setVisibility(VISIBLE);
        }

        String rawDesc = (a == null || a.desc == null) ? "" : a.desc.trim();
        if (rawDesc.isEmpty()) {
            desc.setText("");
            desc.setVisibility(GONE);
        } else {
            desc.setText(rawDesc);
            desc.setVisibility(VISIBLE);
        }

        String metaLine = buildMetadataLine(a);
        if (metaLine.isEmpty()) {
            meta.setText("");
            meta.setVisibility(GONE);
        } else {
            meta.setText(metaLine);
            meta.setVisibility(VISIBLE);
        }

        avatarButton.bind(a);
        boolean followed = a != null && App.get().api().isFollowed(
                a.authorSecUid, a.authorFollowStatus == 1 || a.authorFollowStatus == 2);
        setFollowed(followed);
        liked = a != null && a.userDigged == 1;
        collected = a != null && a.userCollected == 1;
        diggLabel.setCountAndState(a == null ? 0 : a.diggCount, liked, false);
        diggLabel.setContentDescription((liked ? "已点赞，" : "点赞，")
                + Ui.count(a == null ? 0 : a.diggCount));
        collectLabel.setCountAndState(a == null ? 0 : a.collectCount, collected, false);
        collectLabel.setContentDescription((collected ? "已收藏，" : "收藏，")
                + Ui.count(a == null ? 0 : a.collectCount));
        commentLabel.setCount(a == null ? 0 : a.commentCount);
        commentLabel.setContentDescription("查看评论，" + Ui.count(a == null ? 0 : a.commentCount) + " 条");
        shareLabel.setCount(a == null ? 0 : a.shareCount);
        shareLabel.setContentDescription("分享，" + Ui.count(a == null ? 0 : a.shareCount));
    }

    private static String buildMetadataLine(Aweme a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        String pub = Aweme.formatPublishDate(a.createTime);
        if (!pub.isEmpty()) {
            sb.append(pub);
        }
        if (a.ipAttribution != null && !a.ipAttribution.isEmpty()) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append("IP属地 ").append(a.ipAttribution);
        }
        if (a.musicTitle != null && !a.musicTitle.isEmpty()) {
            String mt = a.musicTitle;
            if (mt.length() > 18) mt = mt.substring(0, 18) + "…";
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append("♪ ").append(mt);
        }
        return sb.toString();
    }

    public void setFollowed(boolean value) {
        if (followLabel == null) return;
        followLabel.setStaticLabel(value ? "已关注" : "关注", value);
        followLabel.setContentDescription(value ? "已关注作者" : "关注作者");
    }

    public void setLiked(boolean value) {
        setLiked(value, false);
    }

    public void setLiked(boolean value, boolean animate) {
        liked = value;
        long cnt = item == null ? 0 : item.diggCount;
        diggLabel.setCountAndState(cnt, value, animate);
        diggLabel.setContentDescription((value ? "已点赞，" : "点赞，") + Ui.count(cnt));
    }

    public void setDigg(long count, boolean value) {
        setDigg(count, value, false);
    }

    public void setDigg(long count, boolean value, boolean animate) {
        liked = value;
        diggLabel.setCountAndState(count, value, animate);
        diggLabel.setContentDescription((value ? "已点赞，" : "点赞，") + Ui.count(count));
        if (item != null) {
            commentLabel.setCount(item.commentCount);
            commentLabel.setContentDescription("查看评论，" + Ui.count(item.commentCount) + " 条");
            collectLabel.setCountAndState(item.collectCount, item.userCollected == 1, false);
            shareLabel.setCount(item.shareCount);
        }
    }

    public void setCollect(long count, boolean value, boolean animate) {
        collected = value;
        collectLabel.setCountAndState(count, value, animate);
        collectLabel.setContentDescription((value ? "已收藏，" : "收藏，") + Ui.count(count));
    }

    private void startTimelineDanmaku() {
        if (released || standbyMode || !wantPlay || item == null || !App.get().store().danmakuOn()) return;
        long pos = prepared ? position() : Math.max(0L, restorePosition);
        ensureDanmakuBucketsAround(pos);
        handler.removeCallbacks(danmakuPump);
        handler.postDelayed(danmakuPump, 120L);
    }

    private void ensureDanmakuBucketsAround(long posMs) {
        final Aweme a = item;
        if (a == null || a.id == null || a.id.isEmpty() || released || standbyMode) return;
        if (danmakuServerTotal == 0L) return;
        long dur = duration();
        if (dur <= 0) dur = a.durationMs;
        int bucket = (int) (Math.max(0L, posMs) / DANMAKU_SEGMENT_MS);
        requestDanmakuBucket(a, bucket, dur);
        long offsetInBucket = Math.max(0L, posMs) % DANMAKU_SEGMENT_MS;
        if (offsetInBucket >= DANMAKU_SEGMENT_MS - DANMAKU_PREFETCH_AHEAD_MS) {
            long nextStart = (bucket + 1L) * DANMAKU_SEGMENT_MS;
            if (dur <= 0 || nextStart < dur) {
                requestDanmakuBucket(a, bucket + 1, dur);
            }
        }
    }

    private void requestDanmakuBucket(final Aweme a, final int bucket, final long knownDur) {
        if (bucket < 0 || bucket > 120 || !loadedDanmakuBuckets.add(bucket)) return;
        final long gen = danmakuGeneration;
        final long startMs = bucket * DANMAKU_SEGMENT_MS;
        final long endMs = startMs + DANMAKU_SEGMENT_MS;
        final long dur = Math.max(endMs, knownDur > 0 ? knownDur : a.durationMs);
        Async.runBg(() -> App.get().api().danmakuSegment(a.id, dur, startMs, endMs), (seg, err) -> {
            if (released || gen != danmakuGeneration || item != a) return;
            if (seg == null) {
                loadedDanmakuBuckets.remove(bucket);
                return;
            }
            danmakuServerTotal = seg.total;
            if (!seg.entries.isEmpty()) {
                boolean added = false;
                for (DouyinApi.DanmakuEntry e : seg.entries) {
                    String key = !e.id.isEmpty() ? e.id : (e.offsetMs + "|" + e.text);
                    if (loadedDanmakuIds.add(key)) {
                        timelineDanmaku.add(e);
                        added = true;
                    }
                }
                if (added) {
                    Collections.sort(timelineDanmaku);
                    long curPos = prepared ? position() : Math.max(0L, restorePosition);
                    long anchor = lastDanmakuMediaPos >= 0L
                            ? Math.min(lastDanmakuMediaPos, curPos)
                            : Math.max(0L, curPos - 800L);
                    danmakuCursor = lowerBoundDanmaku(timelineDanmaku, anchor);
                }
            }
            if (App.get().store().danmakuOn() && wantPlay && !timelineDanmaku.isEmpty()) {
                handler.removeCallbacks(danmakuPump);
                handler.post(danmakuPump);
            }
        });
    }

    private static int lowerBoundDanmaku(List<DouyinApi.DanmakuEntry> list, long targetMs) {
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).offsetMs < targetMs) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private static String normalizeDanmakuText(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("\\[[^\\]]{1,6}\\]", "")
                .replaceAll("\\s+", "")
                .trim();
    }

    private void onDanmakuUserSeek(long targetPosMs, long deltaMs) {
        if (Math.abs(deltaMs) >= 3000L) danmaku.clear();
        if (deltaMs < 0) {
            emittedDanmakuKeys.clear();
            recentDanmakuTexts.clear();
        }
        lastDanmakuMediaPos = -1L;
        if (!timelineDanmaku.isEmpty()) {
            danmakuCursor = lowerBoundDanmaku(timelineDanmaku, Math.max(0L, targetPosMs - 300L));
        }
        if (wantPlay && !standbyMode && App.get().store().danmakuOn()) {
            ensureDanmakuBucketsAround(targetPosMs);
        }
    }

    private final Runnable danmakuPump = new Runnable() {
        @Override public void run() {
            if (!wantPlay || released || standbyMode || !App.get().store().danmakuOn()) return;
            if (!isPlaying()) {
                handler.postDelayed(this, 300L);
                return;
            }
            long pos = position();
            ensureDanmakuBucketsAround(pos);
            if (!timelineDanmaku.isEmpty()) {
                boolean jumpedBackward = lastDanmakuMediaPos >= 0L && pos + 800L < lastDanmakuMediaPos;
                boolean jumpedForward = lastDanmakuMediaPos >= 0L && pos > lastDanmakuMediaPos + 2800L;
                if (lastDanmakuMediaPos < 0L || jumpedBackward || jumpedForward) {
                    if (jumpedBackward) {
                        emittedDanmakuKeys.clear();
                        recentDanmakuTexts.clear();
                    }
                    if ((jumpedBackward || jumpedForward) && Math.abs(pos - lastDanmakuMediaPos) >= 3500L) {
                        danmaku.clear();
                    }
                    danmakuCursor = lowerBoundDanmaku(timelineDanmaku, Math.max(0L, pos - 700L));
                }
                int emittedNow = 0;
                while (danmakuCursor < timelineDanmaku.size()) {
                    DouyinApi.DanmakuEntry e = timelineDanmaku.get(danmakuCursor);
                    if (e.offsetMs > pos + 150L) break;
                    danmakuCursor++;
                    if (e.offsetMs + 1500L < pos) continue;
                    String key = !e.id.isEmpty() ? e.id : (e.offsetMs + "|" + e.text);
                    if (!emittedDanmakuKeys.add(key)) continue;
                    String norm = normalizeDanmakuText(e.text);
                    if (norm.isEmpty() || recentDanmakuTexts.contains(norm)) continue;
                    if (emittedNow < 2 && danmaku.add(e.text, false)) {
                        emittedNow++;
                        if (recentDanmakuTexts.size() >= 8) recentDanmakuTexts.pollFirst();
                        recentDanmakuTexts.addLast(norm);
                    }
                }
            }
            lastDanmakuMediaPos = pos;
            handler.postDelayed(this, 200L);
        }
    };

    public void refreshDanmakuSettings() {
        danmaku.applySettings();
        if (App.get().store().danmakuOn() && item != null && wantPlay && renderedFirstFrame) {
            lastDanmakuMediaPos = -1L;
            startTimelineDanmaku();
        } else if (!App.get().store().danmakuOn()) {
            handler.removeCallbacks(danmakuPump);
        }
    }

    public void play() {
        play(true);
    }

    /** autoPlay=false 用于从其他页切回时恢复用户暂停态：照常准备首帧，但不置 playWhenReady。 */
    public void play(boolean autoPlay) {
        boolean wasStandby = standbyMode;
        boolean wasUserPaused = userPaused;
        standbyMode = false;
        wantPlay = true;
        userPaused = !autoPlay;
        paintCenterToggle();
        if (item != null) {
            App.get().api().applyKnownInteractions(item);
            setDigg(item.diggCount, item.userDigged == 1, false);
            setCollect(item.collectCount, item.userCollected == 1, false);
        }
        danmaku.setPaused(!autoPlay);
        if (autoPlay) {
            // 从用户暂停恢复播放时立即收起控制层，不挡画面、不等自动超时
            if (wasUserPaused) hideChromeImmediately();
            else if (chromeVisible) resetChromeTimeout();
        } else {
            showChrome(true);
        }
        if (player == null) {
            if (urls.isEmpty() && item != null) {
                urls = item.playCandidates(App.get().store().quality());
                if (urls.size() > 1) urls = PlayRoute.sort(urls);
            }
            scheduleLoadingSpinner();
            if (!urls.isEmpty()) {
                urlIndex = 0;
                failed = false;
                errorBox.setVisibility(GONE);
                openFirstCandidate();
            } else if (item != null) {
                refreshDetailOrFail();
            }
            return;
        }
        try {
            if (wasStandby && prepared) restorePosition = 0;
            if (wasStandby && textureView != null && shouldUseSurfaceView() && textureView.getVisibility() != VISIBLE) {
                attachVideoSurface(player);
            }
            player.setVolume(1f);
            player.setPlayWhenReady(autoPlay);
            if (autoPlay) player.play();
            applySpeed();
            if (renderedFirstFrame) {
                if (wasStandby) {
                    Diag.i("player", "standby-promote-instant id=" + (item == null ? "?" : item.id));
                }
                hideLoadingSpinner();
                if (autoPlay && item != null && App.get().store().danmakuOn()) {
                    startTimelineDanmaku();
                }
                if (autoPlay && !firstFrameReported) {
                    firstFrameReported = true;
                    if (actions != null) actions.onVideoPlaying();
                } else if (autoPlay && wasStandby && actions != null) {
                    actions.onVideoPlaying();
                }
                if (autoPlay) startTicker();
            } else {
                scheduleLoadingSpinner();
                attemptStarted = SystemClock.elapsedRealtime();
                lastStartupBytes = transferredBytes.get();
                lastBufferedPosition = safeBufferedPosition(player);
                scheduleStartupWatchdog(STARTUP_FAST_FAIL_MS);
                if (prepared) scheduleFirstFrameWatchdog();
            }
        } catch (Exception ignored) {}
    }

    public void pause() {
        pause(false);
    }

    public void pauseSilently() {
        pause(true);
    }

    private void pause(boolean silent) {
        wantPlay = false;
        userPaused = !silent;
        stopTicker();
        paintCenterToggle();
        danmaku.setPaused(true);
        handler.removeCallbacks(danmakuPump);
        hideLoadingSpinner();
        handler.removeCallbacks(startupTimeout);
        handler.removeCallbacks(bufferTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        if (player != null) {
            try {
                player.setPlayWhenReady(false);
                player.pause();
            } catch (Exception ignored) {}
        }
        handler.removeCallbacks(hideChromeTask);
        if (!silent) {
            showChrome();
            if (!hasControlFocus()) focusCenterToggle();
        }
    }

    /** 退到后台或切换页面时保存当前进度并释放硬件解码器，防止多页面占用解码资源。 */
    public void saveAndReleasePlayer() {
        if (prepared && item != null) {
            long pos = position();
            long dur = duration();
            if (dur <= 0) dur = item.durationMs;
            PlaybackMemory.save(item.id, pos, dur);
            restorePosition = PlaybackMemory.get(item.id);
        }
        wantPlay = false;
        userPaused = false;
        standbyMode = false;
        stopTicker();
        handler.removeCallbacks(danmakuPump);
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        danmaku.setPaused(true);
        applyChromeVisibilityNow(false, false);
        hideLoadingSpinner();
        releasePlayer();
    }

    /**
     * 切 tab 时保留当前 ExoPlayer 与硬件解码器，仅暂停并收起控制层。
     * 切回推荐页时 play() 走 player != null 快路径，无需重建解码器和重新拉流缓冲。
     */
    public synchronized void saveAndKeepPlayer() {
        if (prepared && item != null) {
            long pos = position();
            long dur = duration();
            if (dur <= 0) dur = item.durationMs;
            PlaybackMemory.save(item.id, pos, dur);
            restorePosition = PlaybackMemory.get(item.id);
        }
        wantPlay = false;
        userPaused = false;
        standbyMode = false;
        stopTicker();
        handler.removeCallbacks(danmakuPump);
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        handler.removeCallbacks(startupTimeout);
        handler.removeCallbacks(bufferTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        danmaku.setPaused(true);
        applyChromeVisibilityNow(false, false);
        hideLoadingSpinner();
        paintCenterToggle();
        if (player != null) {
            try { player.setPlayWhenReady(false); } catch (Exception ignored) {}
        }
    }

    public boolean wantsPlayback() {
        return wantPlay && !userPaused;
    }

    public void reloadQuality() {
        long pos = prepared ? position() : restorePosition;
        if (item != null && pos > 0) {
            long dur = duration();
            if (dur <= 0) dur = item.durationMs;
            PlaybackMemory.save(item.id, pos, dur);
        }
        setAweme(item, wantPlay);
        if (pos > 0) restorePosition = pos;
    }

    public void applyRepeatSetting() {
        if (player == null) return;
        try {
            player.setRepeatMode(App.get().store().autoNext() ? Player.REPEAT_MODE_OFF : Player.REPEAT_MODE_ONE);
        } catch (Exception ignored) {}
    }

    public void setFullscreenSupported(boolean supported) {
    }

    public void setFullscreen(boolean full) {
    }

    public void setTopBarVisible(boolean visible, boolean animate) {
        if (topBarVisible == visible) return;
        topBarVisible = visible;
        danmaku.setTopInsetPx(Ui.dp(getContext(), visible ? 56 : 6), animate);
    }

    // ------------------------------------------------------------ 控制层显示/隐藏

    private void setControlsFocusable(boolean focusable) {
        if (centerControls != null) {
            centerControls.setDescendantFocusability(focusable
                    ? FOCUS_AFTER_DESCENDANTS : FOCUS_BLOCK_DESCENDANTS);
        }
        for (View btn : new View[]{centerToggle}) {
            if (btn != null) {
                btn.setFocusable(focusable);
                btn.setFocusableInTouchMode(focusable);
            }
        }
        if (rightRail != null) {
            rightRail.setDescendantFocusability(focusable
                    ? FOCUS_AFTER_DESCENDANTS : FOCUS_BLOCK_DESCENDANTS);
        }
    }

    private void syncProgressUi() {
        long pos = prepared ? position() : restorePosition;
        long dur = duration();
        if (dur <= 0 && item != null) dur = item.durationMs;
        if (dur > 0) {
            seek.setProgress((int) Math.min(1000L, pos * 1000L / dur));
        }
        lastTickSec = Math.max(0L, pos / 1000L);
        time.setText(fmt(pos) + " / " + fmt(dur));
    }

    private void applyChromeVisibilityNow(boolean visible, boolean notifyHost) {
        chromeVisible = visible;
        if (!visible) infoPreviewVisible = false;
        chromeBackDown = false;
        centerOkDown = false;
        centerOkRepeated = false;
        setControlsFocusable(visible);
        float a = visible ? 1f : 0f;
        int vis = visible ? VISIBLE : INVISIBLE;
        for (View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            v.setAlpha(a);
            v.setVisibility(vis);
        }
        syncCenterControls();
        if (notifyHost && actions != null) actions.onChromeVisibilityChanged(visible);
    }

    /** 切到新视频时默认自动展示几秒钟的抖音信息与右侧互动数据层（不遮挡画面中央、不抢方向键切视频焦点）。 */
    public void showInfoPreview() {
        if (released || standbyMode || item == null) return;
        if (chromeVisible) {
            resetChromeTimeout();
            return;
        }
        boolean opening = !infoPreviewVisible;
        handler.removeCallbacks(hideInfoPreviewTask);
        infoPreviewVisible = true;
        setControlsFocusable(false);
        syncProgressUi();
        syncCenterControls();
        for (View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            if (opening && v.getVisibility() != VISIBLE) v.setAlpha(0f);
            v.setVisibility(VISIBLE);
            v.animate().alpha(1f).setDuration(180).setInterpolator(Ui.ease()).start();
        }
        handler.postDelayed(hideInfoPreviewTask, INFO_PREVIEW_TIMEOUT_MS);
    }

    public void hideInfoPreview() {
        handler.removeCallbacks(hideInfoPreviewTask);
        if (!infoPreviewVisible) return;
        infoPreviewVisible = false;
        if (chromeVisible) return;
        for (final View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            v.animate().alpha(0f).setDuration(220).setInterpolator(Ui.ease())
                    .withEndAction(() -> {
                        if (!chromeVisible && !infoPreviewVisible) v.setVisibility(INVISIBLE);
                    }).start();
        }
    }

    public void hideInfoPreviewImmediately() {
        handler.removeCallbacks(hideInfoPreviewTask);
        infoPreviewVisible = false;
        if (chromeVisible) return;
        for (View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            v.setAlpha(0f);
            v.setVisibility(INVISIBLE);
        }
    }

    public boolean isInfoPreviewVisible() {
        return infoPreviewVisible && !chromeVisible;
    }

    /** 显示播放控制层，autoHide=true 时无操作 4.5 秒后自动隐藏。 */
    public void showChrome() {
        showChrome(true);
    }

    public void showChrome(boolean autoHide) {
        boolean hudAlreadyVisible = chromeVisible || infoPreviewVisible;
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        infoPreviewVisible = false;
        chromeVisible = true;
        chromeBackDown = false;
        setControlsFocusable(true);
        syncProgressUi();
        for (View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            if (!hudAlreadyVisible) v.setAlpha(0f);
            v.setVisibility(VISIBLE);
            v.animate().alpha(1f).setDuration(160).setInterpolator(Ui.ease()).start();
        }
        syncCenterControls();
        if (actions != null) actions.onChromeVisibilityChanged(true);
        if (autoHide) resetChromeTimeout();
    }

    /** 渐隐控制层并将焦点交回视频本体。 */
    public void hideChrome() {
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        boolean wasVisible = chromeVisible;
        boolean hadFocus = hasControlFocus();
        chromeVisible = false;
        infoPreviewVisible = false;
        chromeBackDown = false;
        centerOkDown = false;
        centerOkRepeated = false;
        setControlsFocusable(false);
        for (final View v : new View[]{bottomText, rightRail}) {
            v.animate().cancel();
            v.animate().alpha(0f).setDuration(180).setInterpolator(Ui.ease())
                    .withEndAction(() -> {
                        if (!chromeVisible && !infoPreviewVisible) v.setVisibility(INVISIBLE);
                    }).start();
        }
        syncCenterControls();
        if (wasVisible && actions != null) actions.onChromeVisibilityChanged(false);
        if (hadFocus && actions != null) actions.onChromeHidden();
    }

    public void hideChromeImmediately() {
        hideChromeImmediately(true);
    }

    public void hideChromeImmediately(boolean restoreFocus) {
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        boolean wasVisible = chromeVisible;
        boolean hadFocus = hasControlFocus();
        applyChromeVisibilityNow(false, wasVisible);
        if (restoreFocus && hadFocus && actions != null) actions.onChromeHidden();
    }

    /** 按确认键唤出控制层，默认聚焦中间的播放/暂停按钮。 */
    public void revealControls() {
        showChrome();
        focusCenterToggle();
    }

    /** 短按右键直接唤出控制层并聚焦右侧操作栏「喜欢」。 */
    public void revealRightRail() {
        showChrome();
        focusRightRail();
    }

    public void focusCenterToggle() {
        if (!chromeVisible) showChrome();
        centerToggle.requestFocus();
        centerToggle.post(() -> {
            if (chromeVisible && !navigationOpen && !hasControlFocus()) centerToggle.requestFocus();
        });
        resetChromeTimeout();
    }

    public void focusRightRail() {
        if (!chromeVisible) showChrome();
        diggLabel.requestFocus();
        diggLabel.post(() -> {
            if (chromeVisible && !navigationOpen && !isRightRailFocused()) diggLabel.requestFocus();
        });
        resetChromeTimeout();
    }

    /** 恢复控制层并把焦点落到右侧栏指定按钮（评论、更多等），供子界面关闭后归位。 */
    public void focusRailButton(int iconType) {
        DouyinRailButton target = railByIcon(iconType);
        if (target == null) return;
        if (!chromeVisible) showChrome(true);
        target.requestFocus();
        target.post(() -> {
            if (chromeVisible && !target.hasFocus()) target.requestFocus();
        });
        resetChromeTimeout();
    }

    public View railButtonView(int iconType) { return railByIcon(iconType); }

    private DouyinRailButton railByIcon(int iconType) {
        if (iconType == IconView.COMMENT) return commentLabel;
        if (iconType == IconView.MORE) return moreLabel;
        return null;
    }

    /** 右侧栏按 ←：暂停态先回中心播放键；菜单态（无中心键）回顶部导航；否则收起控制层。 */
    private void handleHorizontalLeftFromChrome() {
        if (userPaused) {
            focusCenterToggle();
        } else if (navigationOpen) {
            if (actions != null) actions.onExitToNavigation();
        } else {
            hideChrome();
        }
    }

    public void moveChromeHorizontalFocus(int dir) {
        if (!chromeVisible) return;
        if (isCenterToggleFocused()) {
            if (dir > 0) focusRightRail();
        } else if (isRightRailFocused()) {
            if (dir < 0) handleHorizontalLeftFromChrome();
        } else {
            if (dir < 0) {
                handleHorizontalLeftFromChrome();
            } else {
                focusRightRail();
            }
        }
    }

    public void resetChromeTimeout() {
        handler.removeCallbacks(hideChromeTask);
        if (chromeVisible && !userPaused && wantPlay) {
            handler.postDelayed(hideChromeTask, CHROME_TIMEOUT_MS);
        }
    }

    public boolean isCenterToggleFocused() {
        return centerToggle != null && centerToggle.hasFocus();
    }

    public boolean isCenterControlsFocused() {
        return isCenterToggleFocused();
    }

    public boolean isRightRailFocused() {
        for (View b : controlButtons) {
            if (b.hasFocus()) return true;
        }
        return false;
    }

    public boolean hasControlFocus() {
        return isCenterControlsFocused() || isRightRailFocused();
    }

    public boolean isChromeVisible() {
        return chromeVisible;
    }

    public boolean isUserPaused() {
        return userPaused;
    }

    /**
     * 控制层显示期间的遥控器处理：
     * - 菜单态（顶部导航同显，中心键隐藏）：右侧栏顶部按 ↑ 回顶部导航，← 收起操作界面。
     * - 暂停态（中心键与右侧栏同显，无顶栏）：↑/↓/←/→ 只在中心键与右侧栏之间选择，不唤出顶栏。
     * - 播放态仅右侧栏：↑/← 收起控制层回纯净播放。
     */
    public boolean handleChromeKey(KeyEvent event) {
        if (!chromeVisible) return false;
        int key = event.getKeyCode();
        int act = event.getAction();
        if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE
                || key == KeyEvent.KEYCODE_BUTTON_B) {
            if (act == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) chromeBackDown = true;
                return true;
            }
            if (act == KeyEvent.ACTION_UP) {
                boolean fire = chromeBackDown && !event.isCanceled();
                chromeBackDown = false;
                if (fire) hideChrome();
                return true;
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (!hasControlFocus()) return false;
            if (act == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                resetChromeTimeout();
                if (isCenterControlsFocused()) {
                    if (key == KeyEvent.KEYCODE_DPAD_UP) {
                        // 仅菜单态回顶部导航；暂停态不唤出顶栏，避免与右侧栏选择混淆
                        if (navigationOpen && actions != null) actions.onExitToNavigation();
                    } else {
                        focusRightRail();
                    }
                } else if (isRightRailFocused()) {
                    moveRightRailFocus(key);
                }
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (act == KeyEvent.ACTION_DOWN) {
                resetChromeTimeout();
                if (event.getRepeatCount() == 0) {
                    centerOkDown = true;
                    centerOkRepeated = false;
                }
                return true;
            }
            if (act == KeyEvent.ACTION_UP) {
                boolean shouldClick = centerOkDown && !centerOkRepeated && !event.isCanceled();
                centerOkDown = false;
                centerOkRepeated = false;
                if (shouldClick) {
                    resetChromeTimeout();
                    if (isCenterToggleFocused()) {
                        centerToggle.performClick();
                    } else {
                        View focused = findFocusedRightControl();
                        if (focused != null) focused.performClick();
                        else {
                            focusCenterToggle();
                            centerToggle.performClick();
                        }
                    }
                }
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (act == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && actions != null) {
                actions.onPlayPause();
            }
            return true;
        }
        return false;
    }

    private View findFocusedRightControl() {
        for (View b : controlButtons) {
            if (b.hasFocus()) return b;
        }
        return null;
    }

    private void moveRightRailFocus(int key) {
        List<View> visible = new ArrayList<>();
        for (View b : controlButtons) {
            if (b.getVisibility() == VISIBLE) visible.add(b);
        }
        if (visible.isEmpty()) return;
        View focused = findFocusedRightControl();
        int idx = visible.indexOf(focused);
        if (idx < 0) {
            diggLabel.requestFocus();
            return;
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP) {
            if (idx == 0) {
                if (navigationOpen) {
                    if (actions != null) actions.onExitToNavigation();
                } else if (userPaused) {
                    focusCenterToggle();
                } else {
                    hideChrome();
                }
            } else {
                visible.get(idx - 1).requestFocus();
            }
        } else {
            if (idx + 1 < visible.size()) {
                visible.get(idx + 1).requestFocus();
            }
        }
    }

    public boolean isPrepared() {
        return player != null && prepared && !released;
    }

    public boolean isPlaying() {
        if (released) return false;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            return playingState;
        }
        try {
            return player != null && player.isPlaying();
        } catch (Exception e) {
            return playingState;
        }
    }

    public long seekBy(long deltaMs) {
        if (player == null || !prepared) {
            if (item == null || item.durationMs <= 0 || released || failed) return -1;
            long dur = item.durationMs;
            long maxPos = deltaMs > 0 ? Math.max(0L, dur - 500L) : Math.max(0L, dur - 1L);
            long pos = Math.max(0L, Math.min(maxPos, restorePosition + deltaMs));
            restorePosition = pos;
            if (player != null) {
                try { player.seekTo(pos); } catch (Exception ignored) {}
            }
            lastTickSec = -1;
            onDanmakuUserSeek(pos, deltaMs);
            updateProgress(pos, dur);
            return pos;
        }
        try {
            long dur = player.getDuration();
            if (dur <= 0 || dur == C.TIME_UNSET) return -1;
            long maxPos = deltaMs > 0 ? Math.max(0L, dur - 500L) : Math.max(0L, dur - 1L);
            long cur = Math.max(0L, player.getCurrentPosition());
            long pos = Math.max(0L, Math.min(maxPos, cur + deltaMs));
            player.seekTo(pos);
            lastTickSec = -1;
            onDanmakuUserSeek(pos, pos - cur);
            updateProgress(pos, dur);
            if (wantPlay && !userPaused && !standbyMode) {
                if (!player.getPlayWhenReady()) player.setPlayWhenReady(true);
                startTicker();
            }
            return pos;
        } catch (Exception ignored) {
            return -1;
        }
    }

    public long position() {
        try {
            return player != null && prepared ? Math.max(0, player.getCurrentPosition()) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public long duration() {
        try {
            long dur = player != null && prepared ? player.getDuration() : 0;
            return dur == C.TIME_UNSET ? 0 : Math.max(0, dur);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 当前是否持有存活的 ExoPlayer 实例（用于单解码器无黑屏原地换源）。 */
    public synchronized boolean hasLivePlayer() {
        return !released && !standbyMode && player != null;
    }

    /**
     * 参考 lvguo-core：将下一条视频直接追加到当前 ExoPlayer 播放队列中，
     * 由单解码器在后台提前缓冲头部与首帧，切集时 0ms 无黑屏切换且不占第二路硬解。
     */
    public synchronized boolean queueNext(Aweme next) {
        if (App.isLegacyPlatform() || App.isLowRamDevice() || released || standbyMode || player == null || next == null
                || next.id == null || next.id.isEmpty()) return false;
        if (next.id.equals(queuedNextId)
                && player.getMediaItemCount() > player.getCurrentMediaItemIndex() + 1) {
            return true;
        }
        List<String> cand = next.playCandidates(App.get().store().quality());
        if (cand.isEmpty()) return false;
        if (cand.size() > 1) cand = PlayRoute.sort(cand);
        String nextUrl = cand.get(0);
        if (nextUrl == null || !nextUrl.startsWith("http")) return false;
        try {
            int curIdx = player.getCurrentMediaItemIndex();
            if (player.getMediaItemCount() > curIdx + 1) {
                player.removeMediaItems(curIdx + 1, player.getMediaItemCount());
            }
            MediaItem mi = new MediaItem.Builder()
                    .setUri(nextUrl)
                    .setMediaId(next.id)
                    .build();
            player.addMediaItem(mi);
            queuedNextId = next.id;
            queuedNextAweme = next;
            queuedNextUrls = cand;
            Diag.i("player", "queued-next id=" + next.id + " host=" + Diag.host(nextUrl));
            return true;
        } catch (Throwable t) {
            Diag.w("player", "queueNext failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    public synchronized boolean hasQueuedNext(String awemeId) {
        if (released || standbyMode || player == null
                || awemeId == null || awemeId.isEmpty()) return false;
        try {
            return awemeId.equals(queuedNextId)
                    && player.getMediaItemCount() > player.getCurrentMediaItemIndex() + 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 无感切换到已入队的下一条视频（不销毁 ExoPlayer、不释放硬解、不黑屏）。 */
    public synchronized boolean advanceToQueuedNext(Aweme next, boolean alreadyAutoAdvanced) {
        if (released || standbyMode || player == null || next == null) return false;
        try {
            if (!alreadyAutoAdvanced) {
                if (player.getMediaItemCount() <= player.getCurrentMediaItemIndex() + 1) return false;
                player.seekToNextMediaItem();
            }
            int curIdx = player.getCurrentMediaItemIndex();
            if (curIdx > 0) {
                player.removeMediaItems(0, curIdx);
            }
            List<String> nextUrls = (next.id != null && next.id.equals(queuedNextId) && queuedNextUrls != null)
                    ? queuedNextUrls : next.playCandidates(App.get().store().quality());
            if (nextUrls.size() > 1) nextUrls = PlayRoute.sort(nextUrls);
            queuedNextId = "";
            queuedNextAweme = null;
            queuedNextUrls = null;

            resetStateForInPlaceSwitch(next, nextUrls);
            player.setRepeatMode(App.get().store().autoNext() ? Player.REPEAT_MODE_OFF : Player.REPEAT_MODE_ONE);
            player.setVolume(1f);
            player.setPlayWhenReady(true);
            int st = player.getPlaybackState();
            if (st == Player.STATE_IDLE) {
                player.prepare();
                st = player.getPlaybackState();
            }
            prepared = (st == Player.STATE_READY);
            playingState = player.isPlaying();
            showInfoPreview();
            if (prepared) {
                applyVideoSize(player.getVideoSize());
                if (alreadyAutoAdvanced) {
                    markFirstFrameReady("auto");
                } else {
                    scheduleFirstFrameWatchdog();
                }
                startTicker();
            } else {
                scheduleStartupWatchdog(STARTUP_FAST_FAIL_MS);
                scheduleLoadingSpinner();
                if (playingState) startTicker();
            }
            Diag.i("player", "seamless-next id=" + next.id + " ready=" + prepared
                    + " playing=" + playingState + " auto=" + alreadyAutoAdvanced);
            return true;
        } catch (Throwable t) {
            Diag.w("player", "advanceToQueuedNext failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 保活原地换源（上划或跳转时复用当前 ExoPlayer + SurfaceView，旧帧保底直至新首帧出画，避免黑屏与解码器重建）。 */
    public synchronized boolean replaceAwemeInPlace(Aweme a) {
        if (released || standbyMode || player == null || a == null) return false;
        String q = App.get().store().quality();
        List<String> cand = a.playCandidates(q);
        if (cand.isEmpty()) return false;
        if (cand.size() > 1) cand = PlayRoute.sort(cand);
        String url = cand.get(0);
        if (url == null || !url.startsWith("http")) return false;
        try {
            VideoCache.cancelPreload();
            queuedNextId = "";
            queuedNextAweme = null;
            queuedNextUrls = null;
            resetStateForInPlaceSwitch(a, cand);
            MediaItem mi = new MediaItem.Builder()
                    .setUri(url)
                    .setMediaId(a.id != null ? a.id : url)
                    .build();
            if (restorePosition > 0) {
                player.setMediaItem(mi, restorePosition);
            } else {
                player.setMediaItem(mi);
            }
            player.setRepeatMode(App.get().store().autoNext() ? Player.REPEAT_MODE_OFF : Player.REPEAT_MODE_ONE);
            player.setVolume(1f);
            player.setPlayWhenReady(true);
            player.prepare();
            scheduleStartupWatchdog(STARTUP_FAST_FAIL_MS);
            scheduleLoadingSpinner();
            showInfoPreview();
            startTicker();
            Diag.i("player", "replace-in-place id=" + a.id + " host=" + Diag.host(url));
            return true;
        } catch (Throwable t) {
            Diag.w("player", "replaceAwemeInPlace failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    /** 单播放器原地切集时的轻量跟手滑入动效（只滑信息层，不移动 SurfaceView）。 */
    public void playSlideInEffect(int dir) {
        float h = getHeight() > 0 ? getHeight() : Ui.dp(getContext(), 720);
        float shift = dir > 0 ? h * 0.28f : -h * 0.28f;
        if (bottomText != null && (infoPreviewVisible || chromeVisible)) {
            bottomText.animate().cancel();
            bottomText.setVisibility(VISIBLE);
            bottomText.setTranslationY(shift * 0.35f);
            bottomText.animate().translationY(0f).alpha(1f).setDuration(160)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
        }
    }

    private void markFirstFrameReady(String source) {
        if (released || standbyMode) return;
        renderedFirstFrame = true;
        handler.removeCallbacks(firstFrameTimeout);
        restorePosition = 0;
        if (player != null) applyVideoSizeNow(player.getVideoSize());
        hideLoadingSpinner();
        if (infoPreviewVisible && !chromeVisible) {
            handler.removeCallbacks(hideInfoPreviewTask);
            handler.postDelayed(hideInfoPreviewTask, INFO_PREVIEW_TIMEOUT_MS);
        }
        if (!firstFrameReported) {
            firstFrameReported = true;
            long firstFrameMs = SystemClock.elapsedRealtime() - attemptStarted;
            if (firstFrameMs <= 3200L) PlayRoute.recordSuccess(currentUrl(), firstFrameMs);
            else if (firstFrameMs >= 6500L) PlayRoute.recordFailure(currentUrl());
            Diag.i("player", "first-frame src=" + source + " elapsed=" + firstFrameMs + " idx=" + urlIndex);
            if (wantPlay && item != null && App.get().store().danmakuOn()) {
                startTimelineDanmaku();
            }
            if (actions != null) actions.onVideoPlaying();
        }
    }

    private void resetStateForInPlaceSwitch(Aweme a, List<String> newUrls) {
        App.get().api().applyKnownInteractions(a);
        item = a;
        itemGeneration++;
        detailRefreshed = false;
        rotationDegrees = 0;
        auto4kDowngraded = false;
        videoW = a.videoWidth;
        videoH = a.videoHeight;
        wantPlay = true;
        userPaused = false;
        standbyMode = false;
        lastTickSec = -1;
        long savedPos = PlaybackMemory.get(a.id);
        long initDur = a.durationMs;
        if (initDur > 0L && savedPos >= initDur) savedPos = 0L;
        restorePosition = savedPos;
        liked = a.userDigged == 1;
        collected = a.userCollected == 1;
        prepared = false;
        renderedFirstFrame = false;
        firstFrameReported = false;
        playbackRebuffers = 0;
        failed = false;
        urlIndex = 0;
        urls = newUrls != null ? newUrls : new ArrayList<>();
        attemptStarted = SystemClock.elapsedRealtime();
        transferredBytes.set(0L);
        lastStartupBytes = 0L;
        lastBufferedPosition = 0L;
        rebufferStartBytes = 0L;
        rebufferStartPosition = 0L;
        errorBox.setVisibility(GONE);
        handler.removeCallbacks(hideChromeTask);
        handler.removeCallbacks(hideInfoPreviewTask);
        handler.removeCallbacks(startupTimeout);
        handler.removeCallbacks(bufferTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        applyChromeVisibilityNow(false, false);
        hideLoadingSpinner();
        bindAwemeMetadata(a);
        seek.setProgress(initDur > 0L && restorePosition > 0L
                ? (int) Math.min(1000L, restorePosition * 1000L / initDur) : 0);
        time.setText(fmt(restorePosition) + " / " + fmt(initDur));
        danmakuGeneration++;
        timelineDanmaku.clear();
        loadedDanmakuIds.clear();
        loadedDanmakuBuckets.clear();
        emittedDanmakuKeys.clear();
        recentDanmakuTexts.clear();
        danmakuCursor = 0;
        lastDanmakuMediaPos = -1L;
        danmakuServerTotal = -1L;
        danmaku.clear();
        danmaku.setTopInsetPx(Ui.dp(getContext(), topBarVisible ? 56 : 6), false);
        danmaku.applySettings();
        danmaku.setPaused(false);
        handler.removeCallbacks(danmakuPump);
        paintCenterToggle();
    }

    public synchronized void releasePlayer() {
        stopTicker();
        queuedNextId = "";
        queuedNextAweme = null;
        queuedNextUrls = null;
        handler.removeCallbacks(startupTimeout);
        handler.removeCallbacks(bufferTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        renderedFirstFrame = false;
        firstFrameReported = false;
        if (warmPlayer != null) {
            try { warmPlayer.release(); } catch (Throwable ignored) {}
            warmPlayer = null;
        }
        if (player != null) {
            try { player.clearVideoSurfaceView(surfaceView); } catch (Throwable ignored) {}
            if (textureView != null) {
                try { player.clearVideoTextureView(textureView); } catch (Throwable ignored) {}
            }
            try { player.stop(); } catch (Throwable ignored) {}
            try { player.release(); } catch (Throwable ignored) {}
            player = null;
        }
        surfaceView.setVisibility(GONE);
        if (textureView != null) textureView.setVisibility(GONE);
        prepared = false;
    }

    public void releaseAll() {
        released = true;
        playingState = false;
        standbyMode = false;
        hideLoadingSpinner();
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        danmaku.clear();
    }

    /** 长按左右键拖动进度时的落点预览：只移动进度条，不 seek 播放器，画面继续播不暂停。 */
    public void previewSeekProgress(long pos) {
        long dur = duration();
        if (dur <= 0 && item != null) dur = item.durationMs;
        if (dur <= 0) return;
        seekPreviewPos = Math.max(0L, Math.min(dur, pos));
        seek.setProgress((int) Math.min(1000L, seekPreviewPos * 1000L / dur));
    }

    public void clearSeekPreview() {
        seekPreviewPos = -1L;
    }

    private void updateProgress(long pos, long dur) {
        long cleanDur = dur == C.TIME_UNSET ? 0 : dur;
        if (cleanDur > 0 && seekPreviewPos < 0L) {
            seek.setProgress((int) Math.min(1000L, pos * 1000L / cleanDur));
        }
        if (chromeVisible || infoPreviewVisible) {
            long sec = Math.max(0L, pos / 1000L);
            if (sec != lastTickSec) {
                lastTickSec = sec;
                time.setText(fmt(pos) + " / " + fmt(cleanDur));
            }
        }
        if (item != null && !standbyMode && prepared) {
            PlaybackMemory.save(item.id, pos, cleanDur);
        }
        if (listener != null) listener.onProgress(this, pos, cleanDur);
    }

    private void startTicker() {
        if (tickerRunning || released || !isAttachedToWindow()) return;
        tickerRunning = true;
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    private void stopTicker() {
        tickerRunning = false;
        handler.removeCallbacks(ticker);
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!tickerRunning || released || player == null || !isAttachedToWindow()) {
                tickerRunning = false;
                return;
            }
            try {
                int st = player.getPlaybackState();
                boolean playing = player.isPlaying();
                if (playing) {
                    long pos = Math.max(0, player.getCurrentPosition());
                    if (!renderedFirstFrame && st == Player.STATE_READY
                            && (pos > 20L || SystemClock.elapsedRealtime() - attemptStarted >= 120L)) {
                        markFirstFrameReady("ticker");
                    }
                    long dur = player.getDuration();
                    updateProgress(pos, dur);
                    handler.postDelayed(this, renderedFirstFrame ? 500 : 80);
                } else if (wantPlay && !standbyMode && player.getPlayWhenReady()
                        && (st == Player.STATE_READY || st == Player.STATE_BUFFERING)) {
                    handler.postDelayed(this, 100);
                } else {
                    tickerRunning = false;
                }
            } catch (Exception ignored) {
                tickerRunning = false;
            }
        }
    };

    public static String fmt(long ms) {
        long s = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }
}
