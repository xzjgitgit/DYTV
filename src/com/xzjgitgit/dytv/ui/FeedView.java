package com.xzjgitgit.dytv.ui;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.xzjgitgit.dytv.App;
import com.xzjgitgit.dytv.model.Aweme;
import com.xzjgitgit.dytv.net.DouyinApi;
import com.xzjgitgit.dytv.util.Async;
import com.xzjgitgit.dytv.util.PlaybackMemory;
import com.xzjgitgit.dytv.util.VideoCache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 全屏推荐流。未呼出控制层时短按/长按左右方向键快退或快进，控制层显示时左右移动焦点，上下切换视频。
 * 单击 OK 播放/暂停，双击 OK 点赞，长按 OK 打开操作面板。鼠标点击全部可用。
 */
public class FeedView extends FrameLayout {
    public interface Host {
        void onOpenProfile(Aweme a);
        void onShare(Aweme a);
        void onLoginRequired();
        void onNearEnd();
        void onProgressSave(Aweme a, long positionMs);
        void onTabStep(int dir);
        boolean supportsFullscreen();
        boolean isFullscreen();
        void onToggleFullscreen();
        void onPlaybackError(Aweme a);
        default void onChromeVisibilityChanged(boolean visible) {}
        default void onItemChanged(Aweme a) {}
        default void onFirstFrame() {}
        default void openTopNavigation() {}
    }

    private final List<Aweme> items = new ArrayList<>();
    private final Set<String> sessionIds = new HashSet<>();
    private boolean dedupWithStore;
    private String lastWatchedId;
    private boolean lastWatchedFinished;
    private final VideoPage[] pages = new VideoPage[2];
    private final int[] slotIndex = {-1, -1};
    private final Set<String> pendingLikes = new HashSet<>();
    private final Set<String> pendingFollows = new HashSet<>();
    private final Set<String> pendingCollects = new HashSet<>();
    private android.animation.ValueAnimator slideAnimator;
    private int switchToken;
    private int curSlot = 0;
    private int index = -1;
    private boolean transitioning;
    private boolean firstFrameNotified;
    private boolean playbackEnabled = true;
    /** 切走顶部导航时记住用户暂停态，切回时恢复暂停而不是自动起播。 */
    private boolean pausedBeforeStop;
    private int waitingForNext = -1;
    private boolean pendingManualAdvance;
    private String lastAppliedQuality = "";
    private Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable pendingPreload;

    private long lastTapAt;
    private float downX, downY;
    private boolean tapCandidate;

    private CommentDrawerView commentDrawer;

    private static final long LONG_PRESS_SEEK_MS = 360L;
    /** 首帧稳定后立刻预热下一条视频首帧与下下条首段缓存，保证快滑 0ms 无感切换。 */
    private static final long PRELOAD_DELAY_MS = 120L;

    private int arrowDir;
    private boolean arrowTracking;
    private boolean arrowLongPressed;
    private boolean arrowHeld;
    private int seekSteps;
    private long dragBasePos;
    private long dragOffsetMs;
    private boolean dragActive;
    private TextView seekHud;
    private int consecutiveErrors;
    private Runnable pendingErrorSkip;
    private final Runnable longPressSeek = this::beginLongSeek;
    private final Runnable dismissSeek = this::hideSeekHud;
    private final Runnable seekTick = new Runnable() {
        @Override public void run() {
            if (arrowHeld) {
                stepSeek();
                handler.postDelayed(this, 240);
            }
        }
    };

    private final Runnable togglePlayPause = new Runnable() {
        @Override public void run() {
            if (overlayOpen()) return;
            VideoPage p = pages[curSlot];
            if (p == null) return;
            if (p.wantsPlayback() && waitingForNext < 0) {
                p.pause();
            } else {
                p.play();
            }
        }
    };

    private final Runnable tapToggle = new Runnable() {
        @Override public void run() {
            if (overlayOpen()) return;
            VideoPage p = pages[curSlot];
            if (p == null) return;
            if (p.isChromeVisible()) p.hideChrome();
            else p.revealControls();
        }
    };

    public FeedView(Context c) {
        super(c);
        setClipChildren(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.BLACK);
        int pageCount = VideoPage.canUseStandbyDecoder() ? 2 : 1;
        for (int i = 0; i < pageCount; i++) {
            pages[i] = new VideoPage(c);
            pages[i].setVisibility(GONE);
            final VideoPage page = pages[i];
            page.setActions(new VideoPage.Actions() {
                @Override public void onLike() { toggleLike(); }
                @Override public void onFollow() { toggleFollow(); }
                @Override public void onCollect() { toggleCollect(); }
                @Override public void onComments() { openComments(); }
                @Override public void onShare() { shareCurrent(); }
                @Override public void onControls() { openPlaybackSettings(0); }
                @Override public void onReplay() { replayCurrent(); }
                @Override public void onPlaybackSettings() {
                    if (current() == null || overlayOpen()) return;
                    openPlaybackSettings(0);
                }
                @Override public void onDanmakuSettings() {
                    if (current() == null || overlayOpen()) return;
                    PlayerOverlays.openDanmakuSettings((android.app.Activity) getContext(),
                            pages[curSlot] == null ? null : pages[curSlot].railButtonView(IconView.MORE),
                            FeedView.this::refreshDanmakuSettings, null);
                }
                @Override public void onSeek(int seconds) {
                    long target = page.seekBy(seconds * 1000L);
                    page.showChrome();
                    if (target >= 0) {
                        handler.removeCallbacks(dismissSeek);
                        showSeekHud(seconds < 0 ? -1 : 1, target, page.duration());
                        handler.postDelayed(dismissSeek, 900);
                    }
                }
                @Override public void onPlayPause() { togglePlayPause.run(); }
                @Override public void onRotate() {
                    VideoPage cur = pages[curSlot];
                    if (cur == null) return;
                    int deg = cur.rotateNext();
                    cur.showChrome();
                    flash(deg == 0 ? "画面已恢复默认方向" : "画面已旋转 " + deg + "°");
                }
                @Override public void onProfile() {
                    Aweme a = current();
                    if (a != null && host != null) host.onOpenProfile(a);
                }
                @Override public void onToggleFullscreen() {
                    if (host != null) host.onToggleFullscreen();
                }
                @Override public void onExitToNavigation() {
                    if (host != null) host.openTopNavigation();
                }
                @Override public void onPlaybackError(Aweme a) {
                    handlePlaybackError(a);
                }
                @Override public void onVideoPlaying() {
                    if (pages[curSlot] != page || !playbackEnabled) return;
                    Aweme cur = current();
                    if (cur != null) App.get().store().markFeedSeen(cur.id);
                    consecutiveErrors = 0;
                    cancelErrorSkip();
                    schedulePreloadAround(index);
                    if (!firstFrameNotified) {
                        firstFrameNotified = true;
                        if (host != null) host.onFirstFrame();
                    }
                }
                @Override public void onQueuedNextAutoAdvanced(String mediaId, long oldPosMs) {
                    if (pages[curSlot] != page || !playbackEnabled || transitioning) return;
                    int nextIdx = index + 1;
                    if (nextIdx >= items.size()) return;
                    Aweme next = items.get(nextIdx);
                    if (next == null || mediaId == null || !mediaId.equals(next.id)) return;
                    Aweme old = current();
                    if (old != null) {
                        App.get().store().markFeedSeen(old.id);
                        App.get().api().rememberRecentGid(old.id);
                        PlaybackMemory.clear(old.id);
                        saveWatched(old, Math.max(oldPosMs, 2000L));
                        reportWatchAsync(old, Math.max(oldPosMs, 1000L), true);
                    }
                    index = nextIdx;
                    slotIndex[curSlot] = index;
                    lastAppliedQuality = App.get().store().quality();
                    App.get().store().markFeedSeen(next.id);
                    App.get().api().rememberRecentGid(next.id);
                    page.advanceToQueuedNext(next, true);
                    if (host != null) host.onItemChanged(next);
                    schedulePreloadAround(index);
                    if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
                }
                @Override public void onChromeHidden() {
                    if (!overlayOpen()) requestFocus();
                }
                @Override public void onChromeVisibilityChanged(boolean visible) {
                    if (host != null) host.onChromeVisibilityChanged(visible);
                }
            });
            page.setOnEnded(() -> {
                if (pages[curSlot] != page || !playbackEnabled) return;
                waitingForNext = index;
                if (!advanceWhenReady() && host != null) host.onNearEnd();
            });
            addView(pages[i], new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
        pages[0].setVisibility(VISIBLE);

        setOnTouchListener(new OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                return handleTouch(e);
            }
        });
    }

    private boolean dualPage() {
        return pages[1] != null;
    }

