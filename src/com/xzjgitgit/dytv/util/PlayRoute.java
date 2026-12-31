package com.xzjgitgit.dytv.util;

import android.content.Context;
import android.content.SharedPreferences;

import com.xzjgitgit.dytv.App;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 播放线路记忆：按域名记住最近一次成功起播的耗时（EWMA）与失败次数，
 * 下次优先用快的线路；变慢或失败后分数自然变差，下一次会重新走探测并记下新的最快线路。
 */
public final class PlayRoute {
    private static final String FILE = "play_route";
    private static final int NEUTRAL_MS = 1300;
    private static final int DEAD_MS = 8000;

    private PlayRoute() {}

    private static volatile SharedPreferences cachedPrefs;

    private static SharedPreferences prefs() {
        SharedPreferences p = cachedPrefs;
        if (p == null) {
            p = App.get().getSharedPreferences(FILE, Context.MODE_PRIVATE);
            cachedPrefs = p;
        }
        return p;
    }

    private static String key(String host, String field) {
        return "r_" + field + "_" + host;
    }

    private static int scoreOfHost(SharedPreferences p, String host) {
        int ok = p.getInt(key(host, "ok"), 0);
        int fail = p.getInt(key(host, "fail"), 0);
        int ewma = p.getInt(key(host, "ms"), 0);
        if (fail >= 2 && fail > ok) return DEAD_MS;
        if (ok <= 0 || ewma <= 0) return NEUTRAL_MS;
        return ewma;
    }

    public static int scoreOf(String url) {
        return scoreOfHost(prefs(), Diag.host(url));
    }

    /** 按记忆分数稳定排序：每条线路只读一次分数快照，排序比较不再重复读 SharedPreferences。 */
    public static List<String> sort(List<String> urls) {
        if (urls == null || urls.size() < 2) return urls;
        SharedPreferences p = prefs();
        final Map<String, Integer> scores = new HashMap<>(urls.size() * 2 + 1);
        for (String u : urls) {
            if (!scores.containsKey(u)) scores.put(u, scoreOfHost(p, Diag.host(u)));
        }
        final List<String> copy = new ArrayList<>(urls);
        Collections.sort(copy, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                Integer sa = scores.get(a);
                Integer sb = scores.get(b);
                return Integer.compare(sa == null ? NEUTRAL_MS : sa, sb == null ? NEUTRAL_MS : sb);
            }
        });
        return copy;
    }

    public static void recordSuccess(String url, long elapsedMs) {
        if (url == null || elapsedMs <= 0) return;
        SharedPreferences p = prefs();
        String host = Diag.host(url);
        int ok = p.getInt(key(host, "ok"), 0);
        int ewma = p.getInt(key(host, "ms"), 0);
        int next = ewma <= 0 ? (int) Math.min(Integer.MAX_VALUE, elapsedMs)
                : (int) ((ewma * 3L + elapsedMs) / 4L);
        p.edit()
                .putInt(key(host, "ms"), next)
                .putInt(key(host, "ok"), Math.min(999, ok + 1))
                .putInt(key(host, "fail"), 0)
                .putLong(key(host, "at"), System.currentTimeMillis())
                .apply();
    }

    public static void recordFailure(String url) {
        if (url == null) return;
        SharedPreferences p = prefs();
        String host = Diag.host(url);
        int fail = p.getInt(key(host, "fail"), 0);
        p.edit().putInt(key(host, "fail"), Math.min(999, fail + 1)).apply();
    }
}
