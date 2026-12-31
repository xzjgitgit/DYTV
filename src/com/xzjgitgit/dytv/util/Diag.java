package com.xzjgitgit.dytv.util;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 轻量诊断日志：写入应用外部文件目录，供用户通过 ADB 导出。
 * 只记录播放器状态、host、错误码等排障信息，不记录 URL 参数、Cookie 或令牌。
 */
public final class Diag {
    private static final Object LOCK = new Object();
    private static final long MAX_BYTES = 1024L * 1024L;
    /** 重复日志节流窗口：防同一错误刷屏把启动信息冲掉；crash 永不节流。 */
    private static final long THROTTLE_INFO_MS = 2_000L;
    private static final long THROTTLE_WARN_MS = 5_000L;
    private static final long THROTTLE_ERROR_MS = 10_000L;
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static File file;
    private static final Map<String, Long> LAST_WRITTEN = new HashMap<>();
    /** 普通日志无锁排队，由单后台线程批量落盘；队列有界，满时丢弃最旧一条，避免内存与磁盘 I/O 拖慢主线程。 */
    private static final int MAX_PENDING = 512;
    private static final BlockingQueue<String> PENDING = new ArrayBlockingQueue<>(MAX_PENDING);
    private static boolean writerStarted = false;

    private Diag() {}

