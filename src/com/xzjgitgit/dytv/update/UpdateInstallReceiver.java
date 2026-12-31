package com.xzjgitgit.dytv.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Parcelable;
import android.widget.Toast;

/** 接收 PackageInstaller 会话状态：需要用户确认时拉起系统安装确认界面。 */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                // 该广播由系统代发本应用的安装 PendingIntent 唤醒，属于后台启动 Activity 的豁免路径，
                // 可以直接拉起系统安装确认界面；做 instanceof 防御，避免个别 ROM 传入非 Intent 时抛异常。
                Parcelable extra = null;
                try { extra = intent.getParcelableExtra(Intent.EXTRA_INTENT); } catch (Throwable ignored) {}
                if (extra instanceof Intent) {
                    Intent confirm = (Intent) extra;
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { ctx.startActivity(confirm); } catch (Throwable ignored) {}
                }
                break;
            }
            case PackageInstaller.STATUS_FAILURE_ABORTED:
            case PackageInstaller.STATUS_SUCCESS:
                break;
            default: {
                String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                try {
                    Toast.makeText(ctx, "安装失败" + (msg == null ? "" : "：" + msg), Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {}
            }
        }
    }
}