    private void cancelPendingPreload() {
        if (pendingPreload != null) {
            handler.removeCallbacks(pendingPreload);
            pendingPreload = null;
        }
    }

    private void schedulePreloadAround(final int at) {
        cancelPendingPreload();
        if (at < 0 || items.isEmpty() || !playbackEnabled) return;
        pendingPreload = () -> {
            pendingPreload = null;
            if (!isAttachedToWindow() || !playbackEnabled || transitioning || index != at) return;
            VideoPage cur = pages[curSlot];
            if (cur == null || !cur.hasRenderedFrame()) return;
            preloadAround(at);
        };
        // 首帧已出后才开预载窗口，延迟 300ms 避开首屏拉流；低内存与旧平台只预取字节、不起后台解码器。
        long delay = (App.isLowRamDevice() || App.isLegacyPlatform()) ? 300L : PRELOAD_DELAY_MS;
        handler.postDelayed(pendingPreload, delay);
    }

    private void preloadAround(int at) {
        if (at < 0 || items.isEmpty() || !playbackEnabled) return;
        VideoPage cur = pages[curSlot];
        if (cur == null || !cur.hasRenderedFrame()) return;
        if (at + 1 >= items.size()) return;
        boolean preloadOn = App.get().store().preload();
        Aweme next1 = items.get(at + 1);
        Aweme next2 = at + 2 < items.size() ? items.get(at + 2) : null;
        // 低内存与旧平台只预取接下来两条的首段字节到本地缓存，不启动第二路解码器/队列预热；
        // 切条时由 replaceAwemeInPlace 原地换源，命中缓存直接省掉 CDN 首字节与缓冲等待。
        if (App.isLowRamDevice() || App.isLegacyPlatform()) {
            if (preloadOn) VideoCache.preloadUpcoming(getContext(), next1, next2);
            return;
        }
        // 单解码器无感队列预载：把 next1 追加进当前 ExoPlayer 队列，同时预取首段到磁盘缓存
        if (!dualPage() || !VideoPage.canUseStandbyDecoder()) {
            cur.queueNext(next1);
            if (preloadOn) VideoCache.preloadUpcoming(getContext(), next1, next2);
            return;
        }
        // 双页：第二页预解下一条，磁盘缓存预取下下条与再下一条
        if (!preloadOn) return;
        preload(1 - curSlot, at + 1);
        Aweme next3 = at + 3 < items.size() ? items.get(at + 3) : null;
        VideoCache.preloadUpcoming(getContext(), next2, next3);
    }

    public void setHost(Host h) {
        host = h;
        boolean canFull = h != null && h.supportsFullscreen();
        boolean full = canFull && h.isFullscreen();
        for (VideoPage p : pages) {
            if (p == null) continue;
            p.setFullscreenSupported(canFull);
            p.setFullscreen(full);
        }
    }

    public void setFullscreen(boolean full) {
        for (VideoPage p : pages) {
            if (p != null) p.setFullscreen(full);
        }
        if (full && pages[curSlot] != null) pages[curSlot].hideChromeImmediately(false);
    }

    public void setTopBarVisible(boolean visible, boolean animate) {
        for (VideoPage p : pages) {
            if (p != null) p.setTopBarVisible(visible, animate);
        }
    }

    public List<Aweme> items() {
        return items;
    }

    public void setFilterSeenFromStore(boolean enabled) {
        dedupWithStore = enabled;
    }

    public Set<String> sessionItemIds() {
        return new HashSet<>(sessionIds);
    }

    public Aweme current() {
        return index >= 0 && index < items.size() ? items.get(index) : null;
    }

    public boolean menuOpen() {
        return commentDrawer != null;
    }

    public boolean hasVisibleUiMenu() {
        if (commentDrawer != null) return true;
        VideoPage curPage = pages[curSlot];
        if (curPage != null && (curPage.isChromeVisible() || curPage.isInfoPreviewVisible())) return true;
        return seekHud != null && seekHud.getVisibility() == VISIBLE;
    }

    /** 返回键第一步：只关闭弹出子界面（评论抽屉、快进浮层、信息预览），保留右侧栏控制层。 */
    public boolean dismissUiMenu() {
        if (commentDrawer != null) {
            commentDrawer.dismiss();
            return true;
        }
        boolean dismissed = false;
        if (seekHud != null && seekHud.getVisibility() == VISIBLE) {
            stopSeeking();
            hideSeekHud();
            dismissed = true;
        }
        VideoPage curPage = pages[curSlot];
        if (curPage != null && curPage.isInfoPreviewVisible()) {
            curPage.hideInfoPreview();
            requestFocus();
            dismissed = true;
        }
        return dismissed;
    }

    /** 暂停态下返回键先把右侧栏焦点归位到中心播放键，不收起控制层。 */
    public boolean backToCenterIfPaused() {
        VideoPage curPage = pages[curSlot];
        if (curPage == null || !curPage.isChromeVisible() || !curPage.isUserPaused()) return false;
        if (curPage.isCenterToggleFocused() || !curPage.hasControlFocus()) return false;
        curPage.focusCenterToggle();
        return true;
    }

    /** 暂停态中心播放键是否处于选中态（无子界面、无菜单）。 */
    public boolean isPausedCenterFocused() {
        VideoPage curPage = pages[curSlot];
        return !overlayOpen() && curPage != null && curPage.isUserPaused()
                && curPage.isCenterToggleFocused();
    }

    /** 暂停态把焦点归位到中心播放键（如收起菜单后），保持白底选中态。 */
    public boolean focusCenterIfPaused() {
        VideoPage curPage = pages[curSlot];
        if (curPage == null || !curPage.isUserPaused()) return false;
        curPage.focusCenterToggle();
        return true;
    }

    /** 暂停态且控制层已显示：收起顶部菜单时可保留右侧栏，避免隐藏后再淡入闪动。 */
    public boolean isPausedChromeVisible() {
        VideoPage curPage = pages[curSlot];
        return curPage != null && curPage.isUserPaused() && curPage.isChromeVisible();
    }

    /** 返回键第二步：没有子界面可关时才收起播放控制层。 */
    public boolean dismissChrome() {
        VideoPage curPage = pages[curSlot];
        if (curPage != null && curPage.isChromeVisible()) {
            curPage.hideChrome();
            requestFocus();
            return true;
        }
        return false;
    }

    public boolean dismissChromeIfOpen() {
        return dismissChromeIfOpen(true);
    }

    public boolean dismissChromeIfOpen(boolean restoreFocus) {
        if (commentDrawer != null) {
            commentDrawer.dismissImmediately();
            if (restoreFocus) requestFocus();
            return true;
        }
        boolean dismissed = false;
        if (seekHud != null && seekHud.getVisibility() == VISIBLE) {
            stopSeeking();
            hideSeekHud();
            dismissed = true;
        }
        VideoPage curPage = pages[curSlot];
        if (curPage != null && curPage.isChromeVisible()) {
            curPage.hideChromeImmediately(restoreFocus);
            if (restoreFocus) requestFocus();
            dismissed = true;
        } else if (curPage != null && curPage.isInfoPreviewVisible()) {
            curPage.hideInfoPreviewImmediately();
            if (restoreFocus) requestFocus();
            dismissed = true;
        }
        return dismissed;
    }

    public void setNavigationOpen(boolean open) {
        for (VideoPage p : pages) if (p != null) p.setNavigationOpen(open);
    }

    public void showChrome(boolean autoHide) {
        if (commentDrawer != null) return;
        VideoPage curPage = pages[curSlot];
        if (curPage != null && current() != null) {
            curPage.showChrome(autoHide);
        }
    }

    /** 顶栏 ↓ 进入右侧栏；保持顶栏同显，不收起导航。 */
    public void focusRightRail() {
        VideoPage curPage = pages[curSlot];
        if (curPage != null && current() != null) curPage.focusRightRail();
    }

    public boolean hasControlFocus() {
        VideoPage curPage = pages[curSlot];
        return curPage != null && curPage.isChromeVisible() && curPage.hasControlFocus();
    }

    /** 唤出侧边操作栏（遥控器菜单键与顶部导航一起显示）。 */
    public void revealRightRail() {
        if (commentDrawer != null) return;
        VideoPage curPage = pages[curSlot];
        if (curPage != null && current() != null) {
            curPage.revealRightRail();
        }
    }

    public void showInfoPreview() {
        if (commentDrawer != null) return;
        VideoPage curPage = pages[curSlot];
        if (curPage != null && current() != null) {
            curPage.showInfoPreview();
        }
    }

    private boolean overlayOpen() {
        return commentDrawer != null;
    }

