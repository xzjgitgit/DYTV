package com.xzjgitgit.dytv.util;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Environment;
import android.os.StatFs;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public final class Images {
    private static final java.util.concurrent.ExecutorService IMAGE_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "dytv-img");
                t.setPriority(Thread.MIN_PRIORITY);
                t.setDaemon(true);
                return t;
            });
    private static final int MAX_IMAGE_BYTES = 6 * 1024 * 1024;

    /**
     * 图片清晰度上限按设备能力分档：低内存保持 540px 不放大；
     * 非低内存按屏幕宽度选 720p/1080p/2K-4K 档，避免 4K 电视也把封面压到 960px 发糊。
     */
    private static final int SCREEN_WIDTH_PX = displayWidthPx();
    private static final int MAX_CAP = resolveMaxCap();

    /**
     * 图片内存缓存按「内存 + 可用存储」分档：低内存 4MB；非低内存默认 16MB，
     * 高堆(>=384MB)且可用存储充足(>=4GB)时上浮到 24MB，可用存储不足 1GB 时收到 8MB。
     */
    private static final long CACHE_BYTES = resolveCacheBytes();
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>((int) CACHE_BYTES) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return value == null || value.isRecycled() ? 0 : value.getByteCount();
        }
    };

    private Images() {}

    private static int displayWidthPx() {
        try {
            DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
            if (dm != null && dm.widthPixels > 0) return dm.widthPixels;
        } catch (Throwable ignored) {}
        return 1920;
    }

    private static int resolveMaxCap() {
        if (com.xzjgitgit.dytv.App.isLowRamDevice()) return 540;
        int w = SCREEN_WIDTH_PX;
        if (w >= 2560) return 1280;
        if (w >= 1920) return 960;
        return 720;
    }

    private static long availableDataBytes() {
        try {
            StatFs sf = new StatFs(Environment.getDataDirectory().getPath());
            return sf.getAvailableBytes();
        } catch (Throwable ignored) {
            return Long.MAX_VALUE;
        }
    }

    private static long resolveCacheBytes() {
        long heap = Runtime.getRuntime().maxMemory();
        if (com.xzjgitgit.dytv.App.isLowRamDevice() || heap <= 192L * 1024L * 1024L) {
            return 4L * 1024L * 1024L;
        }
        long avail = availableDataBytes();
        if (avail < 1024L * 1024L * 1024L) return 8L * 1024L * 1024L;
        long heapMb = heap / (1024L * 1024L);
        if (heapMb >= 384L && avail >= 4096L * 1024L * 1024L) return 24L * 1024L * 1024L;
        return 16L * 1024L * 1024L;
    }

    /** 启动日志用：一眼确认本机图片分档，便于新机实测核对。 */
    public static String tierSummary() {
        return "cap=" + MAX_CAP + " cache=" + (CACHE_BYTES / 1024L / 1024L) + "MB screen=" + SCREEN_WIDTH_PX
                + " lowRam=" + com.xzjgitgit.dytv.App.isLowRamDevice();
    }

    public static void clear() {
        CACHE.evictAll();
    }

    public static void trimToHalf() {
        CACHE.trimToSize(Math.max(0, CACHE.size() / 2));
    }

    public static long usedBytes() {
        return CACHE.size();
    }

    public static int cacheCount() {
        return CACHE.snapshot().size();
    }

    public static void preload(final String url, final int widthPx) {
        if (url == null || url.isEmpty()) return;
        final String key = url + "#" + widthPx + "#0";
        if (CACHE.get(key) != null) return;
        IMAGE_POOL.execute(() -> fetchAndDecode(url, key, widthPx, 0));
    }

    public static void load(final String url, final ImageView view, final int widthPx, final int radiusPx) {
        if (url == null || url.isEmpty()) return;
        final String key = url + "#" + widthPx + "#" + radiusPx;
        final Bitmap cached = CACHE.get(key);
        view.setTag(key);
        view.animate().cancel();
        if (cached != null && !cached.isRecycled()) {
            view.setAlpha(1f);
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        IMAGE_POOL.execute(() -> {
            final Bitmap loaded = fetchAndDecode(url, key, widthPx, radiusPx);
            Async.ui(() -> {
                if (loaded != null && !loaded.isRecycled() && key.equals(view.getTag())) {
                    view.animate().cancel();
                    if (view.isShown()) {
                        view.setAlpha(0f);
                        view.setImageBitmap(loaded);
                        view.animate().alpha(1f).setDuration(160)
                                .setInterpolator(com.xzjgitgit.dytv.ui.Ui.ease()).start();
                    } else {
                        view.setAlpha(1f);
                        view.setImageBitmap(loaded);
                    }
                }
            });
        });
    }

    private static Bitmap fetchAndDecode(String url, String key, int widthPx, int radiusPx) {
        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", com.xzjgitgit.dytv.net.Http.UA);
            c.setRequestProperty("Referer", "https://www.douyin.com/");
            if (c.getResponseCode() >= 400) {
                return null;
            }
            byte[] data = read(c);
            if (data == null || data.length == 0) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int cap = widthPx > 420 ? Math.min(widthPx, MAX_CAP) : 420;
            int targetWidth = widthPx > 0 ? Math.min(widthPx, cap) : 420;
            int sample = 1;
            if (bounds.outWidth > 0) {
                while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            if (radiusPx == 0) {
                o.inPreferredConfig = Bitmap.Config.RGB_565;
            }
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (bmp != null) {
                if (bmp.getWidth() > targetWidth) {
                    int h = Math.max(1, bmp.getHeight() * targetWidth / bmp.getWidth());
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, targetWidth, h, true);
                    if (scaled != bmp) bmp.recycle();
                    bmp = scaled;
                }
                if (radiusPx != 0) bmp = round(bmp, radiusPx);
                CACHE.put(key, bmp);
                return bmp;
            }
        } catch (OutOfMemoryError oom) {
            CACHE.trimToSize(CACHE.size() / 2);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static byte[] read(HttpURLConnection c) throws Exception {
        try (InputStream is = c.getInputStream()) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > MAX_IMAGE_BYTES) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static Bitmap round(Bitmap src, int radiusPx) {
        int w = src.getWidth(), h = src.getHeight();
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP));
        Path path = new Path();
        if (radiusPx < 0) {
            canvas.drawCircle(w / 2f, h / 2f, Math.min(w, h) / 2f, paint);
        } else {
            path.addRoundRect(new RectF(0, 0, w, h), radiusPx, radiusPx, Path.Direction.CW);
            canvas.drawPath(path, paint);
        }
        src.recycle();
        return out;
    }

    /** 二维码按 URL + 尺寸缓存，避免切到搜索页反复执行两万多次 setPixel。 */
    private static final LruCache<String, Bitmap> QR_CACHE = new LruCache<>(8);

    public static Bitmap qr(String text, int size) {
        String key = text + "|" + size;
        Bitmap cached = QR_CACHE.get(key);
        if (cached != null) return cached;
        try {
            java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.HashMap<>();
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            com.google.zxing.qrcode.QRCodeWriter writer = new com.google.zxing.qrcode.QRCodeWriter();
            com.google.zxing.common.BitMatrix matrix = writer.encode(
                    text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints);
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    bmp.setPixel(x, y, matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                }
            }
            QR_CACHE.put(key, bmp);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }
}
