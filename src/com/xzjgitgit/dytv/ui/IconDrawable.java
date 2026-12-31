package com.xzjgitgit.dytv.ui;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/**
 * 统一的 24 网格矢量图标。
 *
 * 规则：内容落在 3–21 的安全框内；描边 1.8、圆头圆角；
 * 实心图标（播放/暂停/上下集/星）用 CornerPathEffect 做圆角，避免尖角；
 * 每个图标是一条连续的轮廓或几条完整笔画，不再有断开的拼接段。
 */
public final class IconDrawable extends Drawable {
    private static final float STROKE = 1.8f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Matrix matrix = new Matrix();
    private CornerPathEffect soft = new CornerPathEffect(1.6f);
    private CornerPathEffect softer = new CornerPathEffect(1.1f);
    private float drawScale = 1f;
    private float simpleS = 1f, simpleOx, simpleOy;
    private int type, color;
    private boolean filled;
    private Bitmap cachedBitmap;
    private int cachedSize, cachedType, cachedColor;
    private boolean cachedFilled;

    public IconDrawable(int type, int color) { this.type = type; this.color = color; }
    public void setColor(int value) { color = value; invalidateSelf(); }
    public void setType(int value) { type = value; invalidateSelf(); }
    public void setFilled(boolean value) { filled = value; invalidateSelf(); }

    private void stroke() { paint.setStyle(Paint.Style.STROKE); paint.setPathEffect(null); }
    private void fill(CornerPathEffect round) { paint.setStyle(Paint.Style.FILL); paint.setPathEffect(round); }
    /** 先把 Path 顶点变换到实际像素，再在未缩放的 Canvas 上绘制，避免 Android 5.x HWUI 缩放画布栅格化发虚。 */
    private void flush(Canvas c) {
        path.transform(matrix);
        c.drawPath(path, paint);
        path.reset();
    }

    /** 快进快退专用：弧线 + 实心三角箭头（尖端沿转动方向，底边骑在弧线上），小尺寸下也清楚。 */
    private void arcArrowAt(Canvas c, float cx, float cy, float r, float start, float sweep, float size) {
        path.addArc(new RectF(cx - r, cy - r, cx + r, cy + r), start, sweep);
        flush(c);
        double end = Math.toRadians(start + sweep);
        float ex = cx + r * (float) Math.cos(end), ey = cy + r * (float) Math.sin(end);
        double fwd = end + (sweep > 0 ? Math.PI / 2 : -Math.PI / 2);
        float fx = (float) Math.cos(fwd), fy = (float) Math.sin(fwd), nx = -fy, ny = fx;
        path.moveTo(ex + fx * size, ey + fy * size);
        path.lineTo(ex - fx * size * .35f + nx * size, ey - fy * size * .35f + ny * size);
        path.lineTo(ex - fx * size * .35f - nx * size, ey - fy * size * .35f - ny * size);
        path.close();
        fill(new CornerPathEffect(.8f * drawScale)); flush(c); stroke();
    }

    /** 圆弧 + 顺着弧走向的箭头（刷新、快进快退共用）。 */
    private void arcArrow(Canvas c, float cx, float cy, float r, float start, float sweep) {
        path.addArc(new RectF(cx - r, cy - r, cx + r, cy + r), start, sweep);
        double end = Math.toRadians(start + sweep);
        float ex = cx + r * (float) Math.cos(end), ey = cy + r * (float) Math.sin(end);
        double dir = end + (sweep > 0 ? Math.PI / 2 : -Math.PI / 2);
        float wing = 3.6f;
        for (double off : new double[]{Math.toRadians(150), Math.toRadians(-150)}) {
            path.moveTo(ex, ey);
            path.lineTo(ex + wing * (float) Math.cos(dir + off), ey + wing * (float) Math.sin(dir + off));
        }
        flush(c);
    }

    /** 仅由直线/圆/圆角矩形/圆弧构成的图标：直接原生图元矢量绘制，零位图缓存。 */
    private static final boolean[] SIMPLE = new boolean[49];
    static {
        for (int t : new int[]{
                IconView.PLAY, IconView.PAUSE, IconView.PLUS, IconView.SEARCH, IconView.FILTER,
                IconView.BACK, IconView.HISTORY, IconView.CHEVRON_RIGHT, IconView.CLOSE, IconView.CHECK,
                IconView.EPISODES, IconView.PHONE, IconView.MORE, IconView.LOCATE, IconView.DANMAKU,
                IconView.RANK, IconView.SPEED, IconView.SLIDERS, IconView.INFO, IconView.ALERT,
                IconView.HIDE_CONTROLS, IconView.LIVE, IconView.SUN, IconView.FULLSCREEN,
                IconView.EXIT_FULLSCREEN, IconView.REFRESH, IconView.HEART, IconView.STAR,
                IconView.COMMENT, IconView.SHARE, IconView.USER, IconView.TRASH,
                IconView.LOGOUT, IconView.FRIENDS}) SIMPLE[t] = true;
    }

    private static boolean isSimple(int type) {
        return type >= 0 && type < SIMPLE.length && SIMPLE[type];
    }

    @Override public void invalidateSelf() {
        cachedBitmap = null;
        super.invalidateSelf();
    }

    @Override public void draw(Canvas canvas) {
        Rect b = getBounds();
        int size = (int) Math.min(b.width(), b.height());
        if (size <= 0) return;
        if (canvas.isHardwareAccelerated() && !isSimple(type)) {
            // Android 5.x HWUI 栅格化矢量 Path 边缘发虚；用软件 Skia 预渲染一次并缓存为位图
            if (cachedBitmap == null || cachedSize != size || cachedType != type
                    || cachedColor != color || cachedFilled != filled) {
                cachedBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                drawVector(new Canvas(cachedBitmap), size);
                cachedSize = size; cachedType = type; cachedColor = color; cachedFilled = filled;
            }
            canvas.drawBitmap(cachedBitmap,
                    b.left + (b.width() - size) / 2f, b.top + (b.height() - size) / 2f, bitmapPaint);
            return;
        }
        drawVector(canvas, size);
    }