    // ------------------------------------------------------------ keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (commentDrawer != null) {
            return commentDrawer.dispatchKeyEvent(event);
        }
        VideoPage curPage = pages[curSlot];
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT) {
            return handleHorizontalKey(event, curPage, key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
        }
        if (key == KeyEvent.KEYCODE_MEDIA_REWIND || key == KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD) {
            return handleMediaSeekKey(event, curPage, -1);
        }
        if (key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || key == KeyEvent.KEYCODE_MEDIA_STEP_FORWARD) {
            return handleMediaSeekKey(event, curPage, 1);
        }
        if (curPage != null && curPage.isChromeVisible()) {
            cancelPendingControls();
            if (curPage.handleChromeKey(event)) return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            switch (key) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (event.getRepeatCount() == 0) {
                        if (index <= 0 && host != null) host.onTabStep(-1);
                        else navigate(index - 1, -1);
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (event.getRepeatCount() == 0) navigate(index + 1, 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    togglePlayPause.run();
                    return true;
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                    || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (!event.isCanceled() && curPage != null) {
                    // 暂停时 pause() 自己唤出控制条；恢复播放时 play() 立即收起，不再强制唤出
                    togglePlayPause.run();
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean handleMediaSeekKey(KeyEvent event, VideoPage curPage, int dir) {
        if (curPage == null || current() == null || transitioning) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            handler.removeCallbacks(dismissSeek);
            long step = event.getRepeatCount() >= 6 && curPage.duration() >= 90000L ? 10000L : 5000L;
            long target = curPage.seekBy(dir * step);
            if (target >= 0) showSeekHud(dir, target, curPage.duration());
            if (curPage.isChromeVisible()) curPage.resetChromeTimeout();
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            handler.removeCallbacks(dismissSeek);
            handler.postDelayed(dismissSeek, 900);
            return true;
        }
        return true;
    }

    private boolean handleHorizontalKey(KeyEvent event, VideoPage curPage, int dir) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                stopSeeking();
                arrowDir = dir;
                arrowTracking = true;
                arrowLongPressed = false;
                seekSteps = 0;
                if (current() != null && !transitioning) {
                    handler.postDelayed(longPressSeek, LONG_PRESS_SEEK_MS);
                }
            } else if (arrowTracking && arrowDir == dir && !arrowLongPressed) {
                beginLongSeek();
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (arrowTracking && arrowDir == dir) {
                boolean wasLong = arrowLongPressed;
                if (wasLong) finishLongSeek();
                stopSeeking();
                if (wasLong) {
                    handler.postDelayed(dismissSeek, 900);
                    if (curPage != null && curPage.isChromeVisible()) curPage.resetChromeTimeout();
                } else if (!event.isCanceled() && curPage != null) {
                    if (!curPage.isChromeVisible()) {
                        long target = curPage.seekBy(dir * 5000L);
                        if (target >= 0) {
                            showSeekHud(dir, target, curPage.duration());
                            handler.postDelayed(dismissSeek, 900);
                        }
                    } else {
                        curPage.moveChromeHorizontalFocus(dir);
                    }
                }
            }
            return true;
        }
        return false;
    }

    private void beginLongSeek() {
        if (!arrowTracking || arrowLongPressed || current() == null || transitioning) return;
        VideoPage p = pages[curSlot];
        if (p == null) return;
        handler.removeCallbacks(longPressSeek);
        arrowLongPressed = true;
        arrowHeld = true;
        seekSteps = 0;
        // 拖动期间只更新落点预览，播放器照常播、不暂停，松手才真跳一次
        dragBasePos = p.position();
        dragOffsetMs = 0;
        dragActive = true;
        showSeekHud(arrowDir, dragBasePos, p.duration());
        p.previewSeekProgress(dragBasePos);
        handler.postDelayed(seekTick, 240);
    }

    private void stopSeeking() {
        handler.removeCallbacks(longPressSeek);
        handler.removeCallbacks(seekTick);
        handler.removeCallbacks(dismissSeek);
        arrowTracking = false;
        arrowLongPressed = false;
        arrowHeld = false;
        seekSteps = 0;
        if (dragActive) {
            dragActive = false;
            VideoPage p = pages[curSlot];
            if (p != null) p.clearSeekPreview();
        }
    }

    private void stepSeek() {
        VideoPage p = pages[curSlot];
        if (p == null || !dragActive) return;
        seekSteps++;
        long dur = p.duration();
        if (dur <= 0 && current() != null) dur = current().durationMs;
        long step = (seekSteps > 6 && dur >= 90000L) ? 10000L : 5000L;
        dragOffsetMs += arrowDir * step;
        long target = Math.max(0L, Math.min(dur > 0 ? dur : Long.MAX_VALUE,
                dragBasePos + dragOffsetMs));
        showSeekHud(arrowDir, target, dur);
        p.previewSeekProgress(target);
        if (p.isChromeVisible()) p.resetChromeTimeout();
    }

    /** 松手时一次性跳到拖动落点；期间未暂停过，播放状态保持原样。 */
    private void finishLongSeek() {
        if (!dragActive) return;
        VideoPage p = pages[curSlot];
        dragActive = false;
        if (p == null) return;
        p.clearSeekPreview();
        long dur = p.duration();
        if (dur <= 0 && current() != null) dur = current().durationMs;
        long target = Math.max(0L, Math.min(dur > 0 ? dur : Long.MAX_VALUE,
                dragBasePos + dragOffsetMs));
        long delta = target - p.position();
        if (Math.abs(delta) >= 500L) {
            long actual = p.seekBy(delta);
            if (actual >= 0) showSeekHud(dragOffsetMs < 0 ? -1 : 1, actual, dur);
        }
    }

    // ------------------------------------------------------------ touch

    private boolean handleTouch(MotionEvent e) {
        if (overlayOpen()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                tapCandidate = true;
                if (!hasFocus()) requestFocus();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(e.getY() - downY) > Ui.dp(this, 60)
                        || Math.abs(e.getX() - downX) > Ui.dp(this, 100)) {
                    tapCandidate = false;
                }
                return true;
            case MotionEvent.ACTION_UP:
                float dx = e.getX() - downX;
                float dy = e.getY() - downY;
                if (Math.abs(dy) > Ui.dp(this, 90) && Math.abs(dy) > Math.abs(dx)) {
                    navigate(index + (dy < 0 ? 1 : -1), dy < 0 ? 1 : -1);
                    tapCandidate = false;
                    return true;
                }
                if (Math.abs(dx) > Ui.dp(this, 110) && Math.abs(dx) > Math.abs(dy)) {
                    if (host != null) host.onTabStep(dx < 0 ? 1 : -1);
                    tapCandidate = false;
                    return true;
                }
                if (tapCandidate) handleTap();
                tapCandidate = false;
                return true;
        }
        return false;
    }

    @Override public boolean dispatchHoverEvent(MotionEvent event) {
        return super.dispatchHoverEvent(event);
    }

    private void handleTap() {
        long now = System.currentTimeMillis();
        if (now - lastTapAt < 300 && lastTapAt > 0) {
            lastTapAt = 0;
            removeCallbacks(tapToggle);
            toggleLike();
        } else {
            lastTapAt = now;
            postDelayed(tapToggle, 260);
        }
    }

    // ------------------------------------------------------------ navigation

    private void navigate(int target, int dir) {
        if (transitioning || items.isEmpty()) return;
        if (target < 0) {
            pendingManualAdvance = false;
            flash("已经是第一个视频");
            return;
        }
        if (target >= items.size()) {
            // 首批先出先播时列表可能尚未补齐：静默记下前切意图，补到后自动滑入下一条，
            // 不弹「正在加载」提示打断观看（看电视客户端惯例，缓冲对用户无感）。
            pendingManualAdvance = true;
            if (host != null) host.onNearEnd();
            return;
        }
        pendingManualAdvance = false;
        consecutiveErrors = 0;
        cancelErrorSkip();
        transitionTo(target, dir);
    }

    private void cancelSlideTransition() {
        if (slideAnimator != null) {
            slideAnimator.cancel();
            slideAnimator = null;
        }
        for (VideoPage p : pages) {
            if (p != null) p.setTranslationY(0f);
        }
    }

    private void transitionTo(int target, int dir) {
        final boolean ended = waitingForNext == index;
        waitingForNext = -1;
        transitioning = true;
        cancelPendingPreload();
        cancelPendingControls();
        cancelSlideTransition();
        final int token = ++switchToken;
        final int oldSlot = curSlot;
        final int newSlot = 1 - curSlot;
        final VideoPage oldPage = pages[oldSlot];
        final Aweme old = current();
        if (old != null) {
            // 无论是否播满 2 秒或是否出帧，只要曾经展示过并被用户划走，一律永久记入已看去重，杜绝秒划跳过后反复重现！
            App.get().store().markFeedSeen(old.id);
            App.get().api().rememberRecentGid(old.id);
            long pos = oldPage.position();
            boolean finished = ended || reachedEnd(old, oldPage, pos);
            if (finished) {
                PlaybackMemory.clear(old.id);
            } else if (oldPage.isPrepared()) {
                long dur = oldPage.duration();
                if (dur <= 0) dur = old.durationMs;
                PlaybackMemory.save(old.id, pos, dur);
            }
            if (pos >= 2000L || oldPage.hasRenderedFrame()) {
                saveWatched(old, pos);
            }
            // 秒划跳过也作为已曝光/未读完上报给抖音历史接口（pre_item_id/pre_item_seen），帮助推荐引擎收敛去重
            reportWatchAsync(old, Math.max(pos, oldPage.hasRenderedFrame() ? 1000L : 300L), finished);
        }
        oldPage.animate().withEndAction(null).cancel();
        oldPage.hideChromeImmediately(false);
        oldPage.hideInfoPreviewImmediately();

        // 无感切换快速路径（参考 lvguo-core）：单解码器模式下复用同一个 ExoPlayer + SurfaceView，
        // 同时配合轻量信息层滑入动效与首段字节预载，既有即时的跟手反馈，又避免销毁/重建硬解导致的卡顿与黑屏；
        // 旧帧保底直至新首帧，尺寸在真实 video-size 后同步到位，切条不叠封面过渡、只闪一次。
        Aweme targetAweme = items.get(target);
        if ((!dualPage() || !VideoPage.canUseStandbyDecoder()) && targetAweme != null) {
            boolean seamlessOk = false;
            if (dir > 0 && target == index + 1 && oldPage.hasQueuedNext(targetAweme.id)) {
                seamlessOk = oldPage.advanceToQueuedNext(targetAweme, false);
            } else if (oldPage.hasLivePlayer()) {
                seamlessOk = oldPage.replaceAwemeInPlace(targetAweme);
            }
            if (seamlessOk) {
                index = target;
                slotIndex[oldSlot] = target;
                lastAppliedQuality = App.get().store().quality();
                App.get().store().markFeedSeen(targetAweme.id);
                App.get().api().rememberRecentGid(targetAweme.id);
                if (host != null) host.onItemChanged(targetAweme);
                if (dir != 0) {
                    oldPage.playSlideInEffect(dir);
                }
                transitioning = false;
                schedulePreloadAround(index);
                if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
                return;
            }
        }

        if (!dualPage()) {
            oldPage.pauseSilently();
            oldPage.releasePlayer();
            index = target;
            slotIndex[0] = target;
            lastAppliedQuality = App.get().store().quality();
            if (targetAweme != null) {
                App.get().store().markFeedSeen(targetAweme.id);
                App.get().api().rememberRecentGid(targetAweme.id);
            }
            if (host != null) host.onItemChanged(targetAweme);
            oldPage.setVisibility(VISIBLE);
            oldPage.setTranslationY(0f);
            oldPage.setAlpha(1f);
            oldPage.setAweme(targetAweme, true);
            if (dir != 0) oldPage.playSlideInEffect(dir);
            transitioning = false;
            schedulePreloadAround(index);
            if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
            return;
        }

        oldPage.pauseSilently();

        final VideoPage targetPage = pages[newSlot];
        targetPage.animate().withEndAction(null).cancel();
        boolean prewarmed = slotIndex[newSlot] == target;
        // Release the previous hardware decoder BEFORE starting the next video whenever
        // standby dual-decoder mode is off; otherwise single-slot TV decoders (e.g. MTK OMX)
        // fail with ENOMEM and fall back to laggy/buggy software decoding.
        if (!VideoPage.canUseStandbyDecoder()) {
            oldPage.releasePlayer();
            if (!prewarmed) oldPage.setVisibility(GONE);
        }
        if (!prewarmed) {
            targetPage.releasePlayer();
            targetPage.setAweme(items.get(target), false);
            slotIndex[newSlot] = target;
        }
        index = target;
        curSlot = newSlot;
        lastAppliedQuality = App.get().store().quality();
        Aweme nowCur = current();
        if (nowCur != null) {
            App.get().store().markFeedSeen(nowCur.id);
            App.get().api().rememberRecentGid(nowCur.id);
        }
        if (host != null) host.onItemChanged(nowCur);

        // 立刻开播目标视频（若已预热首帧则 0ms 无感起播），并默认展示几秒抖音信息与互动计数层
        targetPage.play();
        targetPage.showInfoPreview();

        final float h = getHeight() > 0 ? getHeight() : Ui.dp(this, 720);
        final float offset = dir == 0 ? 0f : (dir > 0 ? h : -h);
        targetPage.setTranslationY(offset);
        targetPage.setAlpha(1f);
        targetPage.setVisibility(VISIBLE);
        bringChildToFront(targetPage);
        if (commentDrawer != null) bringChildToFront(commentDrawer);

        if (dir == 0) {
            oldPage.releasePlayer();
            oldPage.setVisibility(GONE);
            oldPage.setTranslationY(0f);
            slotIndex[oldSlot] = -1;
            targetPage.setTranslationY(0f);
            transitioning = false;
            schedulePreloadAround(index);
            if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
            return;
        }

        final boolean animateOld = oldPage.getVisibility() == VISIBLE;
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(200);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f));
        anim.addUpdateListener(a -> {
            float f = (Float) a.getAnimatedValue();
            float inY = offset * (1f - f);
            targetPage.setTranslationY(inY);
            if (animateOld) oldPage.setTranslationY(inY - offset);
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (slideAnimator == animation) slideAnimator = null;
                targetPage.setTranslationY(0f);
                oldPage.releasePlayer();
                oldPage.setVisibility(GONE);
                oldPage.setTranslationY(0f);
                slotIndex[oldSlot] = -1;
                transitioning = false;
                if (advanceWhenReady()) return;
                if (token == switchToken && App.get().store().preload() && index + 1 < items.size()) {
                    schedulePreloadAround(index);
                }
            }
            @Override public void onAnimationCancel(android.animation.Animator animation) {
                if (slideAnimator == animation) slideAnimator = null;
                transitioning = false;
            }
        });
        slideAnimator = anim;
        anim.start();
        if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
    }

    public void addItems(List<Aweme> more) {
        if (more == null || more.isEmpty()) return;
        int previousSize = items.size();
        Set<String> seen = dedupWithStore ? App.get().store().seenFeedIds() : Collections.emptySet();
        List<Aweme> fallback = new ArrayList<>();
        for (Aweme a : more) {
            if (a == null || a.id == null || a.id.isEmpty() || sessionIds.contains(a.id)) continue;
            if (seen.contains(a.id)) {
                if (items.isEmpty()) fallback.add(a);
            } else {
                items.add(a);
                sessionIds.add(a.id);
            }
        }
        if (items.isEmpty()) {
            for (Aweme a : fallback) if (sessionIds.add(a.id)) items.add(a);
        }
        if (items.size() == previousSize) return;
        if (index < 0 && !items.isEmpty()) {
            pendingManualAdvance = false;
            showAt(0);
        } else if (pendingManualAdvance && !transitioning && !overlayOpen()
                && playbackEnabled && index >= 0 && index + 1 < items.size()) {
            pendingManualAdvance = false;
            transitionTo(index + 1, 1);
        } else if (!advanceWhenReady() && index >= 0 && App.get().store().preload()
                && index + 1 < items.size()) {
            schedulePreloadAround(index);
        }
        if (index >= 0 && items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
    }

    /**
     * 无黑屏平滑替换推荐流：
     * 网络请求期间保持当前视频继续播放，新列表到达后直接从当前画面向上滑入新推荐流第 1 条视频。
     */
    public boolean replaceItemsSmoothly(List<Aweme> fresh) {
        return replaceItemsSmoothly(fresh, true);
    }

    public boolean replaceItemsSmoothly(List<Aweme> fresh, boolean saveOldToCurrentAccount) {
        if (fresh == null || fresh.isEmpty()) return false;
        final Aweme old = current();
        final String oldId = old == null ? "" : old.id;
        Set<String> seen = dedupWithStore ? App.get().store().seenFeedIds() : Collections.emptySet();
        List<Aweme> nextItems = new ArrayList<>();
        List<Aweme> fallback = new ArrayList<>();
        Set<String> addedIds = new HashSet<>();
        for (Aweme a : fresh) {
            if (a == null || a.id == null || a.id.isEmpty() || a.id.equals(oldId)) continue;
            if (!addedIds.add(a.id)) continue;
            if (seen.contains(a.id)) fallback.add(a);
            else nextItems.add(a);
        }
        if (nextItems.isEmpty()) nextItems.addAll(fallback);
        if (nextItems.isEmpty()) {
            for (Aweme a : fresh) {
                if (a != null && a.id != null && !a.id.isEmpty() && addedIds.add(a.id)) {
                    nextItems.add(a);
                }
            }
        }
        if (nextItems.isEmpty()) return false;

        if (items.isEmpty() || index < 0 || pages[curSlot] == null) {
            showItems(nextItems, 0);
            return true;
        }

        if (commentDrawer != null) commentDrawer.dismissImmediately();
        final boolean ended = waitingForNext == index;
        waitingForNext = -1;
        pendingManualAdvance = false;
        transitioning = true;
        consecutiveErrors = 0;
        cancelErrorSkip();
        cancelPendingPreload();
        cancelPendingControls();
        cancelSlideTransition();

        final int token = ++switchToken;
        final int oldSlot = curSlot;
        final int newSlot = 1 - curSlot;
        final VideoPage oldPage = pages[oldSlot];
        if (old != null && saveOldToCurrentAccount) {
            App.get().store().markFeedSeen(old.id);
            App.get().api().rememberRecentGid(old.id);
            long pos = oldPage.position();
            boolean finished = ended || reachedEnd(old, oldPage, pos);
            if (finished) {
                PlaybackMemory.clear(old.id);
            } else if (oldPage.isPrepared()) {
                long dur = oldPage.duration();
                if (dur <= 0) dur = old.durationMs;
                PlaybackMemory.save(old.id, pos, dur);
            }
            if (pos >= 2000L || oldPage.hasRenderedFrame()) {
                saveWatched(old, pos);
            }
            reportWatchAsync(old, Math.max(pos, oldPage.hasRenderedFrame() ? 1000L : 300L), finished);
        }

        oldPage.animate().withEndAction(null).cancel();
        oldPage.hideChromeImmediately(false);
        oldPage.hideInfoPreviewImmediately();
        oldPage.pauseSilently();
        if (!VideoPage.canUseStandbyDecoder()) {
            oldPage.releasePlayer();
        }

        items.clear();
        sessionIds.clear();
        for (Aweme a : nextItems) {
            items.add(a);
            sessionIds.add(a.id);
        }
        if (!dualPage()) {
            oldPage.releasePlayer();
            slotIndex[0] = 0;
            slotIndex[1] = -1;
            index = 0;
            curSlot = 0;
            lastAppliedQuality = App.get().store().quality();
            Aweme first = items.get(0);
            App.get().store().markFeedSeen(first.id);
            App.get().api().rememberRecentGid(first.id);
            if (host != null) host.onItemChanged(first);
            oldPage.setVisibility(VISIBLE);
            oldPage.setTranslationY(0f);
            oldPage.setAlpha(1f);
            oldPage.setAweme(first, true);
            oldPage.playSlideInEffect(1);
            transitioning = false;
            schedulePreloadAround(0);
            if (items.size() - 1 <= 5 && host != null) host.onNearEnd();
            return true;
        }

        final VideoPage targetPage = pages[newSlot];
        targetPage.animate().withEndAction(null).cancel();
        targetPage.releasePlayer();
        targetPage.setAweme(items.get(0), false);
        slotIndex[newSlot] = 0;
        slotIndex[oldSlot] = -1;
        index = 0;
        curSlot = newSlot;
        playbackEnabled = true;
        lastAppliedQuality = App.get().store().quality();

        Aweme nowCur = current();
        if (nowCur != null) {
            App.get().store().markFeedSeen(nowCur.id);
            App.get().api().rememberRecentGid(nowCur.id);
        }
        if (host != null) host.onItemChanged(nowCur);

        targetPage.play();
        targetPage.showInfoPreview();

        final float h = getHeight() > 0 ? getHeight() : Ui.dp(this, 720);
        targetPage.setTranslationY(h);
        targetPage.setAlpha(1f);
        targetPage.setVisibility(VISIBLE);
        bringChildToFront(targetPage);

        final boolean animateOld = oldPage.getVisibility() == VISIBLE;
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(220);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f));
        anim.addUpdateListener(a -> {
            float f = (Float) a.getAnimatedValue();
            float inY = h * (1f - f);
            targetPage.setTranslationY(inY);
            if (animateOld) oldPage.setTranslationY(inY - h);
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (slideAnimator == animation) slideAnimator = null;
                targetPage.setTranslationY(0f);
                oldPage.releasePlayer();
                oldPage.setVisibility(GONE);
                oldPage.setTranslationY(0f);
                slotIndex[oldSlot] = -1;
                transitioning = false;
                if (advanceWhenReady()) return;
                if (token == switchToken && App.get().store().preload() && index + 1 < items.size()) {
                    schedulePreloadAround(index);
                }
            }

            @Override public void onAnimationCancel(android.animation.Animator animation) {
                if (slideAnimator == animation) slideAnimator = null;
                transitioning = false;
            }
        });
        slideAnimator = anim;
        anim.start();
        if (items.size() - 1 - index <= 5 && host != null) host.onNearEnd();
        return true;
    }

    /**
     * 当后台云端历史同步完成、或用户修改了「推荐视频时效」后，
     * 实时清理当前播放位置之后尚未播放的已看视频与超期旧视频，确保下一条直接是新鲜未看内容。
     */
    public void pruneQueuedSeenAndOld() {
        if (!dedupWithStore || items.isEmpty() || index < 0 || transitioning) return;
        com.xzjgitgit.dytv.util.Store store = App.get().store();
        Set<String> seen = store.seenFeedIds();
        int maxAgeDays = store.feedMaxAgeDays();
        long minCreateMs = maxAgeDays > 0 ? (System.currentTimeMillis() - maxAgeDays * 86_400_000L) : 0L;
        int removed = 0;
        for (int i = items.size() - 1; i > index; i--) {
            Aweme a = items.get(i);
            if (a == null) continue;
            long createMs = a.createTime <= 0L ? 0L
                    : (a.createTime < 10_000_000_000L ? a.createTime * 1000L : a.createTime);
            boolean tooOld = minCreateMs > 0L && createMs > 0L && createMs < minCreateMs;
            if (seen.contains(a.id) || tooOld) {
                items.remove(i);
                removed++;
            }
        }
        if (removed > 0) {
            int standby = 1 - curSlot;
            slotIndex[standby] = -1;
            VideoPage standbyPage = pages[standby];
            if (standbyPage != null) {
                standbyPage.setStandby(true);
                standbyPage.setVisibility(GONE);
            }
            if (playbackEnabled && App.get().store().preload() && index + 1 < items.size()) {
                schedulePreloadAround(index);
            }
            if (items.size() - 1 - index <= 4 && host != null) {
                host.onNearEnd();
            }
        }
    }

    public void showItems(List<Aweme> initial, int start) {
        clearItems();
        playbackEnabled = true;
        consecutiveErrors = 0;
        cancelErrorSkip();
        if (initial == null || initial.isEmpty()) return;
        for (Aweme a : initial) {
            if (a != null && a.id != null) {
                items.add(a);
                sessionIds.add(a.id);
            }
        }
        if (!items.isEmpty()) showAt(Math.max(0, Math.min(start, items.size() - 1)));
    }

    public void clearItems() {
        if (commentDrawer != null) commentDrawer.dismissImmediately();
        boolean keepPlayback = playbackEnabled;
        stop();
        // 换账号/重建推荐流时旧账号的暂停态不再有效，避免残留标记在新流上误暂停
        pausedBeforeStop = false;
        playbackEnabled = keepPlayback;
        cancelSlideTransition();
        cancelErrorSkip();
        waitingForNext = -1;
        for (VideoPage page : pages) {
            if (page == null) continue;
            page.animate().withEndAction(null).cancel();
            page.releasePlayer();
            page.setVisibility(GONE);
        }
        items.clear();
        sessionIds.clear();
        lastWatchedId = null;
        lastWatchedFinished = false;
        slotIndex[0] = slotIndex[1] = -1;
        index = -1;
        curSlot = 0;
        transitioning = false;
    }

    private boolean advanceWhenReady() {
        if (waitingForNext < 0 || waitingForNext != index || transitioning || overlayOpen()
                || !playbackEnabled || !App.get().store().autoNext()
                || index + 1 >= items.size()) return false;
        transitionTo(index + 1, 1);
        return true;
    }

    /** 首屏 HTTP 等待期预建当前页的 ExoPlayer，交货时直接起播。 */
    public void warmUpPlayer() {
        if (pages[0] != null) pages[0].warmUpPlayer();
    }

    public void showAt(int i) {
        if (items.isEmpty()) return;
        if (commentDrawer != null) commentDrawer.dismissImmediately();
        cancelPendingPreload();
        cancelPendingControls();
        cancelSlideTransition();
        switchToken++;
        i = Math.max(0, Math.min(items.size() - 1, i));
        index = i;
        waitingForNext = -1;
        transitioning = false;
        curSlot = 0;
        slotIndex[0] = i;
        slotIndex[1] = -1;
        if (pages[1] != null) {
            pages[1].releasePlayer();
            pages[1].setVisibility(GONE);
            pages[1].setTranslationY(0);
            pages[1].setAlpha(1f);
        }

        pages[0].releasePlayer();
        pages[0].setVisibility(VISIBLE);
        bringChildToFront(pages[0]);
        pages[0].setTranslationY(0);
        pages[0].setAlpha(1f);
        lastAppliedQuality = App.get().store().quality();
        Aweme shown = items.get(i);
        if (shown != null && playbackEnabled) {
            App.get().store().markFeedSeen(shown.id);
            App.get().api().rememberRecentGid(shown.id);
        }
        pages[0].setAweme(shown, playbackEnabled);
        if (host != null) host.onItemChanged(current());
        schedulePreloadAround(i);
    }

    private void preload(int slot, int at) {
        if (slot < 0 || slot >= pages.length) return;
        VideoPage p = pages[slot];
        if (p == null) return;
        if (at >= 0 && at < items.size()) {
            boolean fresh = slotIndex[slot] != at;
            if (fresh) {
                p.setAweme(items.get(at), false);
                slotIndex[slot] = at;
            }
            if (VideoPage.canUseStandbyDecoder()) {
                // 保持在视口内 (translationY=0) 且位于当前播放页下方被完全遮挡，
                // 让 TextureView 立刻分配 SurfaceTexture 并完成首帧解码，切入时 0ms 直出真画面。
                p.setTranslationY(0f);
                p.setAlpha(1f);
                p.setVisibility(VISIBLE);
                p.prepareStandby();
            } else {
                p.setVisibility(INVISIBLE);
            }
        } else {
            slotIndex[slot] = -1;
            p.setVisibility(GONE);
            p.releasePlayer();
        }
    }

    // ------------------------------------------------------------ like

    // ------------------------------------------------------------ remote companion bridge

    public void remoteLike() { toggleLike(); }
    public void remoteCollect() { toggleCollect(); }
    public void remoteFollow() { toggleFollow(); }
    public void remoteComments() { openComments(); }
    public void remoteDanmakuToggle() {
        boolean next = !App.get().store().danmakuOn();
        App.get().store().setDanmakuOn(next);
        refreshDanmakuSettings();
        flash(next ? "弹幕已开启" : "弹幕已关闭");
    }
    public void remoteSeek(int seconds) {
        VideoPage cur = pages[curSlot];
        if (cur == null) return;
        long target = cur.seekBy(seconds * 1000L);
        cur.showChrome();
        if (target >= 0) {
            handler.removeCallbacks(dismissSeek);
            showSeekHud(seconds < 0 ? -1 : 1, target, cur.duration());
            handler.postDelayed(dismissSeek, 900);
        }
    }
    public boolean isCurrentPlaying() {
        VideoPage cur = pages[curSlot];
        return cur != null && cur.isPlaying();
    }

    private void toggleFollow() {
        final Aweme a = current();
        if (a == null || a.authorSecUid == null || a.authorSecUid.isEmpty()) return;
        if (!App.get().api().loggedIn()) {
            if (host != null) host.onLoginRequired();
            return;
        }
        final String key = a.authorSecUid;
        if (!pendingFollows.add(key)) return;
        final boolean cur = App.get().api().isFollowed(
                a.authorSecUid, a.authorFollowStatus == 1 || a.authorFollowStatus == 2);
        final boolean target = !cur;
        a.authorFollowStatus = target ? 1 : 0;
        pages[curSlot].setFollowed(target);
        Async.run(() -> App.get().api().follow(a.authorSecUid, a.authorUid, target), (ok, err) -> {
            pendingFollows.remove(key);
            if (!Boolean.TRUE.equals(ok)) {
                a.authorFollowStatus = cur ? 1 : 0;
                if (isAttachedToWindow() && current() == a) {
                    pages[curSlot].setFollowed(cur);
                    String reason = App.get().api().lastFollowError();
                    flash(reason.isEmpty() ? (target ? "关注失败" : "取消关注失败") : reason);
                }
            } else if (isAttachedToWindow() && current() == a) {
                flash(target ? "已关注 @" + a.authorName : "已取消关注");
            }
        });
    }

    private void toggleLike() {
        final Aweme a = current();
        if (a == null) return;
        android.util.Log.d("dytv-actions", "toggleLike " + a.id + " digged=" + a.userDigged);
        if (!App.get().api().loggedIn()) {
            if (host != null) host.onLoginRequired();
            return;
        }
        if (!pendingLikes.add(a.id)) return;
        final boolean target = a.userDigged != 1;
        if (target) heartBurst();
        final long oldCount = a.diggCount;
        a.userDigged = target ? 1 : 0;
        a.diggCount = Math.max(0, a.diggCount + (target ? 1 : -1));
        pages[curSlot].setDigg(a.diggCount, target, true);
        Async.run(new Async.Fn<Boolean>() {
            @Override public Boolean run() {
                return App.get().api().like(a.id, target);
            }
        }, new Async.Cb<Boolean>() {
            @Override public void done(Boolean value, Exception error) {
                pendingLikes.remove(a.id);
                if (!Boolean.TRUE.equals(value)) {
                    a.userDigged = target ? 0 : 1;
                    a.diggCount = oldCount;
                    if (isAttachedToWindow() && current() == a) {
                        pages[curSlot].setDigg(a.diggCount, a.userDigged == 1);
                        String reason = App.get().api().lastLikeError();
                        if (App.get().api().lastLikeAuthError()) {
                            flash(reason.isEmpty() ? "登录状态已失效，请重新扫码登录" : reason);
                        } else if (!reason.isEmpty()) {
                            flash((target ? "点赞失败：" : "取消点赞失败：") + reason);
                        } else {
                            flash(target ? "点赞失败，请稍后重试" : "取消点赞失败，请稍后重试");
                        }
                    }
                } else if (isAttachedToWindow() && current() == a) {
                    if (pages[curSlot].isChromeVisible()) pages[curSlot].resetChromeTimeout();
                    flash(target ? "已点赞" : "已取消点赞");
                }
            }
        });
    }

    private void toggleCollect() {
        final Aweme a = current();
        if (a == null) return;
        if (!App.get().api().loggedIn()) {
            if (host != null) host.onLoginRequired();
            return;
        }
        if (!pendingCollects.add(a.id)) return;
        final boolean target = a.userCollected != 1;
        final long oldCount = a.collectCount;
        a.userCollected = target ? 1 : 0;
        a.collectCount = Math.max(0L, a.collectCount + (target ? 1L : -1L));
        pages[curSlot].setCollect(a.collectCount, target, true);
        Async.run(new Async.Fn<Boolean>() {
            @Override public Boolean run() {
                return App.get().api().collect(a.id, target);
            }
        }, new Async.Cb<Boolean>() {
            @Override public void done(Boolean value, Exception error) {
                pendingCollects.remove(a.id);
                if (!Boolean.TRUE.equals(value)) {
                    a.userCollected = target ? 0 : 1;
                    a.collectCount = oldCount;
                    if (isAttachedToWindow() && current() == a) {
                        pages[curSlot].setCollect(a.collectCount, a.userCollected == 1, false);
                        String reason = App.get().api().lastCollectError();
                        if (App.get().api().lastCollectAuthError()) {
                            flash(reason.isEmpty() ? "登录状态已失效，请重新扫码登录" : reason);
                        } else if (!reason.isEmpty()) {
                            flash((target ? "收藏失败：" : "取消收藏失败：") + reason);
                        } else {
                            flash(target ? "收藏失败，请稍后重试" : "取消收藏失败，请稍后重试");
                        }
                    }
                } else if (isAttachedToWindow() && current() == a) {
                    if (pages[curSlot].isChromeVisible()) pages[curSlot].resetChromeTimeout();
                    flash(target ? "已加入收藏" : "已取消收藏");
                }
            }
        });
    }

    private void heartBurst() {
        com.xzjgitgit.dytv.ui.widget.LikeBurstView.playIn(this);
    }

    private void cancelErrorSkip() {
        if (pendingErrorSkip != null) {
            handler.removeCallbacks(pendingErrorSkip);
            pendingErrorSkip = null;
        }
    }

    private void handlePlaybackError(final Aweme a) {
        if (a == null) return;
        if (host != null) host.onPlaybackError(a);
        final int errIdx = items.indexOf(a);
        if (errIdx < 0) return;
        if (errIdx != index) {
            items.remove(errIdx);
            if (errIdx < index) index--;
            slotIndex[curSlot] = index;
            if (items.size() - 1 - Math.max(0, index) <= 4 && host != null) host.onNearEnd();
            return;
        }
        if (consecutiveErrors >= 2 || items.size() <= 1) {
            flash("当前视频暂时无法播放，请按 ↑ ↓ 切换视频");
            if (items.size() <= 1 && host != null) host.onNearEnd();
            return;
        }
        consecutiveErrors++;
        flash("该视频无法播放，即将跳过");
        cancelErrorSkip();
        pendingErrorSkip = () -> {
            pendingErrorSkip = null;
            if (!isAttachedToWindow()) return;
            int idx = items.indexOf(a);
            if (idx < 0 || idx != index) return;
            items.remove(idx);
            slotIndex[0] = slotIndex[1] = -1;
            if (!items.isEmpty()) {
                showAt(Math.min(idx, items.size() - 1));
            } else {
                index = -1;
                if (host != null) host.onNearEnd();
            }
            if (items.size() - 1 - Math.max(0, index) <= 4 && host != null) host.onNearEnd();
        };
        handler.postDelayed(pendingErrorSkip, 450);
    }

    public void flash(String msg) {
        Ui.notice(this, msg);
    }

    private void showSeekHud(int dir, long pos, long dur) {
        if (seekHud == null) {
            seekHud = Ui.bold(getContext(), "", 15, 0xFFFFFFFF);
            seekHud.setGravity(Gravity.CENTER);
            seekHud.setBackground(Ui.round(getContext(), 0xEB1C1C1F, 24));
            seekHud.setPadding(Ui.dp(getContext(), 22), Ui.dp(getContext(), 11),
                    Ui.dp(getContext(), 22), Ui.dp(getContext(), 11));
            LayoutParams p = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            p.bottomMargin = Ui.dp(getContext(), 48);
            addView(seekHud, p);
        }
        Aweme cur = current();
        long total = dur > 0 ? dur : (cur == null ? 0 : cur.durationMs);
        String timeText = total > 0
                ? (VideoPage.fmt(pos) + " / " + VideoPage.fmt(total))
                : VideoPage.fmt(pos);
        seekHud.setText((dir < 0 ? "« 后退   " : "快进 »   ") + timeText);
        seekHud.setVisibility(VISIBLE);
    }

    private void hideSeekHud() {
        if (seekHud != null) seekHud.setVisibility(GONE);
    }

    /** 从头播放当前视频（从已移除的底部操作面板迁移至侧边栏「重播」）。 */
    private void replayCurrent() {
        Aweme a = current();
        if (a == null) return;
        waitingForNext = -1;
        PlaybackMemory.clear(a.id);
        VideoPage page = pages[curSlot];
        if (page == null) return;
        if (page.seekBy(-page.position()) < 0) page.setAweme(a, true);
        else {
            page.play();
            page.showInfoPreview();
        }
    }

    private void openComments() {
        final Aweme a = current();
        if (a == null || commentDrawer != null) return;
        stopSeeking();
        hideSeekHud();
        VideoPage curPage = pages[curSlot];
        if (curPage != null && curPage.isChromeVisible()) {
            curPage.hideChromeImmediately(false);
        } else if (curPage != null && curPage.isInfoPreviewVisible()) {
            curPage.hideInfoPreviewImmediately();
        }
        CommentDrawerView drawer = new CommentDrawerView(getContext(), a, new CommentDrawerView.Listener() {
            @Override public void onDismissed(boolean byUser) {
                commentDrawer = null;
                VideoPage cur = pages[curSlot];
                if (byUser && cur != null && current() != null) {
                    // 用户主动关闭评论抽屉：恢复控制层并把焦点交回评论按钮
                    cur.focusRailButton(IconView.COMMENT);
                } else if (!overlayOpen()) {
                    requestFocus();
                }
                advanceWhenReady();
            }

            @Override public void onOpenUser(String secUid, String nickname) {
                if (secUid == null || secUid.isEmpty() || host == null) return;
                Aweme stub = new Aweme();
                stub.authorSecUid = secUid;
                stub.authorName = nickname == null ? "" : nickname;
                host.onOpenProfile(stub);
            }

            @Override public void onTotalUpdated(long total) {
                a.commentCount = total;
                if (current() == a && pages[curSlot] != null) {
                    pages[curSlot].setDigg(a.diggCount, a.userDigged == 1);
                }
            }

            @Override public void onTogglePlayPause() {
                VideoPage p = pages[curSlot];
                if (p == null) return;
                if (p.wantsPlayback()) p.pauseSilently();
                else p.play();
            }
        });
        commentDrawer = drawer;
        addView(drawer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        drawer.focusInitial();
    }

    /** 合并后的播放与弹幕设置弹窗：一级菜单展示当前值，进入某项后在二级菜单里单选。 */
    private void openPlaybackSettings(int focusIndex) {
        final android.app.Activity act = (android.app.Activity) getContext();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final boolean auto = App.get().store().autoNext();
        final String[] qualities = {"auto", "4k", "1080p", "720p", "540p"};
        final String[] qLabels = {"自动（最高画质）", "原画 / 4K", "1080p", "720p", "540p"};
        final int curQ = Math.max(0, java.util.Arrays.asList(qualities).indexOf(App.get().store().quality()));
        final int curRot = pages[curSlot] == null ? 0 : pages[curSlot].getRotationDegrees();
        int rotIdx = 0;
        for (int i = 0; i < VideoPage.ROTATIONS.length; i++) {
            if (VideoPage.ROTATIONS[i] == curRot) { rotIdx = i; break; }
        }
        final int curRotIdx = rotIdx;
        final boolean dmOn = DanmakuView.enabled();
        final String[] dmAlphas = new String[DanmakuView.ALPHAS.length];
        for (int i = 0; i < DanmakuView.ALPHAS.length; i++) dmAlphas[i] = DanmakuView.ALPHAS[i] + "%";
        final com.xzjgitgit.dytv.util.Store st = App.get().store();
        final int curAgeIdx = st.feedMaxAgeIndex();
        String[] rows = {
                "推荐视频时效\t" + st.feedMaxAgeLabel(),
                "自动连播\t" + (auto ? "开启" : "关闭"),
                "播放倍速\t" + VideoPage.speedLabel(),
                "清晰度\t" + qLabels[curQ],
                "画面旋转\t" + VideoPage.rotationLabel(curRot),
                "弹幕显示\t" + (dmOn ? "开启" : "关闭"),
                "弹幕速度\t" + DanmakuView.SPEED_LABELS[DanmakuView.speedIndex()],
                "弹幕字号\t" + DanmakuView.SIZE_LABELS[DanmakuView.sizeIndex()],
                "弹幕不透明度\t" + dmAlphas[DanmakuView.alphaIndex()]
        };
        View moreButton = pages[curSlot] == null ? null : pages[curSlot].railButtonView(IconView.MORE);
        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "播放与弹幕设置", null, rows, -1, focusIndex,
                moreButton, idx -> {
                    if (idx == 0) {
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "推荐视频时效",
                                "自动过滤抖音网页端夹带的早期考古旧视频",
                                com.xzjgitgit.dytv.util.Store.FEED_MAX_AGE_LABELS, curAgeIdx, curAgeIdx, null, k -> {
                                    st.setFeedMaxAgeDays(com.xzjgitgit.dytv.util.Store.FEED_MAX_AGE_DAYS[k]);
                                    pruneQueuedSeenAndOld();
                                    openPlaybackSettings(0);
                                }, () -> openPlaybackSettings(0));
                    } else if (idx == 1) {
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "自动连播", null,
                                new String[]{"开启", "关闭"}, auto ? 0 : 1, auto ? 0 : 1, null, k -> {
                                    boolean nextAuto = k == 0;
                                    App.get().store().setAutoNext(nextAuto);
                                    if (!nextAuto) waitingForNext = -1;
                                    for (VideoPage p : pages) if (p != null) p.applyRepeatSetting();
                                    openPlaybackSettings(1);
                                }, () -> openPlaybackSettings(1));
                    } else if (idx == 2) {
                        int cur = VideoPage.speedIndex();
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "播放倍速", null,
                                VideoPage.SPEED_LABELS, cur, cur, null, k -> {
                                    App.get().store().setSpeedIndex(k);
                                    refreshPlaybackSettings();
                                    openPlaybackSettings(2);
                                }, () -> openPlaybackSettings(2));
                    } else if (idx == 3) {
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "清晰度", null,
                                qLabels, curQ, curQ, null, k -> {
                                    if (k != curQ) {
                                        Aweme.resetAuto4kCap();
                                        App.get().store().setQuality(qualities[k]);
                                        lastAppliedQuality = qualities[k];
                                        pages[curSlot].reloadQuality();
                                        VideoPage other = pages[1 - curSlot];
                                        if (other != null) other.releasePlayer();
                                        slotIndex[1 - curSlot] = -1;
                                    }
                                    openPlaybackSettings(3);
                                }, () -> openPlaybackSettings(3));
                    } else if (idx == 4) {
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "画面旋转", null,
                                VideoPage.ROTATION_LABELS, curRotIdx, curRotIdx, null, k -> {
                                    if (pages[curSlot] != null) {
                                        pages[curSlot].setRotationDegrees(VideoPage.ROTATIONS[k]);
                                    }
                                    openPlaybackSettings(4);
                                }, () -> openPlaybackSettings(4));
                    } else if (idx == 5) {
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "弹幕开关", null,
                                new String[]{"开启", "关闭"}, dmOn ? 0 : 1, dmOn ? 0 : 1, null, k -> {
                                    App.get().store().setDanmakuOn(k == 0);
                                    refreshDanmakuSettings();
                                    openPlaybackSettings(5);
                                }, () -> openPlaybackSettings(5));
                    } else if (idx == 6) {
                        int cur = DanmakuView.speedIndex();
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "弹幕速度", null,
                                DanmakuView.SPEED_LABELS, cur, cur, null, k -> {
                                    App.get().store().setDanmakuSpeed(k);
                                    refreshDanmakuSettings();
                                    openPlaybackSettings(6);
                                }, () -> openPlaybackSettings(6));
                    } else if (idx == 7) {
                        int cur = DanmakuView.sizeIndex();
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "弹幕字号", null,
                                DanmakuView.SIZE_LABELS, cur, cur, null, k -> {
                                    App.get().store().setDanmakuSize(k);
                                    refreshDanmakuSettings();
                                    openPlaybackSettings(7);
                                }, () -> openPlaybackSettings(7));
                    } else {
                        int cur = DanmakuView.alphaIndex();
                        com.xzjgitgit.dytv.ui.widget.TvDialog.options(act, "弹幕不透明度", null,
                                dmAlphas, cur, cur, null, k -> {
                    App.get().store().setDanmakuAlpha(k);
                    refreshDanmakuSettings();
                    openPlaybackSettings(8);
                }, () -> openPlaybackSettings(8));
            }
                }, null);
    }

    // ------------------------------------------------------------ share

    private void shareCurrent() {
        Aweme a = current();
        if (a == null || overlayOpen()) return;
        if (host != null) host.onShare(a);
    }

    // ------------------------------------------------------------ lifecycle

    private void saveWatched(Aweme a, long pos) {
        App.get().store().markFeedSeen(a.id);
        if (host != null) host.onProgressSave(a, pos);
        else App.get().store().addRecent(a);
    }

    private boolean reachedEnd(Aweme a, VideoPage page, long pos) {
        long duration = page.duration();
        if (duration <= 0) duration = a.durationMs;
        return duration > 0 && pos >= duration;
    }

    private void reportWatchAsync(Aweme a, long posMs, boolean finished) {
        if (!App.get().store().syncWatchHistory()) return;
        boolean sameVideo = a.id.equals(lastWatchedId);
        String prevId = sameVideo ? null : lastWatchedId;
        boolean prevSeen = prevId != null && lastWatchedFinished;
        lastWatchedId = a.id;
        lastWatchedFinished = finished || (sameVideo && lastWatchedFinished);

        DouyinApi api = App.get().api();
        int session = api.loginSessionVersion();
        if (session == 0) return;
        Async.runBg(() -> {
            if (api.loginSessionVersion() == session) api.reportWatch(a, posMs, prevId, prevSeen);
            return null;
        }, null);
    }

    public void stop() {
        stop(false);
    }

    /** keepPlayer=true 用于切 tab：保活当前解码器，切回时零重建；退到后台仍须释放。 */
    public void stop(boolean keepPlayer) {
        boolean wasEnabled = playbackEnabled;
        // 顶栏跨多个 tab 连续移动会重复 stop()；保留首次记录的暂停态，避免被后续调用清掉
        if (wasEnabled) {
            pausedBeforeStop = pages[curSlot] != null && pages[curSlot].isUserPaused();
        }
        playbackEnabled = false;
        pendingManualAdvance = false;
        cancelPendingPreload();
        cancelPendingControls();
        cancelSlideTransition();
        VideoCache.cancelPreload();
        Aweme a = current();
        VideoPage page = pages[curSlot];
        if (wasEnabled && a != null && page != null) {
            long pos = page.position();
            if (pos >= 2000L || page.hasRenderedFrame()) saveWatched(a, pos);
            if (pos >= 2000L) reportWatchAsync(a, pos, waitingForNext == index || reachedEnd(a, page, pos));
        }
        if (page != null) {
            if (keepPlayer) page.saveAndKeepPlayer();
            else page.saveAndReleasePlayer();
        }
        int standbySlot = 1 - curSlot;
        VideoPage standbyPage = pages[standbySlot];
        if (standbyPage != null) {
            standbyPage.setStandby(true);
            standbyPage.setVisibility(GONE);
            standbyPage.setTranslationY(0f);
        }
        slotIndex[standbySlot] = -1;
    }

    public void play() {
        play(true);
    }

    /** 清缓存前释放切 tab 时保活的播放器；切回推荐页会按原进度重建，不再引用已释放的缓存实例。 */
    public void releaseKeptPlayer() {
        for (VideoPage p : pages) {
            if (p != null) p.releasePlayer();
        }
    }

    /** autoPlay=false 用于切回推荐页时恢复用户暂停态，不自动起播。 */
    public void play(boolean autoPlay) {
        boolean resumePaused = !autoPlay;
        pausedBeforeStop = false;
        playbackEnabled = true;
        if (autoPlay && advanceWhenReady()) return;
        if (autoPlay && waitingForNext == index && index >= 0 && App.get().store().autoNext()) {
            if (host != null) host.onNearEnd();
        } else if (index >= 0 && index < items.size()) {
            if (resumePaused) pages[curSlot].play(false);
            else pages[curSlot].play();
        }
        if (App.get().store().preload() && index >= 0 && index + 1 < items.size()) {
            schedulePreloadAround(index);
        } else {
            preload(1 - curSlot, -1);
        }
    }

    /** 取出切走前是否处于用户暂停态（取出后即清除）。 */
    public boolean consumePausedBeforeStop() {
        boolean paused = pausedBeforeStop;
        pausedBeforeStop = false;
        return paused;
    }

    public void pause() {
        if (index >= 0 && index < items.size()) pages[curSlot].pause();
    }

    public void refreshDanmakuSettings() {
        for (VideoPage p : pages) if (p != null) p.refreshDanmakuSettings();
    }

    public void refreshCurrentMeta(Aweme updated) {
        if (updated == null) return;
        Aweme cur = current();
        if (cur != null && cur.id.equals(updated.id) && pages[curSlot] != null) {
            cur.userDigged = updated.userDigged;
            cur.userCollected = updated.userCollected;
            cur.diggCount = updated.diggCount;
            cur.collectCount = updated.collectCount;
            cur.commentCount = updated.commentCount;
            cur.shareCount = updated.shareCount;
            pages[curSlot].setDigg(cur.diggCount, cur.userDigged == 1);
            pages[curSlot].setCollect(cur.collectCount, cur.userCollected == 1, false);
        }
    }

    public void refreshPlaybackSettings() {
        for (VideoPage p : pages) {
            if (p == null) continue;
            p.applySpeedSetting();
            p.applyRepeatSetting();
        }
        String q = App.get().store().quality();
        if (!lastAppliedQuality.isEmpty() && !lastAppliedQuality.equals(q) && index >= 0 && index < items.size()) {
            lastAppliedQuality = q;
            pages[curSlot].reloadQuality();
            VideoPage other = pages[1 - curSlot];
            if (other != null) {
                other.releasePlayer();
                slotIndex[1 - curSlot] = -1;
            }
        }
    }

    public void destroy() {
        cancelPendingPreload();
        cancelPendingControls();
        cancelSlideTransition();
        VideoCache.cancelPreload();
        handler.removeCallbacksAndMessages(null);
        for (VideoPage p : pages) {
            if (p == null) continue;
            p.animate().withEndAction(null).cancel();
            p.releaseAll();
        }
    }

    private void cancelPendingControls() {
        stopSeeking();
        hideSeekHud();
        removeCallbacks(tapToggle);
        lastTapAt = 0;
    }
}
