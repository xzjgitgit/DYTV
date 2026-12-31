package com.xzjgitgit.dytv.update;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 向更新服务查询最新版本。任何异常都吞掉并返回「查不到」，绝不向外抛。 */
final class UpdateChecker {
    private UpdateChecker() {}

    static int versionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable e) {
            return 0;
        }
    }

    static String versionName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable e) {
            return "";
        }
    }

    private static volatile String ua = "DYTV";

    static String userAgent() {
        return ua;
    }

    /** 结果：info 为 null 表示没有新版本或查询失败；ok 区分「已是最新」与「没查成」。 */
    static final class Result {
        final boolean ok;
        final UpdateInfo info;

        Result(boolean ok, UpdateInfo info) {
            this.ok = ok;
            this.info = info;
        }
    }

    static Result check(Context c) {
        int cur = versionCode(c);
        return checkPackage(c, c.getPackageName(), cur, versionName(c));
    }

    private static Result checkPackage(Context c, String packageName, int cur, String version) {
        if (cur < 0) return new Result(false, null);
        ua = packageName + "/" + version + " (" + cur + ")";
        // 依次尝试直连与各国内镜像，任一源成功即返回；全部失败则视为「没查成」，绝不打扰用户。
        for (String url : UpdateConfig.manifestUrls(c)) {
            Result r = fetchManifest(url, cur, version);
            if (r != null) return r;
        }
        return new Result(false, null);
    }

    /** 返回 null 表示该地址请求或解析失败，继续尝试下一个镜像。 */
    private static Result fetchManifest(String url, int cur, String version) {
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(UpdateConfig.CONNECT_TIMEOUT_MS);
            h.setReadTimeout(UpdateConfig.READ_TIMEOUT_MS);
            h.setRequestProperty("User-Agent", ua);
            h.setRequestProperty("Accept", "application/json");
            if (h.getResponseCode() != 200) return null;
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n, total = 0;
                while ((n = in.read(buf)) > 0 && (total += n) < 65536) bo.write(buf, 0, n);
                JSONObject j = new JSONObject(bo.toString("UTF-8"));
                // 清单能拿回来并解析成功，就说明服务端可达；「清单里没有可用的新版本」
                // （update=false、字段不全、版本号不高于本地）都按已是最新处理，
                // 否则 UpdateManager 不刷新节流时间，每次回到首页都会重新请求全部镜像。
                if (!j.optBoolean("update")) return new Result(true, null);
                UpdateInfo info = new UpdateInfo(j, cur);
                if (!info.valid() || info.versionCode <= cur) return new Result(true, null);
                if (olderNumericVersion(info.versionName, version)) return new Result(true, null);
                return new Result(true, info);
            }
        } catch (Throwable e) {
            return null;
        } finally {
            if (h != null) h.disconnect();
        }
    }

    private static boolean olderNumericVersion(String candidate, String current) {
        if (candidate == null || current == null
                || !candidate.matches("\\d+(?:\\.\\d+)*")
                || !current.matches("\\d+(?:\\.\\d+)*")) return false;
        String[] next = candidate.split("\\."), installed = current.split("\\.");
        int count = Math.max(next.length, installed.length);
        for (int i = 0; i < count; i++) {
            long n, c;
            try {
                n = i < next.length ? Long.parseLong(next[i]) : 0;
                c = i < installed.length ? Long.parseLong(installed[i]) : 0;
            } catch (NumberFormatException ignored) {
                return false;
            }
            if (n != c) return n < c;
        }
        return false;
    }
}