    public static void init(Context c) {
        synchronized (LOCK) {
            if (file != null) return;
            try {
                file = pickLogFile(c);
                rotateIfNeeded();
            } catch (Throwable ignored) {
            }
        }
        if (file != null) ensureWriter();
        String version = "";
        try {
            version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        i("app", "start version=" + version + " sdk=" + Build.VERSION.SDK_INT
                + " brand=" + Build.BRAND + " model=" + Build.MODEL);
        String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "?";
        i("app", "abi=" + abi + " heap=" + (Runtime.getRuntime().maxMemory() / 1024L / 1024L) + "MB"
                + " preload=" + safePreload(c));
    }

    /** 依次尝试外部与内部目录，实际写入探测通过才采用，避免目录不可建时日志静默丢失。 */
    private static File pickLogFile(Context c) {
        File[] dirs = new File[] {
                c.getExternalFilesDir("logs"),
                new File(c.getFilesDir(), "logs")
        };
        for (File dir : dirs) {
            if (dir == null) continue;
            try {
                if (!dir.exists() && !dir.mkdirs()) continue;
                File f = new File(dir, "dytv.log");
                try (FileWriter probe = new FileWriter(f, true)) {
                    // 探测可写
                }
                return f;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String safePreload(Context c) {
        try {
            return String.valueOf(c.getSharedPreferences("data", Context.MODE_PRIVATE)
                    .getBoolean("preload", true));
        } catch (Throwable t) {
            return "?";
        }
    }

    public static String path() {
        synchronized (LOCK) {
            return file == null ? "" : file.getAbsolutePath();
        }
    }

    /** 读取日志尾部供局域网排障接口使用；按 UTF-8 边界丢弃开头残行并限制长度。 */
    public static String tailText(int maxChars) {
        synchronized (LOCK) {
            if (file == null || !file.isFile()) return "";
            List<String> pending = new ArrayList<>();
            PENDING.drainTo(pending);
            appendRecordsLocked(pending);
            int cap = Math.max(1024, Math.min(maxChars, 256 * 1024));
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long len = raf.length();
                if (len <= 0) return "";
                int readLen = (int) Math.min(len, cap * 2L);
                raf.seek(len - readLen);
                byte[] buf = new byte[readLen];
                raf.readFully(buf);
                String s = new String(buf, StandardCharsets.UTF_8);
                if (readLen < len) {
                    int nl = s.indexOf('\n');
                    if (nl >= 0) s = s.substring(nl + 1);
                    while (s.startsWith("\uFFFD")) {
                        int next = s.indexOf('\n');
                        if (next < 0) { s = ""; break; }
                        s = s.substring(next + 1);
                    }
                }
                if (s.length() > cap) s = s.substring(s.length() - cap);
                return s;
            } catch (Throwable ignored) {
                return "";
            }
        }
    }

    public static String host(String url) {
        if (url == null || url.isEmpty()) return "?";
        try {
            String h = android.net.Uri.parse(url).getHost();
            return h == null || h.isEmpty() ? "?" : h;
        } catch (Throwable t) {
            return "?";
        }
    }

    public static void i(String tag, String msg) {
        write("I", tag, msg, null);
    }

    public static void w(String tag, String msg) {
        write("W", tag, msg, null);
    }

    public static void e(String tag, String msg) {
        write("E", tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable error) {
        write("E", tag, msg, error);
    }

    private static void write(String level, String tag, String msg, Throwable error) {
        long now = System.currentTimeMillis();
        boolean allow = true;
        final boolean crash = "crash".equals(tag);
        synchronized (LOCK) {
            if (!crash) {
                String key = tag + "|" + level + "|" + stablePrefix(msg);
                Long last = LAST_WRITTEN.get(key);
                long window = error != null || "E".equals(level) ? THROTTLE_ERROR_MS
                        : "W".equals(level) ? THROTTLE_WARN_MS : THROTTLE_INFO_MS;
                if (last != null && now - last < window) {
                    allow = false;
                } else {
                    LAST_WRITTEN.put(key, now);
                    if (LAST_WRITTEN.size() > 128) {
                        Iterator<Map.Entry<String, Long>> it = LAST_WRITTEN.entrySet().iterator();
                        while (it.hasNext()) {
                            if (now - it.next().getValue() > 60_000L) it.remove();
                        }
                    }
                }
            }
            if (allow && file != null) {
                StringBuilder sb = new StringBuilder(96);
                sb.append(TIME.format(new Date())).append(' ').append(level).append('/').append(tag)
                        .append(": ").append(msg).append('\n');
                if (error != null) {
                    StringWriter sw = new StringWriter();
                    error.printStackTrace(new PrintWriter(sw));
                    sb.append(sw);
                    if (sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                }
                String record = sb.toString();
                if (crash) {
                    // 崩溃路径必须同步落盘，进程随时可能结束。
                    List<String> one = new ArrayList<>(1);
                    one.add(record);
                    appendRecordsLocked(one);
                } else {
                    // 普通日志交给后台线程批量写入，主线程不再做文件打开/写入/关闭。
                    if (!PENDING.offer(record)) {
                        PENDING.poll();
                        PENDING.offer(record);
                    }
                }
            }
        }
        if (!allow) return;
        String logTag = tag.startsWith("dytv-") ? tag : "dytv-" + tag;
        try {
            if (error == null) {
                if ("W".equals(level)) android.util.Log.w(logTag, msg);
                else if ("E".equals(level)) android.util.Log.e(logTag, msg);
                else android.util.Log.i(logTag, msg);
            } else {
                android.util.Log.e(logTag, msg, error);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 单后台线程消费日志队列，按批追加落盘；队列积压时合并为一次文件打开。 */
    private static void ensureWriter() {
        synchronized (LOCK) {
            if (writerStarted) return;
            writerStarted = true;
        }
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    String first = PENDING.take();
                    List<String> batch = new ArrayList<>(16);
                    batch.add(first);
                    PENDING.drainTo(batch, 31);
                    synchronized (LOCK) {
                        appendRecordsLocked(batch);
                    }
                } catch (InterruptedException ie) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "dytv-diag");
        t.setDaemon(true);
        t.start();
    }

    /** 调用方必须持有 LOCK。 */
    private static void appendRecordsLocked(List<String> records) {
        if (file == null || records == null || records.isEmpty()) return;
        try {
            rotateIfNeeded();
            try (FileWriter fw = new FileWriter(file, true);
                 PrintWriter pw = new PrintWriter(fw)) {
                for (String r : records) pw.print(r);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 取首词作为节流键，避免 id / 数字 / 耗时等动态值让去重失效。 */
    private static String stablePrefix(String msg) {
        if (msg == null) return "";
        String s = msg.trim();
        int sp = s.indexOf(' ');
        String token = sp > 0 ? s.substring(0, sp) : s;
        return token.length() > 48 ? token.substring(0, 48) : token;
    }

    private static void rotateIfNeeded() {
        if (file == null || file.length() <= MAX_BYTES) return;
        try {
            File old = new File(file.getParentFile(), "dytv.log.1");
            if (old.exists()) old.delete();
            file.renameTo(old);
        } catch (Throwable ignored) {
        }
    }
}
