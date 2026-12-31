package com.xzjgitgit.dytv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.FocusFinder;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.xzjgitgit.dytv.model.Aweme;
import com.xzjgitgit.dytv.net.DouyinApi;
import com.xzjgitgit.dytv.ui.FeedView;
import com.xzjgitgit.dytv.ui.IconView;
import com.xzjgitgit.dytv.ui.Ui;
import com.xzjgitgit.dytv.ui.page.FollowPage;
import com.xzjgitgit.dytv.ui.page.LivePage;
import com.xzjgitgit.dytv.ui.page.MePage;
import com.xzjgitgit.dytv.ui.page.SearchPage;
import com.xzjgitgit.dytv.ui.page.ShellHost;
import com.xzjgitgit.dytv.ui.page.ShellPage;
import com.xzjgitgit.dytv.util.Async;
import com.xzjgitgit.dytv.util.Diag;
import com.xzjgitgit.dytv.util.ShareHub;
import com.xzjgitgit.dytv.util.Store;
import com.xzjgitgit.dytv.util.Theme;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity implements FeedView.Host {
    public static final String EXTRA_SKIP_ACCOUNT_PICKER = "skip_account_picker";
    private static final int REQ_LOGIN = 100;
    private static final int REQ_SWITCH_ACCOUNT = 101;
    private static final int TOP_BAR_H = 62;
    private static final String[] TAB_NAMES = {"直播", "关注", "推荐", "搜索", "我的"};
    private static final int TAB_LIVE = 0, TAB_FOLLOW = 1, TAB_FEED = 2, TAB_SEARCH = 3, TAB_ME = 4;

    private FrameLayout root;
    private FrameLayout pageHost;
    private FrameLayout loadingLayer;
    private TextView loadingText;
    private TextView retryBtn;
    private FeedView feed;
    private FrameLayout dockHost;
    private View dockDivider;
    private LinearLayout dockPillGroup;
    private LinearLayout rightQuickGroup;
    private TextView remoteDockBtn;
    private TextView accountDockBtn;
    private boolean dockOpen;
    private boolean streamChromeVisible;
    private final FrameLayout[] tabViews = new FrameLayout[TAB_NAMES.length];
    private final TextView[] tabLabels = new TextView[TAB_NAMES.length];
    private final View[] tabLines = new View[TAB_NAMES.length];
    private final ShellPage[] pages = new ShellPage[TAB_NAMES.length];
    private final View[] contentFocus = new View[TAB_NAMES.length];
    private android.graphics.drawable.Drawable dockBgOver, dockBgNormal;
    // 每个 View 独占 Drawable 实例（共享同一实例会因 setCallback 互相覆盖导致重绘尺寸异常）
    private final android.graphics.drawable.Drawable[][] tabBg = new android.graphics.drawable.Drawable[4][TAB_NAMES.length];
    private final android.graphics.drawable.Drawable[] tabLineDot = new android.graphics.drawable.Drawable[TAB_NAMES.length];
    private final android.graphics.drawable.Drawable[] utilityBg = new android.graphics.drawable.Drawable[6];
    private int selected = TAB_FEED;
    private boolean switchingTab;
    private boolean tabConfirmDown;
    private boolean backDown;
    private long backExitDeadline;
    private static final long BACK_EXIT_WINDOW_MS = 2500L;
    private View exitBlackout;
    private boolean otherTabsPreloaded;
    private boolean feedLoading;
    private int feedAccountSession;
    private int feedRequestVersion;
    private int feedNoGrowthRetries;
    private static int feedHistorySyncedSession;
    private ProgressBar loadingSpinner;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable startupDockAutoHide = this::dismissDockChrome;
    /** 顶栏方向键当帧移动焦点，空闲 100ms 后只提交一次内容切换，连按跳过中间 tab。 */
    private static final long TAB_COMMIT_DELAY_MS = 100L;
    private int pendingTabIndex = -1;
    private final Runnable commitPendingTab = () -> {
        int target = pendingTabIndex;
        pendingTabIndex = -1;
        if (target >= 0 && target < TAB_NAMES.length && !isFinishing() && !isDestroyed()) {
            selectTab(target, false);
        }
    };

    private void cancelPendingTabCommit() {
        pendingTabIndex = -1;
        handler.removeCallbacks(commitPendingTab);
    }

    private void scheduleTabCommit(int index) {
        pendingTabIndex = index;
        handler.removeCallbacks(commitPendingTab);
        handler.postDelayed(commitPendingTab, TAB_COMMIT_DELAY_MS);
    }

    /** 顶部导航显隐同步到推荐页与直播页：播放态隐藏中心播放/暂停键，暂停态保留播放入口。 */
    private void syncNavigationOpen() {
        boolean open = dockOpen && (selected == TAB_FEED || selected == TAB_LIVE);
        if (feed != null) feed.setNavigationOpen(open);
        if (pages[TAB_LIVE] instanceof LivePage) ((LivePage) pages[TAB_LIVE]).setNavigationOpen(open);
    }

    /** 暂停态且控制层已显示：收起菜单时保留右侧栏/底部栏，只归位焦点，避免先隐藏再淡入闪一下。 */
    private boolean pausedChromeOnTab() {
        return selected == TAB_FEED && feed != null && feed.isPausedChromeVisible();
    }

    private void dismissDockChrome() {
        if (isFinishing() || isDestroyed()) return;
        cancelPendingTabCommit();
        if (!dockOpen || (selected != TAB_FEED && selected != TAB_LIVE)) return;
        dockOpen = false;
        boolean keepPausedChrome = pausedChromeOnTab();
        if (!keepPausedChrome) {
            if (selected == TAB_FEED && feed != null) {
                feed.dismissChromeIfOpen(false);
            } else if (selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
                ((LivePage) pages[TAB_LIVE]).dismissInfoIfOpen(false);
            }
        }
        syncNavigationOpen();
        streamChromeVisible = keepPausedChrome;
        updateDockAppearance(true);
        paintTabs();
        if (selected == TAB_FEED) {
            if (retryBtn != null && retryBtn.isShown()) retryBtn.requestFocus();
            else if (feed != null && !feed.focusCenterIfPaused()) feed.requestFocus();
        } else if (pages[TAB_LIVE] != null) {
            pages[TAB_LIVE].requestFocus();
        }
    }

    private static final long DOCK_AUTO_HIDE_MS = 5000L;

    private void scheduleDockAutoHide() {
        handler.removeCallbacks(startupDockAutoHide);
        if (dockOpen && (selected == TAB_FEED || selected == TAB_LIVE)) {
            handler.postDelayed(startupDockAutoHide, DOCK_AUTO_HIDE_MS);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null
                && !getIntent().getBooleanExtra(EXTRA_SKIP_ACCOUNT_PICKER, false)
                && !App.isColdStartAccountPicked()
                && App.get().accounts().count() > 0) {
            if (!tryAutoEnterDefaultAccount()) {
                startActivity(new Intent(this, AccountPickerActivity.class)
                        .putExtra(AccountPickerActivity.EXTRA_COLD_START, true));
                finish();
                return;
            }
        }
        if (toLoginIfNeeded()) return;
        Theme.applyWindow(this);
        buildRoot();
        feedAccountSession = App.get().api().loginSessionVersion();
        if (savedInstanceState != null) {
            selectTab(savedInstanceState.getInt("tab", TAB_FEED), true);
        } else {
            dockOpen = false;
            streamChromeVisible = false;
            updateDockAppearance(false);
            paintTabs();
            if (feed != null) feed.requestFocus();
        }
        loadFeed();
        registerRemoteListener();
        com.xzjgitgit.dytv.update.UpdateManager.cleanup(this);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", selected);
        super.onSaveInstanceState(state);
    }

    /**
     * 若用户设置了「启动默认账号」，或关闭了「启动时选择账号」，尝试直接以对应有效账号进入播放。
     * 返回 false 时回退到冷启动账号选择页（例如默认账号已失效需要重新扫码）。
     */
    private boolean tryAutoEnterDefaultAccount() {
        com.xzjgitgit.dytv.util.Store store = App.get().store();
        com.xzjgitgit.dytv.util.AccountVault vault = App.get().accounts();
        String defaultId = store.defaultAccountId();
        boolean hasDefault = defaultId != null && !defaultId.isEmpty();
        if (!hasDefault && store.startupAccountPicker()) {
            return false;
        }
        String targetId = defaultId;
        if (!hasDefault) {
            com.xzjgitgit.dytv.util.AccountVault.AccountRecord rec = vault.activeRecord();
            if (rec == null) {
                java.util.List<com.xzjgitgit.dytv.util.AccountVault.AccountRecord> all = vault.list();
                if (!all.isEmpty()) {
                    int idx = Math.max(0, Math.min(all.size() - 1, vault.preferredFocusIndex()));
                    rec = all.get(idx);
                }
            }
            targetId = rec != null ? rec.id : "";
        }
        if (targetId == null || targetId.isEmpty()) return false;

        boolean ready;
        if (targetId.equals(vault.activeAccountId()) && App.get().api().loggedIn()) {
            ready = true;
        } else {
            ready = vault.activateAccount(targetId);
        }
        if (ready) {
            App.setGuestMode(false);
            App.markColdStartAccountPicked();
            Diag.i("account", "cold-start auto-enter id=" + targetId
                    + " mode=" + (hasDefault ? "default" : "picker_off"));
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- layout

    private void buildRoot() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        feed = new FeedView(this);
        feed.setFilterSeenFromStore(true);
        feed.setHost(this);
        feed.setFullscreen(true);
        root.addView(feed, match());

        pageHost = new FrameLayout(this);
        pageHost.setBackgroundColor(Ui.BG);
        pageHost.setVisibility(View.GONE);
        root.addView(pageHost, match());

        buildLoadingLayer();
        buildTopDock();
        updateDockAppearance();
        root.getViewTreeObserver().addOnGlobalFocusChangeListener((previous, next) -> {
            if (isUnder(pageHost, next)) contentFocus[selected] = next;
        });

        setContentView(root);
    }

    private void buildTopDock() {
        // 顶栏状态 Drawable 只建一次，且每个 View 独占实例，避免共享实例 setCallback 互相覆盖
        dockBgOver = Ui.roundStroke(this, 0xB813151B, 100, 0x26FFFFFF, 1);
        dockBgNormal = Ui.roundStroke(this, Ui.SURFACE, 100, Ui.SEPARATOR, 1);
        for (int i = 0; i < TAB_NAMES.length; i++) {
            tabBg[0][i] = Ui.pill(this, 0xFFF6F4EF);
            tabBg[1][i] = Ui.pill(this, Ui.FOCUS_FILL);
            tabBg[2][i] = Ui.pill(this, 0x1EFFFFFF);
            tabBg[3][i] = Ui.pill(this, Ui.TINT_PRIMARY);
            tabLineDot[i] = Ui.round(this, Ui.ACCENT, 2);
        }
        for (int i = 0; i < 2; i++) {
            int base = i * 3;
            utilityBg[base] = Ui.pill(this, 0xFFF6F4EF);
            utilityBg[base + 1] = Ui.roundStroke(this, 0x9913151B, 100, 0x2EFFFFFF, 1);
            utilityBg[base + 2] = Ui.roundStroke(this, Ui.SURFACE_2, 100, Ui.SEPARATOR, 1);
        }

        dockHost = new FrameLayout(this);
        dockHost.setClipChildren(false);
        root.addView(dockHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, TOP_BAR_H), Gravity.TOP));

        dockPillGroup = Ui.row(this);
        dockPillGroup.setGravity(Gravity.CENTER_VERTICAL);
        dockPillGroup.setClipChildren(false);
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int index = i;
            FrameLayout tab = new FrameLayout(this);
            tab.setFocusable(true);
            tab.setClickable(true);
            tab.setId(View.generateViewId());
            tab.setContentDescription(TAB_NAMES[i]);
            tab.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            if (android.os.Build.VERSION.SDK_INT >= 26) tab.setDefaultFocusHighlightEnabled(false);
            Ui.padding(tab, 18, 0, 18, 0);

            TextView label = Ui.text(this, TAB_NAMES[i], 15, Ui.TEXT_2, false);
            label.setSingleLine(true);
            label.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams lpLabel = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            tab.addView(label, lpLabel);

            View underline = new View(this);
            FrameLayout.LayoutParams lpLine = new FrameLayout.LayoutParams(
                    Ui.dp(this, 22), Ui.dp(this, 3), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lpLine.bottomMargin = Ui.dp(this, 2);
            tab.addView(underline, lpLine);

            tabViews[i] = tab;
            tabLabels[i] = label;
            tabLines[i] = underline;
            tab.setOnFocusChangeListener((v, has) -> paintTabs());
            tab.setOnClickListener(v -> selectTab(index, true));
            dockPillGroup.addView(tab, Ui.margin(-2, Ui.dp(this, 36),
                    i == 0 ? 0 : Ui.dp(this, 10), 0, 0, 0));
        }
        Ui.padding(dockPillGroup, 6, 4, 6, 4);
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        dockHost.addView(dockPillGroup, pillLp);

        // 右侧 1-Click 快捷功能胶囊：手机遥控 & 账号切换
        rightQuickGroup = Ui.row(this);
        rightQuickGroup.setGravity(Gravity.CENTER_VERTICAL);
        rightQuickGroup.setClipChildren(false);

        remoteDockBtn = makeDockUtilityPill("遥控", IconView.SHARE, () -> {
            startActivity(new Intent(MainActivity.this, ShareActivity.class));
        });
        accountDockBtn = makeDockUtilityPill(shortAccountLabel(), IconView.USER, () -> {
            if (!App.get().api().loggedIn() && App.get().accounts().count() == 0) {
                startActivityForResult(new Intent(MainActivity.this, LoginActivity.class), REQ_LOGIN);
            } else {
                AccountPickerActivity.openForSwitch(MainActivity.this, REQ_SWITCH_ACCOUNT);
            }
        });
        rightQuickGroup.addView(remoteDockBtn, Ui.lp(-2, Ui.dp(this, 34)));
        rightQuickGroup.addView(accountDockBtn, Ui.margin(-2, Ui.dp(this, 34), Ui.dp(this, 8), 0, 0, 0));

        FrameLayout.LayoutParams rqp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        rqp.rightMargin = Ui.dp(this, 24);
        dockHost.addView(rightQuickGroup, rqp);

        dockDivider = new View(this);
        dockDivider.setBackgroundColor(Ui.SEPARATOR);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1)), Gravity.BOTTOM);
        dockHost.addView(dockDivider, dlp);

        for (int i = 0; i < tabViews.length; i++) {
            final int index = i;
            View tab = tabViews[i];
            tab.setNextFocusLeftId(tabViews[Math.max(0, i - 1)].getId());
            tab.setNextFocusRightId(i < tabViews.length - 1
                    ? tabViews[i + 1].getId() : remoteDockBtn.getId());
            tab.setNextFocusUpId(tab.getId());
            tab.setOnKeyListener((v, key, event) -> {
                if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                        || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        if (event.getRepeatCount() == 0) tabConfirmDown = true;
                        return true;
                    }
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        boolean fire = tabConfirmDown && !event.isCanceled();
                        tabConfirmDown = false;
                        if (fire) selectTab(index, true);
                        return true;
                    }
                    return true;
                }
                if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    handler.removeCallbacks(startupDockAutoHide);
                    enterRightRail();
                    return true;
                }
                if (key == KeyEvent.KEYCODE_DPAD_LEFT) {
                    handler.removeCallbacks(startupDockAutoHide);
                    if (index > 0) {
                        focusNavTab(index - 1, false);
                        scheduleTabCommit(index - 1);
                    } else {
                        cancelPendingTabCommit();
                    }
                    return true;
                }
                if (key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    handler.removeCallbacks(startupDockAutoHide);
                    if (index < tabViews.length - 1) {
                        focusNavTab(index + 1, false);
                        scheduleTabCommit(index + 1);
                    } else if (remoteDockBtn != null) {
                        cancelPendingTabCommit();
                        rightQuickGroup.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
                        remoteDockBtn.requestFocus();
                    }
                    return true;
                }
                return false;
            });
        }

        FrameLayout lastTab = tabViews[TAB_NAMES.length - 1];
        remoteDockBtn.setNextFocusLeftId(lastTab.getId());
        remoteDockBtn.setNextFocusRightId(accountDockBtn.getId());
        remoteDockBtn.setNextFocusUpId(remoteDockBtn.getId());
        accountDockBtn.setNextFocusLeftId(remoteDockBtn.getId());
        accountDockBtn.setNextFocusRightId(accountDockBtn.getId());
        accountDockBtn.setNextFocusUpId(accountDockBtn.getId());

        View.OnKeyListener utilityKey = (v, key, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                handler.removeCallbacks(startupDockAutoHide);
                enterRightRail();
                return true;
            }
            if (key == KeyEvent.KEYCODE_DPAD_UP) return true;
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && v == remoteDockBtn) {
                focusNavTab(TAB_NAMES.length - 1, false);
                return true;
            }
            return false;
        };
        remoteDockBtn.setOnKeyListener(utilityKey);
        accountDockBtn.setOnKeyListener(utilityKey);
        dockHost.setVisibility(View.VISIBLE);
    }

    private void focusNavTab(int index, boolean switchContent) {
        if (index < 0 || index >= tabViews.length) return;
        dockOpen = true;
        dockPillGroup.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        FrameLayout tab = tabViews[index];
        if (!tab.requestFocus()) {
            tab.setFocusableInTouchMode(true);
            tab.requestFocus();
            tab.setFocusableInTouchMode(false);
        }
        if (switchContent) {
            selectTab(index, false);
        } else {
            paintTabs();
        }
        scheduleDockAutoHide();
    }

    private void updateDockAppearance() {
        updateDockAppearance(false);
    }

    private void updateDockAppearance(boolean animateVisibility) {
        if (dockHost == null) return;
        boolean streamTab = selected == TAB_FEED || selected == TAB_LIVE;
        if (root != null && root.getChildCount() > 0 && root.getChildAt(root.getChildCount() - 1) != dockHost) {
            dockHost.bringToFront();
        }
        if (streamTab) {
            // 顶部导航胶囊自带深色底，不再叠加黑色渐变遮罩（避免显隐瞬间闪出黑底）
            dockHost.setBackground(null);
            dockPillGroup.setBackground(null);
            dockDivider.setVisibility(View.GONE);
        } else {
            dockHost.setBackgroundColor(Ui.BG);
            dockPillGroup.setBackground(null);
            dockDivider.setVisibility(View.VISIBLE);
        }
        dockPillGroup.setDescendantFocusability(dockOpen
                ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        if (rightQuickGroup != null) {
            rightQuickGroup.setDescendantFocusability(dockOpen
                    ? ViewGroup.FOCUS_AFTER_DESCENDANTS : ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        // 顶栏为覆盖式 overlay，pageHost 不再改 topMargin 触发全屏 relayout；
        // 非直播页在 pageFor() 中一次性预留 paddingTop，直播页沿用全屏视频
        // 菜单键唤出时顶部导航与右侧栏同显，不能屏蔽播放页焦点，否则方向键到不了右侧栏
        setStreamFocusBlocked(selected != TAB_FEED);
        updateDockVisibility(animateVisibility);
    }

    private void updateDockVisibility(boolean animate) {
        if (dockHost == null) return;
        boolean streamTab = selected == TAB_FEED || selected == TAB_LIVE;
        // 播放控制条显示时不再连带显示顶部导航：顶部导航只由 dockOpen（菜单键）控制
        final boolean show = !streamTab || dockOpen;
        if (!animate) {
            dockHost.animate().cancel();
            dockHost.setAlpha(show ? 1f : 0f);
            dockHost.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
            return;
        }
        if (show) {
            if (dockHost.getVisibility() == View.VISIBLE && dockHost.getAlpha() >= 1f) return;
            dockHost.animate().cancel();
            if (dockHost.getVisibility() != View.VISIBLE) {
                dockHost.setAlpha(0f);
                dockHost.setVisibility(View.VISIBLE);
            }
            dockHost.animate().alpha(1f).setDuration(120).setInterpolator(Ui.ease()).start();
        } else {
            if (dockHost.getVisibility() != View.VISIBLE) return;
            dockHost.animate().cancel();
            dockHost.animate().alpha(0f).setDuration(120).setInterpolator(Ui.ease())
                    .withEndAction(() -> {
                        boolean stillHidden = (selected == TAB_FEED || selected == TAB_LIVE)
                                && !dockOpen;
                        if (stillHidden) dockHost.setVisibility(View.INVISIBLE);
                    }).start();
        }
    }

    private void setStreamFocusBlocked(boolean blocked) {
        if (feed != null) {
            feed.setFocusable(!blocked);
            feed.setFocusableInTouchMode(!blocked);
            feed.setDescendantFocusability(blocked
                    ? ViewGroup.FOCUS_BLOCK_DESCENDANTS : ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        }
        // pageHost 永不屏蔽后代焦点：直播页右下角一排按钮必须能被焦点链访问
        if (pageHost != null) {
            pageHost.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        }
    }

    private void buildLoadingLayer() {
        loadingLayer = new FrameLayout(this);
        loadingLayer.setBackgroundColor(Ui.BG);
        LinearLayout center = Ui.column(this);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        center.addView(Ui.brandIcon(this, 56), Ui.lp(Ui.dp(this, 56), Ui.dp(this, 56)));
        TextView name = Ui.wordmark(this, 22);
        center.addView(name, Ui.margin(-2, -2, 0, Ui.dp(this, 14), 0, Ui.dp(this, 24)));
        loadingSpinner = new ProgressBar(this);
        loadingSpinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.PRIMARY));
        center.addView(loadingSpinner, Ui.lp(Ui.dp(this, 32), Ui.dp(this, 32)));
        loadingText = Ui.text(this, "", 13, Ui.TEXT_3, false);
        loadingText.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 12));
        loadingText.setVisibility(View.GONE);
        center.addView(loadingText, Ui.lp(-2, -2));
        retryBtn = Ui.action(this, "重新加载", IconView.REFRESH, false);
        retryBtn.setVisibility(View.GONE);
        retryBtn.setOnClickListener(v -> loadFeed());
        center.addView(retryBtn, Ui.lp(-2, Ui.dp(this, 44)));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.CENTER;
        loadingLayer.addView(center, cp);
        root.addView(loadingLayer, match());
    }

    private FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // ---------------------------------------------------------------- tab state

    private void enterCurrentTab() {
        selectTab(selected, true);
    }

    /** 顶栏按 ↓：暂停键存在时优先归位中心播放键，否则交给右侧栏；其他页正常进入内容。 */
    private void enterRightRail() {
        handler.removeCallbacks(startupDockAutoHide);
        if (selected == TAB_FEED && feed != null && !feed.items().isEmpty()) {
            if (!feed.focusCenterIfPaused()) feed.focusRightRail();
            scheduleDockAutoHide();
        } else if (selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
            ((LivePage) pages[TAB_LIVE]).focusSettings();
            scheduleDockAutoHide();
        } else {
            enterCurrentTab();
        }
    }

    private void selectTab(int index, boolean enterContent) {
        if (index < 0 || index >= TAB_NAMES.length) return;
        cancelPendingTabCommit();
        if (switchingTab) return;
        backExitDeadline = 0;
        handler.removeCallbacks(startupDockAutoHide);
        switchingTab = true;
        try {
            if (index != selected || (index != TAB_FEED && pages[index] == null)) {
                selected = index;
                streamChromeVisible = false;
                if (index == TAB_FEED) showFeed(); else showPage(index);
            }
            dockOpen = !enterContent;
            syncNavigationOpen();
            if (index == TAB_FEED && !feed.items().isEmpty()) {
                feed.showChrome(enterContent);
            } else if (index == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
                ((LivePage) pages[TAB_LIVE]).showInfo(enterContent);
            }
            updateDockAppearance(enterContent);
            paintTabs();
            if (enterContent) {
                if (index == TAB_FEED) {
                    if (retryBtn.isShown()) retryBtn.requestFocus();
                    else if (feed != null && !feed.focusCenterIfPaused()) feed.requestFocus();
                } else {
                    final ShellPage page = pages[index];
                    if (page != null) page.post(() -> {
                        if (selected != index) return;
                        if (index == TAB_LIVE) {
                            page.focusFirst();
                            return;
                        }
                        View previous = contentFocus[index];
                        if (previous == null || !previous.isShown() || !isUnder(page, previous)
                                || !previous.requestFocus(View.FOCUS_DOWN))
                            page.focusFirst();
                    });
                }
            }
        } finally {
            switchingTab = false;
        }
    }

    private void showFeed() {
        streamChromeVisible = false;
        refreshFeedAccount();
        pageHost.setVisibility(View.GONE);
        for (int i = 0; i < pages.length; i++) {
            if (i != TAB_FEED && pages[i] != null) {
                pages[i].onHide();
                pages[i].setVisibility(View.GONE);
            }
        }
        feed.setVisibility(View.VISIBLE);
        setStreamFocusBlocked(false);
        loadingLayer.setVisibility(feed.items().isEmpty() ? View.VISIBLE : View.GONE);
        if (!feed.items().isEmpty()) {
            boolean resumePaused = feed.consumePausedBeforeStop();
            feed.play(!resumePaused);
        }
    }

    private void showPage(int index) {
        streamChromeVisible = false;
        // 直播页自身要占用硬件解码器，切到直播时释放推荐页播放器；其余图文页保活解码器
        feed.stop(index != TAB_LIVE);
        // 不再把 feed 设为 GONE：保持 Surface 存活以保住解码器，由不透明的 pageHost 覆盖并屏蔽焦点
        setStreamFocusBlocked(true);
        loadingLayer.setVisibility(View.GONE);
        pageHost.setVisibility(View.VISIBLE);
        ShellPage page = pageFor(index);
        for (int i = 0; i < pages.length; i++) {
            if (i != TAB_FEED && pages[i] != null) {
                if (i != index) pages[i].onHide();
                pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            }
        }
        // 大屏遥控器切换不做全屏位移/淡入动画，直接呈现，避免与顶栏动画叠加掉帧
        page.onShow();
    }

    /** 原地平滑切换主题色板并保持设置页焦点，避免 Activity recreate 黑屏闪烁。 */
    public void applyThemeInPlace(final String focusKey) {
        if (root == null) {
            recreate();
            return;
        }
        final View oldRoot = root;
        final List<Aweme> savedFeed = new java.util.ArrayList<>(feed.items());
        oldRoot.animate().alpha(0f).setDuration(140).setInterpolator(Ui.ease()).withEndAction(() -> {
            Theme.applyWindow(this);
            for (int i = 0; i < pages.length; i++) {
                if (pages[i] != null) {
                    pages[i].onHide();
                    pages[i].onDestroy();
                }
                pages[i] = null;
                contentFocus[i] = null;
            }
            if (feed != null) feed.destroy();
            selected = TAB_FEED;
            buildRoot();
            if (!savedFeed.isEmpty()) {
                feed.showItems(savedFeed, 0);
                feed.stop();
                loadingLayer.setVisibility(View.GONE);
            }
            root.setAlpha(0f);
            selectTab(TAB_ME, true);
            if (pages[TAB_ME] instanceof MePage && focusKey != null) {
                ((MePage) pages[TAB_ME]).openSettingsTab(focusKey);
            }
            root.animate().alpha(1f).setDuration(200).setInterpolator(Ui.ease()).start();
        }).start();
    }

    private ShellPage pageFor(int index) {
        if (pages[index] != null) return pages[index];
        ShellHost host = shellHost();
        switch (index) {
            case TAB_LIVE: pages[index] = new LivePage(this, host); break;
            case TAB_FOLLOW: pages[index] = new FollowPage(this, host); break;
            case TAB_SEARCH: pages[index] = new SearchPage(this, host); break;
            case TAB_ME: pages[index] = new MePage(this, host); break;
            default: return null;
        }
        if (index != TAB_LIVE) pages[index].setPadding(0, Ui.dp(this, TOP_BAR_H), 0, 0);
        pages[index].setVisibility(View.GONE);
        pageHost.addView(pages[index], match());
        return pages[index];
    }

    /** 首帧出画后再暖其他 tab：不与首屏 feed 请求、起播和首段预载抢带宽。 */
    private void preloadOtherTabs() {
        if (otherTabsPreloaded) return;
        otherTabsPreloaded = true;
        final boolean lowRam = App.isLowRamDevice();
        // 直播、关注：所有设备都预建页面；低内存档只建空壳不拉数据，非低内存档错峰预拉。
        // 我的页体量大：低内存档不预建，非低内存档首帧后更晚再整页预热。
        warmTabLater(TAB_LIVE, 300L, !lowRam);
        warmTabLater(TAB_FOLLOW, lowRam ? 900L : 1200L, !lowRam);
        if (!lowRam) warmTabLater(TAB_ME, 2500L, true);
    }

    /** 预建页面与预拉数据分两步：先保证切 tab 时不再现场 inflate，再按设备能力决定是否预先拉数据。 */
    private void warmTabLater(final int tab, long delayMs, final boolean preloadData) {
        handler.postDelayed(() -> {
            if (isFinishing() || isDestroyed() || App.currentActivity() != this) return;
            ShellPage page = pageFor(tab);
            if (preloadData && selected != tab && page != null) page.preload();
        }, delayMs);
    }

    private TextView makeDockUtilityPill(String label, int iconType, Runnable onClick) {
        TextView btn = Ui.text(this, label, 12.5f, 0xE6F4F5F7, true);
        btn.setId(View.generateViewId());
        btn.setSingleLine(true);
        btn.setMaxWidth(Ui.dp(this, 124));
        btn.setEllipsize(android.text.TextUtils.TruncateAt.END);
        btn.setGravity(Gravity.CENTER_VERTICAL);
        btn.setFocusable(true);
        btn.setClickable(true);
        if (android.os.Build.VERSION.SDK_INT >= 26) btn.setDefaultFocusHighlightEnabled(false);
        Ui.padding(btn, 12, 0, 12, 0);
        Ui.icon(btn, iconType, 0xE6F4F5F7, 14);
        btn.setOnFocusChangeListener((v, has) -> paintTabs());
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private String shortAccountLabel() {
        if (!App.get().api().loggedIn()) return "登录";
        String name = App.get().api().selfName();
        if (name == null || name.trim().isEmpty()) {
            com.xzjgitgit.dytv.util.AccountVault.AccountRecord cur = App.get().accounts().activeRecord();
            if (cur != null) name = cur.displayName();
        }
        if (name == null || name.trim().isEmpty()) return "切号";
        name = name.trim();
        return name.length() > 6 ? name.substring(0, 6) + "…" : name;
    }

    private void paintUtilityPill(TextView btn, int slot, boolean overVideo) {
        if (btn == null) return;
        boolean focused = dockOpen && btn.hasFocus();
        int fg = focused ? 0xFF0B0C10 : (overVideo ? 0xE6F4F5F7 : Ui.TEXT_2);
        btn.setBackground(utilityBg[slot * 3 + (focused ? 0 : overVideo ? 1 : 2)]);
        btn.setTextColor(fg);
        Ui.tintIcons(btn, fg);
    }

    private void paintTabs() {
        if (dockPillGroup == null) return;
        boolean overVideo = selected == TAB_FEED || selected == TAB_LIVE;
        dockPillGroup.setBackground(overVideo ? dockBgOver : dockBgNormal);
        for (int i = 0; i < tabViews.length; i++) {
            FrameLayout tab = tabViews[i];
            boolean focused = dockOpen && tab.hasFocus();
            boolean active = selected == i;
            if (focused) {
                tab.setBackground(tabBg[overVideo ? 0 : 1][i]);
                tabLabels[i].setTextColor(overVideo ? 0xFF0B0C10 : Ui.ON_FOCUS);
                tabLabels[i].setTypeface(Typeface.defaultFromStyle(Typeface.BOLD));
                tabLines[i].setVisibility(View.INVISIBLE);
            } else {
                tab.setBackground(active ? tabBg[overVideo ? 2 : 3][i] : null);
                int fg = active ? (overVideo ? 0xFFF6F4EF : Ui.TEXT) : (overVideo ? 0xB8F4F5F7 : Ui.TEXT_3);
                tabLabels[i].setTextColor(fg);
                tabLabels[i].setTypeface(Typeface.defaultFromStyle(
                        active ? Typeface.BOLD : Typeface.NORMAL));
                tabLines[i].setBackground(tabLineDot[i]);
                tabLines[i].setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            }
        }
        if (accountDockBtn != null) accountDockBtn.setText(shortAccountLabel());
        paintUtilityPill(remoteDockBtn, 0, overVideo);
        paintUtilityPill(accountDockBtn, 1, overVideo);
    }

    // ---------------------------------------------------------------- feed loading

    private final Runnable feedTopUp = this::loadFeed;
    private final Runnable feedWatchdog = new Runnable() {
        @Override public void run() {
            if (!feedLoading) return;
            feedLoading = false;
            Diag.w("feed", "watchdog fired size=" + feed.items().size());
            if (feed.items().isEmpty()) showFeedLoadError();
        }
    };

    private void loadFeed() {
        if (feedLoading || isFinishing() || isDestroyed()) return;
        handler.removeCallbacks(feedTopUp);
        feedLoading = true;
        final int request = ++feedRequestVersion;
        final int session = feedAccountSession;
        final boolean firstPage = feed.items().isEmpty();
        Store store = App.get().store();
        DouyinApi api = App.get().api();
        Set<String> excludeIds = store.seenFeedIds();
        excludeIds.addAll(feed.sessionItemIds());
        Diag.i("feed", "load start signedIn=" + (session != 0) + " first=" + firstPage
                + " size=" + feed.items().size());
        if (firstPage && selected == TAB_FEED) {
            loadingLayer.setVisibility(View.VISIBLE);
            loadingText.setText("");
            loadingText.setVisibility(View.GONE);
            retryBtn.setVisibility(View.GONE);
            loadingSpinner.setVisibility(View.VISIBLE);
        }
        // 兜底：请求挂起超过 35 秒时解除加载态，避免一直转圈。
        handler.removeCallbacks(feedWatchdog);
        handler.postDelayed(feedWatchdog, 35000);
        DouyinApi.FirstBatchListener firstBatch = !firstPage ? null : batch -> handler.post(() -> {
            if (request != feedRequestVersion || session != api.loginSessionVersion()) return;
            if (isFinishing() || isDestroyed() || !feed.items().isEmpty()
                    || batch == null || batch.isEmpty()) return;
            try {
                feed.addItems(batch);
                Diag.i("feed", "first batch shown count=" + batch.size());
                Ui.fadeOut(loadingLayer, 220);
                if (selected == TAB_FEED && !dockOpen && !isUnder(dockHost, getCurrentFocus())) {
                    feed.requestFocus();
                }
            } catch (Throwable ignored) {
            }
            // 保持 feedLoading=true 直到整批补齐，避免 short list 触发 onNearEnd 请求风暴
        });
        Async.run(() -> api.feed(10, excludeIds, firstPage, store::nextFeedRefreshIndex, firstBatch), (list, error) -> {
            if (request != feedRequestVersion) return;
            handler.removeCallbacks(feedWatchdog);
            Diag.i("feed", "load done count=" + (list == null ? -1 : list.size())
                    + " error=" + (error == null ? "none" : error.getClass().getSimpleName()));
            if (isFinishing() || isDestroyed()) return;
            if (session != api.loginSessionVersion()) {
                feedLoading = false;
                refreshFeedAccount();
                loadFeed();
                return;
            }
            int previousSize = feed.items().size();
            feedLoading = true;
            try {
                feed.addItems(list);
            } finally {
                feedLoading = false;
            }
            syncFeedHistory(api, store, session);
            int size = feed.items().size();
            boolean grew = size > previousSize;
            if (grew) feedNoGrowthRetries = 0;
            if (grew && firstPage) {
                Ui.fadeOut(loadingLayer, 220);
                if (selected == TAB_FEED) {
                    if (dockOpen) {
                        focusNavTab(TAB_FEED, false);
                    } else {
                        // 首屏加载完成保持纯净播放，不主动唤出暂停按钮/播放控制条
                        if (!isUnder(dockHost, getCurrentFocus())) feed.requestFocus();
                    }
                }
            } else if (size == 0) {
                showFeedLoadError();
            } else if (firstPage) {
                loadingLayer.setVisibility(View.GONE);
            }
            if (size <= 5 && list != null && !list.isEmpty() && (grew || feedNoGrowthRetries < 2)) {
                if (!grew) feedNoGrowthRetries++;
                handler.postDelayed(feedTopUp, 300);
            }
        });
        // 首屏 HTTP 等待期并行预建 ExoPlayer，交货时复用，不占解码器也不延长总耗时
        if (firstPage) handler.post(() -> feed.warmUpPlayer());
    }

    private void showFeedLoadError() {
        loadingText.setText("推荐暂时无法加载");
        loadingText.setVisibility(View.VISIBLE);
        retryBtn.setVisibility(View.VISIBLE);
        loadingSpinner.setVisibility(View.GONE);
        if (selected == TAB_FEED && !tabViews[TAB_FEED].hasFocus()) retryBtn.requestFocus();
    }

    private int feedHistoryScheduledSession;

    /** 观看历史只用于已看去重，延后到首屏起播后并在低优后台池执行，避免与首屏请求/预载抢带宽。 */
    private void syncFeedHistory(DouyinApi api, Store store, int session) {
        if (session == 0 || feedHistorySyncedSession == session || feedHistoryScheduledSession == session) return;
        feedHistoryScheduledSession = session;
        handler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (api.loginSessionVersion() != session || feedHistorySyncedSession == session) return;
            feedHistorySyncedSession = session;
            Async.runBg(() -> {
                if (api.loginSessionVersion() != session) return null;
                List<Aweme> history = api.history();
                if (history == null || history.isEmpty()) return null;
                Set<String> ids = new LinkedHashSet<>();
                for (int i = history.size() - 1; i >= 0; i--) ids.add(history.get(i).id);
                if (api.loginSessionVersion() == session) store.markFeedSeen(ids);
                return null;
            }, null);
        }, 1800L);
    }

    // ---------------------------------------------------------------- host

    private ShellHost shellHost() {
        return new ShellHost() {
            @Override public void toast(String msg) { MainActivity.this.toast(msg); }

            @Override public void openLogin() {
                MainActivity.this.openLogin();
            }

            @Override public void openAccountSwitcher() {
                AccountPickerActivity.openForSwitch(MainActivity.this, REQ_SWITCH_ACCOUNT);
            }

            @Override public void openRelay() {
                startActivity(new Intent(MainActivity.this, ShareActivity.class));
            }

            @Override public void openShareEntry(Store.ShareEntry e) {
                PlayerActivity.openShared(MainActivity.this, e);
            }

            @Override public void playRecent(int index) {
                PlayerActivity.openRecent(MainActivity.this, index);
            }

            @Override public void refreshDanmakuSettings() {
                feed.refreshDanmakuSettings();
                if (pages[TAB_LIVE] instanceof LivePage) {
                    ((LivePage) pages[TAB_LIVE]).refreshDanmakuSettings();
                }
            }

            @Override public void refreshPlaybackSettings() {
                feed.refreshPlaybackSettings();
            }

            @Override public void releaseFeedPlayer() {
                if (feed != null) feed.releaseKeptPlayer();
            }

            @Override public void onTabStep(int dir) {
                MainActivity.this.onTabStep(dir);
            }

            @Override public void openTopNavigation() {
                openNavigation();
            }

            @Override public boolean isFullscreen() {
                return true;
            }

            @Override public void onToggleFullscreen() {
            }

            @Override public void onChromeVisibilityChanged(boolean visible) {
                MainActivity.this.onChromeVisibilityChanged(visible);
            }
        };
    }

    @Override
    public void onOpenProfile(Aweme a) {
        if (a == null || a.authorSecUid == null || a.authorSecUid.isEmpty()) {
            toast("作者信息缺失");
            return;
        }
        Intent i = new Intent(this, ProfileActivity.class);
        i.putExtra("secUid", a.authorSecUid);
        i.putExtra("name", a.authorName);
        startActivity(i);
    }

    @Override
    public void onShare(Aweme a) {
        if (a == null) return;
        com.xzjgitgit.dytv.ui.widget.ShareDialog.show(this, a);
    }

    @Override
    public void onLoginRequired() {
        toast("点赞需要先扫码登录");
        openLogin();
    }

    @Override
    public void onNearEnd() {
        loadFeed();
    }

    @Override
    public void onFirstFrame() {
        preloadOtherTabs();
    }

    @Override
    public void onProgressSave(Aweme a, long positionMs) {
        if (a != null) App.get().store().addRecent(a);
    }

    @Override
    public void onTabStep(int dir) {
        // ↑ 键只负责焦点上移与切换视频，不再唤出顶部导航；导航由遥控器菜单键统一唤出。
    }

    @Override
    public void openTopNavigation() {
        openNavigation();
    }

    @Override
    public boolean supportsFullscreen() {
        return false;
    }

    @Override
    public boolean isFullscreen() {
        return true;
    }

    @Override
    public void onToggleFullscreen() {
    }

    @Override
    public void onPlaybackError(Aweme a) {
    }

    @Override
    public void onChromeVisibilityChanged(boolean visible) {
        if (!visible && dockOpen && (selected == TAB_FEED || selected == TAB_LIVE)) {
            View cur = getCurrentFocus();
            if (cur == null || !isUnder(dockHost, cur)) {
                handler.removeCallbacks(startupDockAutoHide);
                dockOpen = false;
                streamChromeVisible = false;
                syncNavigationOpen();
                updateDockAppearance(true);
                paintTabs();
                return;
            }
        }
        if (streamChromeVisible == visible) return;
        streamChromeVisible = visible;
        updateDockVisibility(true);
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent ev) {
        return super.dispatchGenericMotionEvent(ev);
    }

    private void openNavigation() {
        cancelPendingTabCommit();
        dockOpen = true;
        syncNavigationOpen();
        if (selected == TAB_FEED && feed != null && !feed.items().isEmpty()) {
            feed.showChrome(true);
        } else if (selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
            ((LivePage) pages[TAB_LIVE]).showInfo(true);
        }
        updateDockAppearance(true);
        focusNavTab(selected, false);
    }

    // ---------------------------------------------------------------- back

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (key != KeyEvent.KEYCODE_DPAD_LEFT && key != KeyEvent.KEYCODE_DPAD_RIGHT) {
            cancelPendingTabCommit();
        }
        if (backExitDeadline > 0 && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0
                && key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ESCAPE
                && key != KeyEvent.KEYCODE_BUTTON_B && key != KeyEvent.KEYCODE_MENU) {
            backExitDeadline = 0;
            Ui.hideExitNotice((ViewGroup) getWindow().getDecorView());
        }
        if ((key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE
                || key == KeyEvent.KEYCODE_BUTTON_B) && feed != null && !feed.menuOpen()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) backDown = true;
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean fire = backDown && !event.isCanceled();
                backDown = false;
                if (fire) handleBack();
                return true;
            }
            return true;
        }
        // 遥控器菜单键切换操作界面：首次唤出顶部导航 + 右侧栏，再按收起
        if (key == KeyEvent.KEYCODE_MENU && feed != null && !feed.menuOpen()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                backExitDeadline = 0;
                Ui.hideExitNotice((ViewGroup) getWindow().getDecorView());
                boolean streamTab = selected == TAB_FEED || selected == TAB_LIVE;
                if (dockOpen && streamTab) {
                    // 有弹出子界面时先只关子界面并归位焦点，再按才收起整个操作界面
                    if (selected == TAB_FEED && feed.dismissUiMenu()) {
                        scheduleDockAutoHide();
                    } else {
                        dismissDockChrome();
                    }
                } else {
                    openNavigation();
                    scheduleDockAutoHide();
                }
            }
            return true;
        }
        View focus = getCurrentFocus();
        boolean railFocused = (dockOpen && selected == TAB_FEED && feed != null && feed.hasControlFocus())
                || (dockOpen && selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage
                && ((LivePage) pages[TAB_LIVE]).hasControlFocus());
        if (dockOpen && !railFocused && (focus == null || !isUnder(dockHost, focus))) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                    || key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_DPAD_DOWN)) {
                if (event.getRepeatCount() == 0) selectTab(selected, true);
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                focusNavTab(selected, false);
                return true;
            }
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP && focus != null && isUnder(pageHost, focus)
                && selected != TAB_LIVE) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (dockOpen) scheduleDockAutoHide();
                if (pages[selected] != null && pages[selected].dispatchKeyEvent(event)) return true;
                View next = FocusFinder.getInstance().findNextFocus(pageHost, focus, View.FOCUS_UP);
                if (next != null && isUnder(pageHost, next)) {
                    next.requestFocus(View.FOCUS_UP);
                }
            }
            return true;
        }
        if (dockOpen && (selected == TAB_FEED || selected == TAB_LIVE)
                && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            scheduleDockAutoHide();
        }
        return super.dispatchKeyEvent(event);
    }

    private void handleBack() {
        long now = android.os.SystemClock.uptimeMillis();
        // 2.5 秒窗口内第二次返回：直接退出
        if (backExitDeadline > 0 && now <= backExitDeadline) {
            backExitDeadline = 0;
            finish();
            return;
        }
        backExitDeadline = 0;
        // 暂停态中心播放键已选中且无菜单时，返回键不改变其选中态，直接进入退出确认
        boolean pausedCenterReady = !dockOpen
                && selected == TAB_FEED && feed != null && feed.isPausedCenterFocused();
        // 只有推荐/直播页的顶栏+右侧栏属于可关闭的操作界面；
        // 关注/搜索/我的的顶栏常驻，dockOpen 仅表示焦点位于顶栏，不视为可关闭界面。
        boolean streamTab = selected == TAB_FEED || selected == TAB_LIVE;
        boolean uiOpen = !pausedCenterReady && streamTab && (dockOpen || streamChromeVisible
                || (selected == TAB_FEED && feed != null && feed.hasVisibleUiMenu()));
        if (uiOpen) {
            if (selected == TAB_FEED && feed != null) {
                // 第一次返回只关弹出的子界面（如评论抽屉），保留右侧栏并把焦点交回触发按钮
                if (feed.dismissUiMenu()) return;
                // 暂停态焦点在右侧栏时，返回键先把焦点归位到中心播放键，不留下未选中态
                if (!dockOpen && feed.backToCenterIfPaused()) return;
                // 菜单态暂停：右侧栏保持显示，只收顶栏并归位焦点，避免隐藏后再淡入
                if (!dockOpen || !feed.isPausedChromeVisible()) feed.dismissChrome();
            } else if (selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
                ((LivePage) pages[TAB_LIVE]).dismissInfoIfOpen(false);
            }
            dismissDockChrome();
            return;
        }
        if (!streamTab && pages[selected] != null) {
            View focus = getCurrentFocus();
            // 焦点在内容区：先滚回顶部，再沿焦点顺序逐级上移，最终回到顶部导航
            if (focus != null && isUnder(pageHost, focus)) {
                if (pages[selected].onBack()) return;
                View cur = getCurrentFocus();
                if (cur != null && isUnder(pageHost, cur)) {
                    KeyEvent up = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP);
                    if (pages[selected].dispatchKeyEvent(up)) return;
                    View prev = android.view.FocusFinder.getInstance()
                            .findNextFocus(pageHost, cur, View.FOCUS_UP);
                    if (prev != null && isUnder(pageHost, prev)) {
                        prev.requestFocus(View.FOCUS_UP);
                        return;
                    }
                }
                focusNavTab(selected, false);
                return;
            }
            // 焦点已在顶部导航区：分支页是临时功能，按返回回到推荐卡并恢复视频流；
            // 推荐/直播页的返回与退出逻辑保持原样
            focusNavTab(TAB_FEED, true);
            return;
        } else if (streamTab && pages[selected] != null && pages[selected].onBack()) {
            return;
        }
        backExitDeadline = now + BACK_EXIT_WINDOW_MS;
        Ui.exitNotice((ViewGroup) getWindow().getDecorView(), "再按一次返回键退出");
    }

    private static boolean isUnder(ViewGroup parent, View child) {
        View v = child;
        while (v != null) {
            if (v == parent) return true;
            if (!(v.getParent() instanceof View)) return false;
            v = (View) v.getParent();
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if ((requestCode == REQ_LOGIN || requestCode == REQ_SWITCH_ACCOUNT) && resultCode == RESULT_OK && App.get().api().loggedIn()) {
            toast("登录成功");
            refreshFeedAccount();
            if (feed.items().isEmpty()) {
                loadFeed();
            }
            if (selected == TAB_FEED) feed.requestFocus();
            else if (pages[selected] != null) pages[selected].onShow();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        backDown = false;
        if (isFinishing()) return;
        if (toLoginIfNeeded()) return;
        try {
            getWindow().getDecorView().post(() -> {
                try {
                    if (!isFinishing() && !isDestroyed()) {
                        com.xzjgitgit.dytv.update.UpdateManager.onHomeResume(this);
                    }
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
        refreshFeedAccount();
        if (selected == TAB_FEED) {
            feed.refreshDanmakuSettings();
            if (!feed.items().isEmpty() && loadingLayer.getVisibility() != View.VISIBLE) {
                boolean resumePaused = feed.consumePausedBeforeStop();
                feed.play(!resumePaused);
            }
            if (!dockOpen && !isUnder(dockHost, getCurrentFocus())) feed.requestFocus();
        } else if (pages[selected] != null) {
            pages[selected].onShow();
        }
    }

    private boolean toLoginIfNeeded() {
        if (App.get().api().loggedIn() || App.isGuestMode()) return false;
        startActivity(new Intent(this, LoginActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
        return true;
    }

    private void refreshFeedAccount() {
        int session = App.get().api().loginSessionVersion();
        if (session == feedAccountSession) return;
        feedAccountSession = session;
        feedNoGrowthRetries = 0;
        feed.clearItems();
        loadFeed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelPendingTabCommit();
        backDown = false;
        backExitDeadline = 0;
        if (isFinishing() && exitBlackout == null) {
            exitBlackout = new View(this);
            exitBlackout.setBackgroundColor(0xFF000000);
            root.addView(exitBlackout, match());
        }
        if (selected == TAB_FEED && feed != null) feed.stop();
        if (selected != TAB_FEED && pages[selected] != null) pages[selected].onHide();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (ShareHub.get() != null) ShareHub.get().setRemoteListener(null);
        handler.removeCallbacksAndMessages(null);
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] != null) {
                pages[i].onDestroy();
                pages[i] = null;
            }
        }
        if (feed != null) feed.destroy();
    }

    private void openLogin() {
        startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN);
    }

    private void toast(String msg) {
        if (root != null) Ui.notice(root, msg);
        else Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void registerRemoteListener() {
        if (ShareHub.get() == null) return;
        ShareHub.get().setRemoteListener(new ShareHub.RemoteListener() {
            @Override public void onSearchKeyword(String keyword) {
                ShareActivity.dismissIfOpen();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    selectTab(TAB_SEARCH, true);
                    ShellPage sp = pageFor(TAB_SEARCH);
                    if (sp instanceof SearchPage) ((SearchPage) sp).searchFromRemote(keyword);
                });
            }

            @Override public void onCastVideo(String awemeId, String fromName) {
                ShareActivity.dismissIfOpen();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    toast("收到视频投屏（来自 " + fromName + "），正在打开…");
                    Async.run(() -> App.get().api().detail(awemeId), (aweme, err) -> {
                        if (isFinishing() || isDestroyed()) return;
                        Store.ShareEntry entry = new Store.ShareEntry();
                        entry.awemeId = awemeId;
                        entry.fromId = "lan:" + fromName;
                        entry.fromName = fromName;
                        entry.time = System.currentTimeMillis();
                        PlayerActivity.openShared(MainActivity.this, entry, aweme);
                    });
                });
            }

            @Override public void onCastLive(String webRid) {
                ShareActivity.dismissIfOpen();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    toast("正在打开指定直播间 " + webRid + "…");
                    App.get().store().addRecentLiveRoom(webRid, "房间 " + webRid);
                    LiveRoomActivity.open(MainActivity.this, webRid);
                });
            }

            @Override public void onRemoteTab(int tabIndex) {
                ShareActivity.dismissIfOpen();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    selectTab(tabIndex, true);
                });
            }

            @Override public void onRemoteKey(String key) {
                ShareActivity.dismissIfOpen();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    android.app.Activity front = App.currentActivity();
                    if (front instanceof LiveRoomActivity && !front.isFinishing() && !front.isDestroyed()) {
                        LiveRoomActivity liveAct = (LiveRoomActivity) front;
                        if (liveAct.handleRemoteAction(key)) return;
                        int liveCode = remoteKeyToCode(key);
                        if (liveCode >= 0) {
                            liveAct.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, liveCode));
                            liveAct.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, liveCode));
                        }
                        return;
                    }
                    if (selected == TAB_FEED && feed != null) {
                        switch (key) {
                            case "like": feed.remoteLike(); return;
                            case "collect": feed.remoteCollect(); return;
                            case "follow": feed.remoteFollow(); return;
                            case "comments": feed.remoteComments(); return;
                            case "danmaku": feed.remoteDanmakuToggle(); return;
                            case "seek_fwd": feed.remoteSeek(10); return;
                            case "seek_back": feed.remoteSeek(-10); return;
                        }
                    } else if (selected == TAB_LIVE && pages[TAB_LIVE] instanceof LivePage) {
                        if (((LivePage) pages[TAB_LIVE]).handleRemoteAction(key)) return;
                    }
                    int code = remoteKeyToCode(key);
                    if (code < 0) return;
                    dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                    dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
                });
            }

            private int remoteKeyToCode(String key) {
                switch (key) {
                    case "up": return KeyEvent.KEYCODE_DPAD_UP;
                    case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
                    case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
                    case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
                    case "ok": return KeyEvent.KEYCODE_DPAD_CENTER;
                    case "back": return KeyEvent.KEYCODE_BACK;
                    case "menu": return KeyEvent.KEYCODE_MENU;
                    case "playpause": return KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                    default: return -1;
                }
            }

            @Override public String getStatusJson() {
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("tab", selected);
                    String acctName = shortAccountLabel();
                    o.put("account", "切号".equals(acctName) ? "" : acctName);
                    if (selected == TAB_FEED && feed != null && feed.current() != null) {
                        Aweme cur = feed.current();
                        o.put("playing", feed.isCurrentPlaying());
                        String t = (cur.desc == null || cur.desc.trim().isEmpty()) ? "正在播放推荐视频" : cur.desc.trim();
                        o.put("title", t);
                        o.put("sub", "@" + (cur.authorName == null ? "抖音作者" : cur.authorName)
                                + (cur.userDigged == 1 ? " · 已点赞" : "")
                                + (cur.userCollected == 1 ? " · 已收藏" : ""));
                    } else {
                        o.put("playing", selected == TAB_LIVE);
                        o.put("title", "当前页面：" + TAB_NAMES[Math.max(0, Math.min(TAB_NAMES.length - 1, selected))]);
                        o.put("sub", "DYTV 局域网遥控已连接");
                    }
                    org.json.JSONArray arr = new org.json.JSONArray();
                    String activeId = App.get().accounts().activeAccountId();
                    for (com.xzjgitgit.dytv.util.AccountVault.AccountRecord rec : App.get().accounts().list()) {
                        org.json.JSONObject a = new org.json.JSONObject();
                        a.put("id", rec.id);
                        a.put("name", rec.displayName());
                        a.put("active", rec.id.equals(activeId));
                        arr.put(a);
                    }
                    o.put("accounts", arr);
                    return o.toString();
                } catch (Exception e) {
                    return "{}";
                }
            }

            @Override public boolean onSwitchAccount(String accountId) {
                if (accountId == null || accountId.isEmpty()) return false;
                ShareActivity.dismissIfOpen();
                final boolean[] ok = {false};
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(() -> {
                    try {
                        if (!isFinishing() && !isDestroyed()) {
                            ok[0] = App.get().accounts().activateAccount(accountId);
                            if (ok[0]) {
                                toast("已切换账号：" + shortAccountLabel());
                                paintTabs();
                                refreshFeedAccount();
                                if (selected != TAB_FEED && pages[selected] != null) {
                                    pages[selected].onShow();
                                }
                            }
                        }
                    } finally {
                        latch.countDown();
                    }
                });
                try { latch.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return ok[0];
            }
        });
    }
}
