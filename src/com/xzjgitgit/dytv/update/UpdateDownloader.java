package com.xzjgitgit.dytv.update;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** 多源回退 + 断点续传下载 + SHA-256 校验。线程内同步执行，调用方放到后台线程。 */
final class UpdateDownloader {
    interface Progress { void on(long done, long total); }

    private volatile boolean cancelled;
    void cancel() { cancelled = true; }
    boolean isCancelled() { return cancelled; }

    static File dir(Context c) {
        File d = new File(c.getCacheDir(), "updates");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    File download(Context c, UpdateInfo info, Progress p) {
        File out = new File(dir(c), info.fileName()), part = new File(dir(c), info.fileName() + ".part");
        try {
            if (out.isFile() && verify(out, info)) return out;
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            // 清单 mirrors → 主 url → 自动派生的镜像，逐个尝试；任一源通过 SHA-256 即返回。
            for (String url : UpdateConfig.downloadUrls(info)) {
                if (cancelled) return null;
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                for (int attempt = 0; attempt < 2 && !cancelled; attempt++) {
                    if (attempt > 0) sleep(800L);
                    try {
                        fetch(url, info, part, p);
                        if (cancelled) return null;
                        if (part.length() == info.size && verify(part, info) && part.renameTo(out)) return out;
                        //noinspection ResultOfMethodCallIgnored
                        part.delete();
                        break;
                    } catch (Exception e) {
                        // 仅当已下载了部分有效数据时才在同源续传一次；否则直接换下一个源。
                        long have = part.isFile() ? part.length() : 0L;
                        if (attempt == 1 || have <= 0 || have >= info.size) {
                            //noinspection ResultOfMethodCallIgnored
                            part.delete();
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        return null;
    }

    private void fetch(String url, UpdateInfo info, File part, Progress p) throws Exception {
        long have = part.isFile() ? part.length() : 0;
        if (have > info.size) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            have = 0;
        }
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(UpdateConfig.CONNECT_TIMEOUT_MS);
            h.setReadTimeout(UpdateConfig.READ_TIMEOUT_MS);
            h.setRequestProperty("User-Agent", UpdateChecker.userAgent());
            if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
            int code = h.getResponseCode();
            if (code == 200) have = 0;
            else if (code != 206) throw new java.io.IOException("HTTP " + code);
            try (InputStream in = h.getInputStream(); RandomAccessFile f = new RandomAccessFile(part, "rw")) {
                f.setLength(have);
                f.seek(have);
                byte[] buf = new byte[64 * 1024];
                long done = have, lastTick = 0;
                int n;
                while (!cancelled && (n = in.read(buf)) > 0) {
                    f.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (p != null && now - lastTick > 250) {
                        lastTick = now;
                        p.on(done, info.size);
                    }
                }
                if (p != null) p.on(done, info.size);
            }
        } finally {
            h.disconnect();
        }
    }

    static boolean verify(File f, UpdateInfo info) {
        if (f.length() != info.size) return false;
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(java.util.Locale.US, "%02x", b));
            return sb.toString().equals(info.sha256);
        } catch (Exception e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
