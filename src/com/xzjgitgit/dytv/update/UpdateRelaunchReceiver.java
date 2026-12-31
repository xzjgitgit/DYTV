package com.xzjgitgit.dytv.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.xzjgitgit.dytv.MainActivity;

/**
 * 自更新安装完成后尝试自动重新打开应用。
 * Android 10+ 限制后台启动 Activity，MY_PACKAGE_REPLACED 不在系统豁免列表，部分机型/ROM 会拦截这里的
 * startActivity（无异常、仅系统日志告警）。保留尽力尝试（老系统与放行 ROM 仍会自动打开），被拦截时由系统
 * 安装完成页的「打开」按钮兜底，安装倒计时文案也按此说明。
 */
public final class UpdateRelaunchReceiver extends BroadcastReceiver {
    private static final String KEY = "relaunch_after_update";

    static void arm(Context c) {
        try {
            c.getSharedPreferences("update", 0).edit().putLong(KEY, System.currentTimeMillis()).commit();
        } catch (Throwable ignored) {}
    }

    @Override public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        android.content.SharedPreferences p = ctx.getSharedPreferences("update", 0);
        long at = p.getLong(KEY, 0);
        p.edit().remove(KEY).apply();
        if (at <= 0 || System.currentTimeMillis() - at > 30 * 60_000L) return;
        try {
            Intent launch = new Intent(ctx, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            ctx.startActivity(launch);
        } catch (Throwable ignored) {}
    }
}
