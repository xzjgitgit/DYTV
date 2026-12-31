package com.xzjgitgit.dytv.update;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 更新配置。清单托管在自己的 GitHub 仓库，按顺序尝试直连与国内镜像。
 * 发布新版时更新仓库里对应渠道的清单（正式版 update/stable.json，测试版 update/test.json），无需改客户端代码。
 */
final class UpdateConfig {
    private UpdateConfig() {}

    /** 你的 GitHub 仓库：owner/repo。 */
    static final String REPO = "xzjgitgit/DYTV";

    /** 正式渠道清单路径；其他渠道按 douyin.update.channel 读取 update/<channel>.json（如 update/test.json）。 */
    static final String MANIFEST_PATH = "update/stable.json";

    /** 按优先级尝试的清单地址前缀；某个镜像失效不影响其他源。 */
    private static final String[] MANIFEST_PREFIXES = {
            "https://raw.githubusercontent.com/" + REPO + "/main/",
            "https://ghfast.top/https://raw.githubusercontent.com/" + REPO + "/main/",
            "https://gh-proxy.com/https://raw.githubusercontent.com/" + REPO + "/main/"
    };

    /** 当前安装包渠道对应的清单路径：stable → update/stable.json，其余 → update/<channel>.json。 */
    static String manifestPath(Context c) {
        String ch = channel(c);
        return "stable".equals(ch) ? MANIFEST_PATH : "update/" + ch + ".json";
    }

    static String[] manifestUrls(Context c) {
        String path = manifestPath(c);
        String[] urls = new String[MANIFEST_PREFIXES.length];
        for (int i = 0; i < MANIFEST_PREFIXES.length; i++) {
            urls[i] = MANIFEST_PREFIXES[i] + path;
        }
        return urls;
    }

    /**
     * GitHub Release APK 的加速镜像前缀。只对 github.com 的 releases/download 地址派生，
     * 清单可另外用 mirrors 字段指定任意 URLs；下载时按顺序逐个尝试，任一成功即返回。
     */
    private static final String[] APK_MIRROR_PREFIXES = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://gh-proxy.org/",
            "https://hk.gh-proxy.com/",
            "https://edgeone.gh-proxy.com/",
            "https://ghproxy.net/",
            "https://gh.llkk.cc/"
    };

    /** 生成 APK 下载候选列表：清单 mirrors → 主 url → 自动派生的 GitHub 镜像，去重且仅保留 https。 */
    static List<String> downloadUrls(UpdateInfo info) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (info != null) {
            for (String u : info.mirrors) {
                if (isHttps(u)) out.add(u);
            }
            if (isHttps(info.url)) out.add(info.url);
            if (isGithubReleaseUrl(info.url)) {
                for (String prefix : APK_MIRROR_PREFIXES) {
                    String u = prefix + info.url;
                    if (!u.equals(info.url)) out.add(u);
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** GitHub Release 下载页地址，供全部下载源失败时手动下载。 */
    static String releasePage(String url) {
        if (!isGithubReleaseUrl(url)) return "";
        int at = url.indexOf("/releases/download/");
        if (at < 0) return "";
        String base = url.substring(0, at);
        String rest = url.substring(at + "/releases/download/".length());
        int slash = rest.indexOf('/');
        return slash > 0 ? base + "/releases/tag/" + rest.substring(0, slash) : base + "/releases";
    }

    private static boolean isHttps(String u) {
        return u != null && u.startsWith("https://");
    }

    private static boolean isGithubReleaseUrl(String u) {
        return isHttps(u) && u.startsWith("https://github.com/") && u.contains("/releases/download/");
    }

    /** 渠道由安装包清单的 douyin.update.channel 决定（stable / test），默认正式版。 */
    static String channel(Context c) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(c.getPackageName(), PackageManager.GET_META_DATA);
            String v = ai.metaData == null ? null : ai.metaData.getString("douyin.update.channel");
            if (v != null && v.matches("[a-z][a-z0-9_-]{0,19}")) return v;
        } catch (Throwable ignored) {}
        return "stable";
    }

    /** 自动检查的最短间隔（测试渠道 1 分钟，方便反复验证更新流程）。 */
    static long checkInterval(Context c) {
        return "test".equals(channel(c)) ? 60_000L : CHECK_INTERVAL_MS;
    }

    static final long CHECK_INTERVAL_MS = 10 * 60_000L;
    static final int CONNECT_TIMEOUT_MS = 4_000, READ_TIMEOUT_MS = 6_000;
}