    private void drawVector(Canvas canvas, float size) {
        int save = canvas.save();
        Rect b = getBounds();
        canvas.translate(b.left + (b.width() - size) / 2f, b.top + (b.height() - size) / 2f);
        float scale = size / 24f;
        drawScale = scale;
        float[] off = optical(type);
        if (isSimple(type)) {
            simpleS = scale;
            simpleOx = off[0] * scale;
            simpleOy = off[1] * scale;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setPathEffect(null);
            paint.setShadowLayer(0f, 0f, 0f, 0);
            paint.setStrokeWidth(STROKE * scale);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            path.reset();
            drawSimpleVector(canvas, type);
            path.reset();
            canvas.restoreToCount(save);
            return;
        }
        matrix.setScale(scale, scale);
        matrix.postTranslate(off[0] * scale, off[1] * scale);
        soft = new CornerPathEffect(1.6f * scale);
        softer = new CornerPathEffect(1.1f * scale);
        paint.setColor(color);
        paint.setShadowLayer(0f, 0f, 0f, 0);
        paint.setStrokeWidth(STROKE * scale);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        stroke();
        path.reset();
        // 以下仅处理含贝塞尔曲线/布尔运算/PathEffect/文字的复杂图标；
        // SIMPLE 中的 25 个简单图标已在上方走原生图元直绘。
        switch (type) {
            case IconView.HOME:
                path.moveTo(3.5f, 10.4f); path.lineTo(12, 3.6f); path.lineTo(20.5f, 10.4f);
                path.lineTo(20.5f, 18.6f); path.quadTo(20.5f, 20.5f, 18.6f, 20.5f);
                path.lineTo(14.6f, 20.5f); path.lineTo(14.6f, 15f); path.quadTo(14.6f, 14.2f, 13.8f, 14.2f);
                path.lineTo(10.2f, 14.2f); path.quadTo(9.4f, 14.2f, 9.4f, 15f); path.lineTo(9.4f, 20.5f);
                path.lineTo(5.4f, 20.5f); path.quadTo(3.5f, 20.5f, 3.5f, 18.6f); path.close();
                if (filled) fill(null);
                break;
            case IconView.SEARCH:
                path.addCircle(10.8f, 10.8f, 6.8f, Path.Direction.CW);
                path.moveTo(15.9f, 15.9f); path.lineTo(20.5f, 20.5f); break;
            case IconView.FILTER:
                for (int r = 0; r < 2; r++) for (int col = 0; col < 2; col++)
                    path.addRoundRect(new RectF(3.5f + col * 10, 3.5f + r * 10, 10.5f + col * 10, 10.5f + r * 10), 2.2f, 2.2f, Path.Direction.CW);
                break;
            case IconView.EPISODES:
                for (int r = 0; r < 3; r++) { float y = 6.5f + r * 5.5f; path.moveTo(9, y); path.lineTo(20.5f, y); }
                flush(canvas); fill(null);
                for (int r = 0; r < 3; r++) path.addCircle(4.8f, 6.5f + r * 5.5f, 1.3f, Path.Direction.CW);
                break;
            case IconView.HISTORY:
                path.addCircle(12, 12, 8.8f, Path.Direction.CW);
                path.moveTo(12, 7.4f); path.lineTo(12, 12); path.lineTo(15.2f, 14); break;
            case IconView.STAR:
                for (int i = 0; i < 10; i++) {
                    double a = -Math.PI / 2 + i * Math.PI / 5;
                    float r = i % 2 == 0 ? (filled ? 9.8f : 9.2f) : (filled ? 4.8f : 4.4f);
                    float x = 12 + r * (float) Math.cos(a), y = 12.5f + r * (float) Math.sin(a);
                    if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                }
                path.close();
                if (filled) fill(new CornerPathEffect(1.9f)); else paint.setPathEffect(softer);
                break;
            case IconView.SETTING:
                for (int k = 0; k < 8; k++) {
                    double a = Math.toRadians(k * 45);
                    float[][] pts = {{-17, 7.1f}, {-10, 9.6f}, {10, 9.6f}, {17, 7.1f}};
                    for (int j = 0; j < 4; j++) {
                        double t = a + Math.toRadians(pts[j][0]);
                        float x = 12 + pts[j][1] * (float) Math.cos(t), y = 12 + pts[j][1] * (float) Math.sin(t);
                        if (k == 0 && j == 0) path.moveTo(x, y); else path.lineTo(x, y);
                    }
                }
                path.close(); paint.setPathEffect(softer); flush(canvas); stroke();
                path.addCircle(12, 12, 3, Path.Direction.CW); break;
            case IconView.USER:
                path.addCircle(12, 8.2f, 3.9f, Path.Direction.CW);
                path.moveTo(4.6f, 20.4f); path.cubicTo(4.6f, 16.4f, 7.9f, 13.8f, 12, 13.8f); path.cubicTo(16.1f, 13.8f, 19.4f, 16.4f, 19.4f, 20.4f); break;
            case IconView.PHONE:
                path.addRoundRect(new RectF(6.4f, 2.8f, 17.6f, 21.2f), 3, 3, Path.Direction.CW);
                path.moveTo(10.6f, 18.2f); path.lineTo(13.4f, 18.2f); break;
            case IconView.REFRESH:
                arcArrow(canvas, 12, 12, 8.3f, 18, 300); break;
            case IconView.COMMENT:
                if (filled) {
                    // 抖音原生圆润实心评论气泡 + 内部三颗镂空圆点
                    Path bubble = new Path();
                    bubble.addRoundRect(new RectF(2.8f, 3.6f, 21.2f, 17.8f), 3.6f, 3.6f, Path.Direction.CW);
                    Path tail = new Path();
                    tail.moveTo(6.6f, 17.8f);
                    tail.lineTo(4.6f, 20.8f);
                    tail.lineTo(12.0f, 17.8f);
                    tail.close();
                    bubble.op(tail, Path.Op.UNION);
                    Path dots = new Path();
                    dots.addCircle(8.4f, 10.7f, 1.3f, Path.Direction.CW);
                    dots.addCircle(12.0f, 10.7f, 1.3f, Path.Direction.CW);
                    dots.addCircle(15.6f, 10.7f, 1.3f, Path.Direction.CW);
                    bubble.op(dots, Path.Op.DIFFERENCE);
                    path.set(bubble);
                    fill(null);
                } else {
                    path.moveTo(7.2f, 4); path.lineTo(16.8f, 4); path.quadTo(20.5f, 4, 20.5f, 7.7f);
                    path.lineTo(20.5f, 12.8f); path.quadTo(20.5f, 16.5f, 16.8f, 16.5f);
                    path.lineTo(11.2f, 16.5f); path.lineTo(7.2f, 20); path.lineTo(7.2f, 16.5f);
                    path.quadTo(3.5f, 16.5f, 3.5f, 12.8f); path.lineTo(3.5f, 7.7f); path.quadTo(3.5f, 4, 7.2f, 4); path.close();
                }
                break;
            case IconView.PLAY:
                path.moveTo(8.5f, 5.0f); path.lineTo(19.0f, 12.0f); path.lineTo(8.5f, 19.0f); path.close();
                fill(soft); break;
            case IconView.PAUSE:
                fill(null);
                path.addRoundRect(new RectF(6.6f, 5.0f, 10.2f, 19.0f), 1.6f, 1.6f, Path.Direction.CW);
                path.addRoundRect(new RectF(13.8f, 5.0f, 17.4f, 19.0f), 1.6f, 1.6f, Path.Direction.CW); break;
            case IconView.NEXT:
                path.moveTo(5.2f, 5.6f); path.lineTo(15.2f, 12); path.lineTo(5.2f, 18.4f); path.close();
                fill(soft); flush(canvas); fill(null);
                path.addRoundRect(new RectF(16.4f, 5.4f, 18.8f, 18.6f), 1.2f, 1.2f, Path.Direction.CW); break;
            case IconView.PREVIOUS:
                path.moveTo(18.8f, 5.6f); path.lineTo(8.8f, 12); path.lineTo(18.8f, 18.4f); path.close();
                fill(soft); flush(canvas); fill(null);
                path.addRoundRect(new RectF(5.2f, 5.4f, 7.6f, 18.6f), 1.2f, 1.2f, Path.Direction.CW); break;
            case IconView.REWIND:
            case IconView.FAST_FORWARD: {
                boolean back = type == IconView.REWIND;
                arcArrowAt(canvas, 12, 13.2f, 7.4f, back ? -150 : -30, back ? -296 : 296, 2.6f);
                fill(null);
                paint.setTextSize(8.2f);
                paint.setTypeface(Typeface.defaultFromStyle(Typeface.BOLD));
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("5", 12, 16.0f, paint);
                break;
            }
            case IconView.SPEED:
                path.addArc(new RectF(3.6f, 4.6f, 20.4f, 21.4f), 150, 240);
                path.moveTo(12, 13); path.lineTo(15.6f, 9.4f); flush(canvas); fill(null);
                path.addCircle(12, 13, 1.6f, Path.Direction.CW); break;
            case IconView.QUALITY:
                path.addRoundRect(new RectF(2.8f, 5.2f, 21.2f, 18.8f), 3.4f, 3.4f, Path.Direction.CW);
                path.moveTo(7, 9.2f); path.lineTo(7, 14.8f); path.moveTo(10.6f, 9.2f); path.lineTo(10.6f, 14.8f);
                path.moveTo(7, 12); path.lineTo(10.6f, 12);
                path.moveTo(13.6f, 9.2f); path.lineTo(13.6f, 14.8f); path.lineTo(15.2f, 14.8f);
                path.quadTo(17.8f, 14.8f, 17.8f, 12); path.quadTo(17.8f, 9.2f, 15.2f, 9.2f); path.close(); break;
            case IconView.LOCATE:
                path.addCircle(12, 12, 6.4f, Path.Direction.CW);
                path.moveTo(12, 2.8f); path.lineTo(12, 5.6f); path.moveTo(12, 18.4f); path.lineTo(12, 21.2f);
                path.moveTo(2.8f, 12); path.lineTo(5.6f, 12); path.moveTo(18.4f, 12); path.lineTo(21.2f, 12);
                flush(canvas); fill(null); path.addCircle(12, 12, 1.9f, Path.Direction.CW); break;
            case IconView.WIFI_OFF: {
                int layer = canvas.saveLayer(0, 0, 24, 24, null);
                float cy = 18.2f;
                for (float r : new float[]{4.2f, 8.3f, 12.4f})
                    path.addArc(new RectF(12 - r, cy - r, 12 + r, cy + r), 226, 88);
                flush(canvas);
                fill(null); path.addCircle(12, cy, 1.35f, Path.Direction.CW); flush(canvas);
                stroke();
                paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR)); paint.setStrokeWidth(STROKE + 1.9f);
                path.moveTo(3.6f, 3.6f); path.lineTo(20.4f, 20.4f); flush(canvas);
                paint.setXfermode(null); paint.setStrokeWidth(STROKE);
                path.moveTo(3.6f, 3.6f); path.lineTo(20.4f, 20.4f); flush(canvas);
                canvas.restoreToCount(layer);
                break;
            }
            case IconView.MORE:
                if (filled) {
                    fill(null);
                    for (int k = -1; k <= 1; k++) path.addCircle(12 + k * 4.6f, 12, 1.75f, Path.Direction.CW);
                } else {
                    path.addCircle(12, 12, 8.6f, Path.Direction.CW); flush(canvas);
                    fill(null);
                    for (int k = -1; k <= 1; k++) path.addCircle(12 + k * 3.6f, 12, 1.25f, Path.Direction.CW);
                    flush(canvas); stroke();
                }
                break;
            case IconView.LOGOUT:
                path.moveTo(10.5f, 4f); path.lineTo(6.2f, 4f); path.quadTo(4f, 4f, 4f, 6.2f);
                path.lineTo(4f, 17.8f); path.quadTo(4f, 20f, 6.2f, 20f); path.lineTo(10.5f, 20f);
                path.moveTo(10f, 12f); path.lineTo(20f, 12f);
                path.moveTo(16.2f, 8.2f); path.lineTo(20f, 12f); path.lineTo(16.2f, 15.8f);
                break;
            case IconView.DISCOVER:
                path.addRoundRect(new RectF(5.4f, 2.8f, 18.6f, 21.2f), 3.2f, 3.2f, Path.Direction.CW);
                flush(canvas); fill(soft);
                path.moveTo(10.2f, 8.6f); path.lineTo(15.4f, 12f); path.lineTo(10.2f, 15.4f); path.close(); break;
            case IconView.RANK:
                path.addRoundRect(new RectF(3.6f, 11.6f, 8.4f, 20.2f), 1.6f, 1.6f, Path.Direction.CW);
                path.addRoundRect(new RectF(9.6f, 4.2f, 14.4f, 20.2f), 1.6f, 1.6f, Path.Direction.CW);
                path.addRoundRect(new RectF(15.6f, 8.2f, 20.4f, 20.2f), 1.6f, 1.6f, Path.Direction.CW); break;
            case IconView.DANMAKU:
                path.addRoundRect(new RectF(2.8f, 4.6f, 21.2f, 19.4f), 3.4f, 3.4f, Path.Direction.CW);
                path.moveTo(6.6f, 9.2f); path.lineTo(13.4f, 9.2f);
                path.moveTo(10.6f, 12.4f); path.lineTo(17.4f, 12.4f);
                path.moveTo(6.6f, 15.6f); path.lineTo(11.4f, 15.6f); break;
            case IconView.SLIDERS:
                path.moveTo(4, 7); path.lineTo(20, 7); path.moveTo(4, 12); path.lineTo(20, 12); path.moveTo(4, 17); path.lineTo(20, 17);
                flush(canvas);
                fill(null); path.addCircle(9, 7, 2.3f, Path.Direction.CW); path.addCircle(15.5f, 12, 2.3f, Path.Direction.CW); path.addCircle(7.5f, 17, 2.3f, Path.Direction.CW); break;
            case IconView.APPEARANCE:
                path.addCircle(12, 12, 8.6f, Path.Direction.CW);
                flush(canvas);
                fill(null); path.moveTo(12, 3.4f); path.arcTo(new android.graphics.RectF(3.4f, 3.4f, 20.6f, 20.6f), -90, 180); path.close(); break;
            case IconView.STORAGE:
                path.addOval(new android.graphics.RectF(5, 3.8f, 19, 8.2f), Path.Direction.CW);
                path.moveTo(5, 6); path.lineTo(5, 18); path.quadTo(5, 20.2f, 12, 20.2f); path.quadTo(19, 20.2f, 19, 18); path.lineTo(19, 6);
                path.moveTo(5, 12); path.quadTo(5, 14.2f, 12, 14.2f); path.quadTo(19, 14.2f, 19, 12); break;
            case IconView.PLAY_CIRCLE:
                path.addCircle(12, 12, 9, Path.Direction.CW);
                flush(canvas);
                fill(new CornerPathEffect(1.2f)); path.moveTo(10.2f, 8.4f); path.lineTo(15.8f, 12); path.lineTo(10.2f, 15.6f); path.close(); break;
            case IconView.INFO:
                path.addCircle(12, 12, 9, Path.Direction.CW);
                path.moveTo(12, 11); path.lineTo(12, 16.8f);
                flush(canvas); fill(null); path.addCircle(12, 7.6f, 1.2f, Path.Direction.CW); break;
            case IconView.ALERT:
                path.addCircle(12, 12, 9, Path.Direction.CW);
                path.moveTo(12, 7.2f); path.lineTo(12, 13.2f);
                flush(canvas); fill(null); path.addCircle(12, 16.6f, 1.2f, Path.Direction.CW); break;
            case IconView.CHEVRON_RIGHT:
                path.moveTo(9.4f, 5.6f); path.lineTo(15.8f, 12); path.lineTo(9.4f, 18.4f); break;
            case IconView.BACK:
                path.moveTo(14.6f, 5.6f); path.lineTo(8.2f, 12); path.lineTo(14.6f, 18.4f); break;
            case IconView.CLOSE:
                path.moveTo(6.2f, 6.2f); path.lineTo(17.8f, 17.8f); path.moveTo(17.8f, 6.2f); path.lineTo(6.2f, 17.8f); break;
            case IconView.CHECK:
                path.moveTo(5, 12.6f); path.lineTo(9.6f, 17.2f); path.lineTo(19, 7.4f); break;
            case IconView.PLUS:
                path.moveTo(12, 5); path.lineTo(12, 19); path.moveTo(5, 12); path.lineTo(19, 12); break;
            case IconView.HEART:
                if (filled) {
                    // 抖音原生饱满对称红心轮廓
                    path.moveTo(12f, 20.3f);
                    path.cubicTo(2.4f, 14.5f, 2.1f, 5.4f, 7.5f, 4.5f);
                    path.cubicTo(9.8f, 4.1f, 11.3f, 5.5f, 12f, 7.0f);
                    path.cubicTo(12.7f, 5.5f, 14.2f, 4.1f, 16.5f, 4.5f);
                    path.cubicTo(21.9f, 5.4f, 21.6f, 14.5f, 12f, 20.3f);
                    path.close();
                    fill(new CornerPathEffect(1.0f));
                } else {
                    path.moveTo(12, 20.2f);
                    path.cubicTo(12, 20.2f, 3.6f, 15.3f, 3.6f, 9.3f); path.cubicTo(3.6f, 6.6f, 5.6f, 4.6f, 8.1f, 4.6f);
                    path.cubicTo(9.8f, 4.6f, 11.2f, 5.5f, 12, 6.9f); path.cubicTo(12.8f, 5.5f, 14.2f, 4.6f, 15.9f, 4.6f);
                    path.cubicTo(18.4f, 4.6f, 20.4f, 6.6f, 20.4f, 9.3f); path.cubicTo(20.4f, 15.3f, 12, 20.2f, 12, 20.2f); path.close();
                }
                break;
            case IconView.TRASH:
                path.moveTo(4, 6.8f); path.lineTo(20, 6.8f);
                path.moveTo(9.4f, 6.8f); path.lineTo(9.4f, 4.9f); path.quadTo(9.4f, 4, 10.3f, 4); path.lineTo(13.7f, 4); path.quadTo(14.6f, 4, 14.6f, 4.9f); path.lineTo(14.6f, 6.8f);
                path.moveTo(6.1f, 6.8f); path.lineTo(7, 19); path.quadTo(7.1f, 20.4f, 8.5f, 20.4f); path.lineTo(15.5f, 20.4f); path.quadTo(16.9f, 20.4f, 17, 19); path.lineTo(17.9f, 6.8f);
                path.moveTo(10.2f, 10.6f); path.lineTo(10.2f, 16.4f); path.moveTo(13.8f, 10.6f); path.lineTo(13.8f, 16.4f); break;
            case IconView.DOWNLOAD:
                path.moveTo(12, 3.8f); path.lineTo(12, 14.6f); path.moveTo(7.6f, 10.4f); path.lineTo(12, 14.8f); path.lineTo(16.4f, 10.4f);
                path.moveTo(4.4f, 15.8f); path.lineTo(4.4f, 18.4f); path.quadTo(4.4f, 20.2f, 6.2f, 20.2f); path.lineTo(17.8f, 20.2f); path.quadTo(19.6f, 20.2f, 19.6f, 18.4f); path.lineTo(19.6f, 15.8f); break;
            case IconView.LOCK:
                path.moveTo(8, 10.6f); path.lineTo(8, 7.8f); path.cubicTo(8, 5.4f, 9.8f, 3.8f, 12, 3.8f); path.cubicTo(14.2f, 3.8f, 16, 5.4f, 16, 7.8f); path.lineTo(16, 10.6f);
                path.addRoundRect(new RectF(5, 10.6f, 19, 20.4f), 2.4f, 2.4f, Path.Direction.CW);
                path.moveTo(12, 14.4f); path.lineTo(12, 16.6f); break;
            case IconView.MOON: {
                Path cut = new Path();
                cut.addCircle(16.2f, 7.6f, 7.4f, Path.Direction.CW);
                path.addCircle(11.6f, 12.4f, 8.6f, Path.Direction.CW);
                path.op(cut, Path.Op.DIFFERENCE);
                if (filled) fill(null);
                break;
            }
            case IconView.SUN: {
                path.addCircle(12, 12, 4.4f, Path.Direction.CW);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    path.moveTo(12 + (float) Math.cos(a) * 7.6f, 12 + (float) Math.sin(a) * 7.6f);
                    path.lineTo(12 + (float) Math.cos(a) * 10f, 12 + (float) Math.sin(a) * 10f);
                }
                break;
            }
            case IconView.HIDE_CONTROLS:
                path.addRoundRect(new RectF(3.5f, 3.5f, 20.5f, 20.5f), 3.5f, 3.5f, Path.Direction.CW);
                path.moveTo(8.4f, 10); path.lineTo(12, 13.6f); path.lineTo(15.6f, 10); break;
            case IconView.LIVE: {   // 直播：圆点 + 两侧信号弧（广播信号）
                path.addCircle(12, 12, 2.3f, Path.Direction.CW);
                flush(canvas); fill(null);
                path.addArc(new RectF(6.6f, 6.6f, 17.4f, 17.4f), -48, 96);
                path.addArc(new RectF(6.6f, 6.6f, 17.4f, 17.4f), 132, 96);
                path.addArc(new RectF(3.1f, 3.1f, 20.9f, 20.9f), -48, 96);
                path.addArc(new RectF(3.1f, 3.1f, 20.9f, 20.9f), 132, 96);
                break;
            }
            case IconView.FRIENDS: {   // 朋友：两个人
                path.addCircle(9, 8.6f, 3.1f, Path.Direction.CW);
                path.moveTo(3.4f, 19.8f); path.cubicTo(3.4f, 16.4f, 5.9f, 14.4f, 9, 14.4f); path.cubicTo(12.1f, 14.4f, 14.6f, 16.4f, 14.6f, 19.8f);
                path.moveTo(15.2f, 5.9f); path.cubicTo(17.0f, 6.2f, 18.3f, 7.7f, 18.3f, 9.5f); path.cubicTo(18.3f, 11.3f, 17.0f, 12.8f, 15.2f, 13.1f);
                path.moveTo(17.0f, 14.8f); path.cubicTo(19.4f, 15.5f, 20.8f, 17.3f, 20.8f, 19.8f);
                break;
            }
            case IconView.SHARE: {
                if (filled) {
                    // 抖音原生向右弯折转发实心箭头
                    path.moveTo(21.2f, 10.6f);
                    path.lineTo(13.4f, 4.2f);
                    path.lineTo(13.4f, 8.0f);
                    path.cubicTo(7.2f, 8.2f, 3.8f, 12.0f, 3.2f, 18.8f);
                    path.cubicTo(5.6f, 14.8f, 8.8f, 13.2f, 13.4f, 13.2f);
                    path.lineTo(13.4f, 17.0f);
                    path.close();
                    fill(new CornerPathEffect(1.0f));
                } else {
                    path.moveTo(12, 15.2f); path.lineTo(12, 4.2f);
                    path.moveTo(8.2f, 8f); path.lineTo(12, 4.2f); path.lineTo(15.8f, 8f);
                    path.moveTo(5.6f, 12.4f); path.lineTo(5.6f, 17.4f); path.quadTo(5.6f, 19.6f, 7.8f, 19.6f);
                    path.lineTo(16.2f, 19.6f); path.quadTo(18.4f, 19.6f, 18.4f, 17.4f); path.lineTo(18.4f, 12.4f);
                }
                break;
            }
            case IconView.FULLSCREEN:
                path.moveTo(4, 8.6f); path.lineTo(4, 4); path.lineTo(8.6f, 4);
                path.moveTo(15.4f, 4); path.lineTo(20, 4); path.lineTo(20, 8.6f);
                path.moveTo(20, 15.4f); path.lineTo(20, 20); path.lineTo(15.4f, 20);
                path.moveTo(8.6f, 20); path.lineTo(4, 20); path.lineTo(4, 15.4f);
                break;
            case IconView.EXIT_FULLSCREEN:
                path.moveTo(4, 8.6f); path.lineTo(8.6f, 8.6f); path.lineTo(8.6f, 4);
                path.moveTo(15.4f, 4); path.lineTo(15.4f, 8.6f); path.lineTo(20, 8.6f);
                path.moveTo(20, 15.4f); path.lineTo(15.4f, 15.4f); path.lineTo(15.4f, 20);
                path.moveTo(8.6f, 20); path.lineTo(8.6f, 15.4f); path.lineTo(4, 15.4f);
                break;
        }
        flush(canvas);
        paint.setPathEffect(null);
        paint.setShadowLayer(0f, 0f, 0f, 0);
        canvas.restoreToCount(save);
    }

    /** 24 网格坐标直接映射到实际像素，不缩放 Canvas，避免 Android 5.x HWUI 缩放画布发虚。 */
    private void ll(Canvas c, float x1, float y1, float x2, float y2) {
        c.drawLine(x1 * simpleS + simpleOx, y1 * simpleS + simpleOy,
                x2 * simpleS + simpleOx, y2 * simpleS + simpleOy, paint);
    }
    private void cc(Canvas c, float x, float y, float r) {
        c.drawCircle(x * simpleS + simpleOx, y * simpleS + simpleOy, r * simpleS, paint);
    }
    private void rr(Canvas c, float x1, float y1, float x2, float y2, float r) {
        c.drawRoundRect(x1 * simpleS + simpleOx, y1 * simpleS + simpleOy,
                x2 * simpleS + simpleOx, y2 * simpleS + simpleOy, r * simpleS, r * simpleS, paint);
    }
    private void aa(Canvas c, float x1, float y1, float x2, float y2, float start, float sweep) {
        c.drawArc(new RectF(x1 * simpleS + simpleOx, y1 * simpleS + simpleOy,
                x2 * simpleS + simpleOx, y2 * simpleS + simpleOy), start, sweep, false, paint);
    }
    /** 24 网格坐标映射到实际像素的 Path 笔画，避免缩放 Canvas 与 CornerPathEffect。 */
    private void pm(float x, float y) { path.moveTo(x * simpleS + simpleOx, y * simpleS + simpleOy); }
    private void pl(float x, float y) { path.lineTo(x * simpleS + simpleOx, y * simpleS + simpleOy); }
    private void pq(float x1, float y1, float x2, float y2) {
        path.quadTo(x1 * simpleS + simpleOx, y1 * simpleS + simpleOy,
                x2 * simpleS + simpleOx, y2 * simpleS + simpleOy);
    }
    private void pc(float x1, float y1, float x2, float y2, float x3, float y3) {
        path.cubicTo(x1 * simpleS + simpleOx, y1 * simpleS + simpleOy,
                x2 * simpleS + simpleOx, y2 * simpleS + simpleOy,
                x3 * simpleS + simpleOx, y3 * simpleS + simpleOy);
    }
    private void pac(float x, float y, float r) {
        path.addCircle(x * simpleS + simpleOx, y * simpleS + simpleOy, r * simpleS, Path.Direction.CW);
    }
    private void flushPath(Canvas c) { c.drawPath(path, paint); path.reset(); }
    /** 按实际像素给闭合多边形倒圆角，替代 CornerPathEffect。 */
    private void roundedPoly(Canvas c, float[][] pts, float radius) {
        float r = radius * simpleS;
        int n = pts.length;
        for (int i = 0; i < n; i++) {
            float[] prev = pts[(i + n - 1) % n], cur = pts[i], next = pts[(i + 1) % n];
            float cx = cur[0] * simpleS + simpleOx, cy = cur[1] * simpleS + simpleOy;
            float px = prev[0] * simpleS + simpleOx, py = prev[1] * simpleS + simpleOy;
            float nx = next[0] * simpleS + simpleOx, ny = next[1] * simpleS + simpleOy;
            float d1 = (float) Math.hypot(cx - px, cy - py);
            float d2 = (float) Math.hypot(nx - cx, ny - cy);
            float ax = cx - (cx - px) / d1 * r, ay = cy - (cy - py) / d1 * r;
            float bx = cx + (nx - cx) / d2 * r, by = cy + (ny - cy) / d2 * r;
            if (i == 0) path.moveTo(ax, ay); else path.lineTo(ax, ay);
            path.quadTo(cx, cy, bx, by);
        }
        path.close();
        flushPath(c);
    }

    /** 与 Path 版本几何完全一致的原生图元实现，供 25 个简单图标零位图直绘。 */
    private void drawSimpleVector(Canvas c, int type) {
        switch (type) {
            case IconView.PLAY:
                paint.setStyle(Paint.Style.FILL);
                roundedTriangle(c, simpleS);
                return;
            case IconView.PAUSE:
                paint.setStyle(Paint.Style.FILL);
                rr(c, 6.6f, 5.0f, 10.2f, 19.0f, 1.6f);
                rr(c, 13.8f, 5.0f, 17.4f, 19.0f, 1.6f);
                return;
            case IconView.SEARCH:
                cc(c, 10.8f, 10.8f, 6.8f);
                ll(c, 15.9f, 15.9f, 20.5f, 20.5f);
                return;
            case IconView.FILTER:
                for (int r = 0; r < 2; r++) for (int col = 0; col < 2; col++)
                    rr(c, 3.5f + col * 10, 3.5f + r * 10,
                            10.5f + col * 10, 10.5f + r * 10, 2.2f);
                return;
            case IconView.EPISODES:
                for (int r = 0; r < 3; r++) ll(c, 9, 6.5f + r * 5.5f, 20.5f, 6.5f + r * 5.5f);
                paint.setStyle(Paint.Style.FILL);
                for (int r = 0; r < 3; r++) cc(c, 4.8f, 6.5f + r * 5.5f, 1.3f);
                return;
            case IconView.HISTORY:
                cc(c, 12, 12, 8.8f);
                ll(c, 12, 7.4f, 12, 12);
                ll(c, 12, 12, 15.2f, 14);
                return;
            case IconView.MORE:
                if (filled) {
                    paint.setStyle(Paint.Style.FILL);
                    for (int k = -1; k <= 1; k++) cc(c, 12 + k * 4.6f, 12, 1.75f);
                } else {
                    cc(c, 12, 12, 8.6f);
                    paint.setStyle(Paint.Style.FILL);
                    for (int k = -1; k <= 1; k++) cc(c, 12 + k * 3.6f, 12, 1.25f);
                }
                return;
            case IconView.CHEVRON_RIGHT:
                ll(c, 9.4f, 5.6f, 15.8f, 12); ll(c, 15.8f, 12, 9.4f, 18.4f); return;
            case IconView.BACK:
                ll(c, 14.6f, 5.6f, 8.2f, 12); ll(c, 8.2f, 12, 14.6f, 18.4f); return;
            case IconView.CLOSE:
                ll(c, 6.2f, 6.2f, 17.8f, 17.8f); ll(c, 17.8f, 6.2f, 6.2f, 17.8f); return;
            case IconView.CHECK:
                ll(c, 5, 12.6f, 9.6f, 17.2f); ll(c, 9.6f, 17.2f, 19, 7.4f); return;
            case IconView.PLUS:
                ll(c, 12, 5, 12, 19); ll(c, 5, 12, 19, 12); return;
            case IconView.FULLSCREEN:
                ll(c, 4, 8.6f, 4, 4); ll(c, 4, 4, 8.6f, 4);
                ll(c, 15.4f, 4, 20, 4); ll(c, 20, 4, 20, 8.6f);
                ll(c, 20, 15.4f, 20, 20); ll(c, 20, 20, 15.4f, 20);
                ll(c, 8.6f, 20, 4, 20); ll(c, 4, 20, 4, 15.4f); return;
            case IconView.EXIT_FULLSCREEN:
                ll(c, 4, 8.6f, 8.6f, 8.6f); ll(c, 8.6f, 8.6f, 8.6f, 4);
                ll(c, 15.4f, 4, 15.4f, 8.6f); ll(c, 15.4f, 8.6f, 20, 8.6f);
                ll(c, 20, 15.4f, 15.4f, 15.4f); ll(c, 15.4f, 15.4f, 15.4f, 20);
                ll(c, 8.6f, 20, 8.6f, 15.4f); ll(c, 8.6f, 15.4f, 4, 15.4f); return;
            case IconView.RANK:
                rr(c, 3.6f, 11.6f, 8.4f, 20.2f, 1.6f);
                rr(c, 9.6f, 4.2f, 14.4f, 20.2f, 1.6f);
                rr(c, 15.6f, 8.2f, 20.4f, 20.2f, 1.6f); return;
            case IconView.SLIDERS:
                ll(c, 4, 7, 20, 7); ll(c, 4, 12, 20, 12); ll(c, 4, 17, 20, 17);
                paint.setStyle(Paint.Style.FILL);
                cc(c, 9, 7, 2.3f); cc(c, 15.5f, 12, 2.3f); cc(c, 7.5f, 17, 2.3f); return;
            case IconView.INFO:
                cc(c, 12, 12, 9); ll(c, 12, 11, 12, 16.8f);
                paint.setStyle(Paint.Style.FILL); cc(c, 12, 7.6f, 1.2f); return;
            case IconView.ALERT:
                cc(c, 12, 12, 9); ll(c, 12, 7.2f, 12, 13.2f);
                paint.setStyle(Paint.Style.FILL); cc(c, 12, 16.6f, 1.2f); return;
            case IconView.LOCATE:
                cc(c, 12, 12, 6.4f);
                ll(c, 12, 2.8f, 12, 5.6f); ll(c, 12, 18.4f, 12, 21.2f);
                ll(c, 2.8f, 12, 5.6f, 12); ll(c, 18.4f, 12, 21.2f, 12);
                paint.setStyle(Paint.Style.FILL); cc(c, 12, 12, 1.9f); return;
            case IconView.SPEED:
                aa(c, 3.6f, 4.6f, 20.4f, 21.4f, 150, 240);
                ll(c, 12, 13, 15.6f, 9.4f);
                paint.setStyle(Paint.Style.FILL); cc(c, 12, 13, 1.6f); return;
            case IconView.LIVE:
                paint.setStyle(Paint.Style.FILL); cc(c, 12, 12, 2.3f);
                paint.setStyle(Paint.Style.STROKE);
                aa(c, 6.6f, 6.6f, 17.4f, 17.4f, -48, 96);
                aa(c, 6.6f, 6.6f, 17.4f, 17.4f, 132, 96);
                aa(c, 3.1f, 3.1f, 20.9f, 20.9f, -48, 96);
                aa(c, 3.1f, 3.1f, 20.9f, 20.9f, 132, 96); return;
            case IconView.SUN:
                cc(c, 12, 12, 4.4f);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    ll(c, 12 + (float) Math.cos(a) * 7.6f, 12 + (float) Math.sin(a) * 7.6f,
                            12 + (float) Math.cos(a) * 10f, 12 + (float) Math.sin(a) * 10f);
                }
                return;
            case IconView.HIDE_CONTROLS:
                rr(c, 3.5f, 3.5f, 20.5f, 20.5f, 3.5f);
                ll(c, 8.4f, 10, 12, 13.6f); ll(c, 12, 13.6f, 15.6f, 10); return;
            case IconView.PHONE:
                rr(c, 6.4f, 2.8f, 17.6f, 21.2f, 3);
                ll(c, 10.6f, 18.2f, 13.4f, 18.2f); return;
            case IconView.DANMAKU:
                rr(c, 2.8f, 4.6f, 21.2f, 19.4f, 3.4f);
                ll(c, 6.6f, 9.2f, 13.4f, 9.2f);
                ll(c, 10.6f, 12.4f, 17.4f, 12.4f);
                ll(c, 6.6f, 15.6f, 11.4f, 15.6f); return;
            case IconView.REFRESH: {
                paint.setStyle(Paint.Style.STROKE);
                float cx = 12f, cy = 12f, r = 8.3f, start = 18f, sweep = 300f, wing = 3.6f;
                aa(c, cx - r, cy - r, cx + r, cy + r, start, sweep);
                double end = Math.toRadians(start + sweep);
                float ex = cx + r * (float) Math.cos(end), ey = cy + r * (float) Math.sin(end);
                double dir = end + Math.PI / 2;
                for (double off : new double[]{Math.toRadians(150), Math.toRadians(-150)}) {
                    ll(c, ex, ey,
                            ex + wing * (float) Math.cos(dir + off),
                            ey + wing * (float) Math.sin(dir + off));
                }
                return;
            }
            case IconView.HEART:
                if (filled) {
                    paint.setStyle(Paint.Style.FILL);
                    pm(12f, 20.3f);
                    pc(2.4f, 14.5f, 2.1f, 5.4f, 7.5f, 4.5f);
                    pc(9.8f, 4.1f, 11.3f, 5.5f, 12f, 7.0f);
                    pc(12.7f, 5.5f, 14.2f, 4.1f, 16.5f, 4.5f);
                    pc(21.9f, 5.4f, 21.6f, 14.5f, 12f, 20.3f);
                    path.close();
                } else {
                    paint.setStyle(Paint.Style.STROKE);
                    pm(12, 20.2f);
                    pc(12, 20.2f, 3.6f, 15.3f, 3.6f, 9.3f);
                    pc(3.6f, 6.6f, 5.6f, 4.6f, 8.1f, 4.6f);
                    pc(9.8f, 4.6f, 11.2f, 5.5f, 12, 6.9f);
                    pc(12.8f, 5.5f, 14.2f, 4.6f, 15.9f, 4.6f);
                    pc(18.4f, 4.6f, 20.4f, 6.6f, 20.4f, 9.3f);
                    pc(20.4f, 15.3f, 12, 20.2f, 12, 20.2f);
                    path.close();
                }
                flushPath(c);
                return;
            case IconView.STAR: {
                float[][] pts = new float[10][2];
                for (int i = 0; i < 10; i++) {
                    double a = -Math.PI / 2 + i * Math.PI / 5;
                    float r = i % 2 == 0 ? (filled ? 9.8f : 9.2f) : (filled ? 4.8f : 4.4f);
                    pts[i][0] = 12 + r * (float) Math.cos(a);
                    pts[i][1] = 12.5f + r * (float) Math.sin(a);
                }
                paint.setStyle(filled ? Paint.Style.FILL : Paint.Style.STROKE);
                roundedPoly(c, pts, filled ? 1.9f : 1.1f);
                return;
            }
            case IconView.COMMENT:
                if (filled) {
                    // 圆角四边形气泡 + 宽尖角为单一闭合轮廓，三颗圆点用 EVEN_ODD 挖空；
                    // 左右各留竖直直线段（y=7.2..14.2），四角 radius 3.6，底边与尾巴两根共线于 y=17.8
                    paint.setStyle(Paint.Style.FILL);
                    pm(6.4f, 3.6f); pl(17.6f, 3.6f);
                    pq(21.2f, 3.6f, 21.2f, 7.2f); pl(21.2f, 14.2f);
                    pq(21.2f, 17.8f, 17.6f, 17.8f);
                    pl(12.0f, 17.8f); pl(4.6f, 20.8f); pl(6.6f, 17.8f);
                    pq(2.8f, 17.8f, 2.8f, 14.2f); pl(2.8f, 7.2f);
                    pq(2.8f, 3.6f, 6.4f, 3.6f);
                    path.close();
                    pac(8.4f, 10.7f, 1.3f);
                    pac(12.0f, 10.7f, 1.3f);
                    pac(15.6f, 10.7f, 1.3f);
                    path.setFillType(Path.FillType.EVEN_ODD);
                    flushPath(c);
                    path.setFillType(Path.FillType.WINDING);
                } else {
                    paint.setStyle(Paint.Style.STROKE);
                    pm(7.2f, 4); pl(16.8f, 4); pq(20.5f, 4, 20.5f, 7.7f);
                    pl(20.5f, 12.8f); pq(20.5f, 16.5f, 16.8f, 16.5f);
                    pl(11.2f, 16.5f); pl(7.2f, 20); pl(7.2f, 16.5f);
                    pq(3.5f, 16.5f, 3.5f, 12.8f); pl(3.5f, 7.7f); pq(3.5f, 4, 7.2f, 4);
                    path.close();
                    flushPath(c);
                }
                return;
            case IconView.SHARE:
                if (filled) {
                    paint.setStyle(Paint.Style.FILL);
                    pm(21.2f, 10.6f); pl(13.4f, 4.2f); pl(13.4f, 8.0f);
                    pc(7.2f, 8.2f, 3.8f, 12.0f, 3.2f, 18.8f);
                    pc(5.6f, 14.8f, 8.8f, 13.2f, 13.4f, 13.2f);
                    pl(13.4f, 17.0f); path.close();
                } else {
                    paint.setStyle(Paint.Style.STROKE);
                    pm(12, 15.2f); pl(12, 4.2f);
                    pm(8.2f, 8f); pl(12, 4.2f); pl(15.8f, 8f);
                    pm(5.6f, 12.4f); pl(5.6f, 17.4f); pq(5.6f, 19.6f, 7.8f, 19.6f);
                    pl(16.2f, 19.6f); pq(18.4f, 19.6f, 18.4f, 17.4f); pl(18.4f, 12.4f);
                }
                flushPath(c);
                return;
            case IconView.USER:
                paint.setStyle(Paint.Style.STROKE);
                cc(c, 12, 8.2f, 3.9f);
                aa(c, 4.6f, 13.8f, 19.4f, 27.0f, 180, 180);
                return;
            case IconView.TRASH:
                paint.setStyle(Paint.Style.STROKE);
                ll(c, 4, 6.8f, 20, 6.8f);
                pm(9.4f, 6.8f); pl(9.4f, 4.9f); pq(9.4f, 4, 10.3f, 4);
                pl(13.7f, 4); pq(14.6f, 4, 14.6f, 4.9f); pl(14.6f, 6.8f);
                flushPath(c);
                pm(6.1f, 6.8f); pl(7.0f, 19f); pq(7.1f, 20.4f, 8.5f, 20.4f);
                pl(15.5f, 20.4f); pq(16.9f, 20.4f, 17f, 19f); pl(17.9f, 6.8f);
                flushPath(c);
                ll(c, 10.2f, 10.6f, 10.2f, 16.4f);
                ll(c, 13.8f, 10.6f, 13.8f, 16.4f);
                return;
            case IconView.LOGOUT:
                paint.setStyle(Paint.Style.STROKE);
                ll(c, 10.5f, 4, 6.2f, 4);
                aa(c, 4, 4, 8.2f, 8.2f, 180, 90);
                ll(c, 4, 6.2f, 4, 17.8f);
                aa(c, 4, 15.8f, 8.2f, 20, 90, 90);
                ll(c, 6.2f, 20, 10.5f, 20);
                ll(c, 10, 12, 20, 12);
                ll(c, 16.2f, 8.2f, 20, 12);
                ll(c, 20, 12, 16.2f, 15.8f);
                return;
            case IconView.FRIENDS:
                paint.setStyle(Paint.Style.STROKE);
                cc(c, 9, 8.6f, 3.1f);
                aa(c, 3.4f, 14.4f, 14.6f, 25.2f, 180, 180);
                aa(c, 12.1f, 5.9f, 18.3f, 13.1f, -90, 180);
                aa(c, 13.2f, 14.8f, 20.8f, 24.8f, 270, 90);
                return;
        }
    }

    /** 圆角三角形：按半径沿三条边倒圆角，不依赖 HWUI 对 CornerPathEffect 的支持。 */
    private void roundedTriangle(Canvas c, float s) {
        float r = 1.6f * s;
        float[][] p = {{8.5f * s, 5.0f * s}, {19.0f * s, 12.0f * s}, {8.5f * s, 19.0f * s}};
        Path path = new Path();
        for (int i = 0; i < 3; i++) {
            float[] prev = p[(i + 2) % 3], cur = p[i], next = p[(i + 1) % 3];
            float d1 = (float) Math.hypot(cur[0] - prev[0], cur[1] - prev[1]);
            float d2 = (float) Math.hypot(next[0] - cur[0], next[1] - cur[1]);
            float ax = cur[0] - (cur[0] - prev[0]) / d1 * r;
            float ay = cur[1] - (cur[1] - prev[1]) / d1 * r;
            float bx = cur[0] + (next[0] - cur[0]) / d2 * r;
            float by = cur[1] + (next[1] - cur[1]) / d2 * r;
            if (i == 0) path.moveTo(ax, ay); else path.lineTo(ax, ay);
            path.quadTo(cur[0], cur[1], bx, by);
        }
        path.close();
        c.drawPath(path, paint);
    }

    private static float[] optical(int type) {
        switch (type) {
            case IconView.BACK: return new float[]{0.6f, 0};
            case IconView.CHEVRON_RIGHT: return new float[]{-0.6f, 0};
            case IconView.EPISODES: return new float[]{-0.6f, 0};
            case IconView.REFRESH: return new float[]{0.35f, 0.4f};
            case IconView.SPEED: return new float[]{0, 1.1f};
            case IconView.CHECK: return new float[]{0, -0.4f};
            case IconView.USER: return new float[]{0, -0.3f};
            default: return new float[]{0, 0};
        }
    }

    @Override public int getIntrinsicWidth() {
        int w = getBounds().width();
        return w > 0 ? w : -1;
    }

    @Override public int getIntrinsicHeight() {
        int h = getBounds().height();
        return h > 0 ? h : -1;
    }

    @Override public void setAlpha(int alpha) { color = (color & 0x00ffffff) | (alpha << 24); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        bitmapPaint.setColorFilter(filter);
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
