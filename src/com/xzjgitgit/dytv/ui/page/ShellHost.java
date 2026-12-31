package com.xzjgitgit.dytv.ui.page;

import com.xzjgitgit.dytv.util.Store;

/** 页面与主框架之间的桥。 */
public interface ShellHost {
    void toast(String msg);

    void openLogin();

    default void openAccountSwitcher() {
        openLogin();
    }

    void openRelay();

    void openShareEntry(Store.ShareEntry e);

    void playRecent(int index);

    void refreshDanmakuSettings();

    void refreshPlaybackSettings();

    /** 清缓存前释放推荐页切 tab 时保活的播放器，避免它继续引用即将被释放的 SimpleCache。 */
    default void releaseFeedPlayer() {}

    void onTabStep(int dir);

    /** 内容页向上到顶后唤出顶部导航（与菜单键一致）。 */
    default void openTopNavigation() {}

    boolean isFullscreen();

    void onToggleFullscreen();

    default void onChromeVisibilityChanged(boolean visible) {}
}
