package com.xzjgitgit.dytv;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.os.Build;
import android.os.Bundle;

import com.xzjgitgit.dytv.model.Aweme;
import com.xzjgitgit.dytv.net.CookieStore;
import com.xzjgitgit.dytv.net.DouyinApi;
import com.xzjgitgit.dytv.util.AccountVault;
import com.xzjgitgit.dytv.util.Async;
import com.xzjgitgit.dytv.util.Diag;
import com.xzjgitgit.dytv.util.Images;
import com.xzjgitgit.dytv.util.ShareHub;
import com.xzjgitgit.dytv.util.Store;
import com.xzjgitgit.dytv.util.VideoCache;

public class App extends Application {
    private static final long HEARTBEAT_INTERVAL_MS = 15L * 60L * 1000L;
    private static App instance;
    private static Activity currentActivity;
    private static volatile boolean coldStartAccountPicked = false;
    private static volatile boolean guestMode = false;
    private static volatile Boolean lowRamCached;
    private DouyinApi api;
    private Store store;
    private AccountVault accounts;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Diag.init(this);
        Diag.i("img", "tier " + Images.tierSummary());
        final Thread.UncaughtExceptionHandler prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                Diag.e("crash", "Uncaught on " + t.getName(), e);
                java.io.File f = new java.io.File(getCacheDir(), "last_crash.txt");
                try (java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(f))) {
                    pw.println("Thread: " + t.getName());
                    e.printStackTrace(pw);
                }
            } catch (Throwable ignored) {}
            if (prevHandler != null) prevHandler.uncaughtException(t, e);
        });
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityResumed(Activity a) { currentActivity = a; }
            @Override public void onActivityPaused(Activity a) {
                if (currentActivity == a) currentActivity = null;
            }
            @Override public void onActivityCreated(Activity a, Bundle b) { }
            @Override public void onActivityStarted(Activity a) { }
            @Override public void onActivityStopped(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
            @Override public void onActivityDestroyed(Activity a) { }
        });
        store = new Store(this);
        api = new DouyinApi(new CookieStore(this));
        accounts = new AccountVault(this, api, store);
        accounts.syncCurrentSessionToVault();
        try {
            android.content.SharedPreferences up = getSharedPreferences("update_prefs", MODE_PRIVATE);
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            int ver = android.os.Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
            if (up.getInt("last_seen_app_version", 0) != ver) {
                up.edit().putInt("last_seen_app_version", ver).remove("update_last_check").commit();
            }
        } catch (Throwable ignored) {}
        ShareHub.start(store);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    VideoCache.trimOnStart(App.this);
                } catch (Throwable ignored) {
                }
            }
        }, "cache-trim").start();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // 预热 HEVC 硬解能力枚举（~120ms MediaCodecList binder 查询），
                    // 与首屏 HTTP 等待期并行，避免交货链路上主线程阻塞选源。
                    Aweme.hasHardwareHevcDecoder();
                } catch (Throwable ignored) {
                }
                try {
                    com.xzjgitgit.dytv.net.Http.preconnect(com.xzjgitgit.dytv.net.DouyinApi.HOST + "/");
                } catch (Exception ignored) {
                }
                try {
                    if (!api.isAddingAccount()) api.bootstrapQuick();
                } catch (Exception ignored) {
                }
            }
        }, "session-bootstrap").start();
        scheduleHeartbeat();
    }

    /** 会话心跳：主线程延时消息触发，网络同步交给低优后台池，不再常驻独立休眠线程。 */
    private void scheduleHeartbeat() {
        Async.uiDelayed(() -> {
            Async.runBg(() -> {
                try {
                    if (coldStartAccountPicked && !api.isAddingAccount()) {
                        api.bootstrap();
                        if (api.loggedIn()) api.selfName();
                        accounts.syncCurrentSessionToVault();
                    }
                } catch (Throwable ignored) {
                }
                return null;
            }, null);
            scheduleHeartbeat();
        }, HEARTBEAT_INTERVAL_MS);
    }

    public static App get() {
        return instance;
    }

    public static Activity currentActivity() {
        return currentActivity;
    }

    public DouyinApi api() {
        return api;
    }

    public Store store() {
        return store;
    }

    public AccountVault accounts() {
        return accounts;
    }

    public static boolean isColdStartAccountPicked() {
        return coldStartAccountPicked;
    }

    public static void markColdStartAccountPicked() {
        coldStartAccountPicked = true;
    }

    public static void resetColdStartAccountGate() {
        coldStartAccountPicked = false;
    }

    public static boolean isGuestMode() {
        return guestMode;
    }

    public static void setGuestMode(boolean on) {
        guestMode = on;
    }

    /**
     * 旧平台判定（Android 6.0 及以下）：只控制平台兼容相关能力，
     * 如单路硬解、无 TextureView stride 保护、老系统 SurfaceView 策略等，不代表设备内存紧张。
     */
    public static boolean isLegacyPlatform() {
        return Build.VERSION.SDK_INT <= 23;
    }

    /**
     * 低内存设备判定（仅按实际内存能力，如 1GB RAM / 128MB 堆）：
     * 命中后收紧播放器缓冲、低清图片、禁用后台多页与视频预载，避免起播数秒内 OOM 或被系统 LMK 杀进程。
     * 注意：不再把老系统直接归入低内存，避免 Android 6 的 2GB 盒子被误判。
     */
    public static boolean isLowRamDevice() {
        Boolean cached = lowRamCached;
        if (cached != null) return cached;
        boolean low = Runtime.getRuntime().maxMemory() <= 192L * 1024L * 1024L;
        try {
            App app = instance;
            if (!low && app != null) {
                ActivityManager am = (ActivityManager) app.getSystemService(ACTIVITY_SERVICE);
                if (am != null) {
                    if (am.isLowRamDevice()) {
                        low = true;
                    } else {
                        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                        am.getMemoryInfo(mi);
                        if (mi.totalMem > 0 && mi.totalMem <= 1536L * 1024L * 1024L) {
                            low = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        lowRamCached = low;
        return low;
    }

    public static String lastCrashText() {
        try {
            App app = instance;
            if (app == null) return "";
            java.io.File f = new java.io.File(app.getCacheDir(), "last_crash.txt");
            if (!f.isFile() || f.length() <= 0) return "";
            byte[] buf = new byte[(int) Math.min(f.length(), 32768L)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            Images.clear();
            VideoCache.cancelPreload();
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Images.trimToHalf();
            VideoCache.cancelPreload();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        Images.clear();
        VideoCache.cancelPreload();
    }
}
