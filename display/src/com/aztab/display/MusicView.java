package com.aztab.display;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import com.aztab.proto.Proto;

/** Now-playing card: art, title/artist, progress, prev/play/next. Adapts to a tall panel or a wide bar. */
final class MusicView extends View {
    interface Control { void media(int cmd, long arg); }

    private final float d;
    private final Control control;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private String title = "", artist = "", app = "";
    private long duration;
    private boolean playing;
    private long posAt, posClock;
    private float speed = 1f;
    private Bitmap art;

    private final RectF rArt = new RectF(), rPrev = new RectF(), rPlay = new RectF(), rNext = new RectF(), rBar = new RectF();
    private float textX, textY, textW;
    private boolean tall, centered;
    private int pressed; // 0 none, 1 prev, 2 play, 3 next

    MusicView(Context c, Control control) {
        super(c);
        this.control = control;
        d = c.getResources().getDisplayMetrics().density;
    }

    void setMeta(String title, String artist, String album, String app, long duration) {
        this.title = title; this.artist = artist; this.app = app; this.duration = duration;
        invalidate();
    }

    void setState(boolean playing, long pos, float speed) {
        this.playing = playing; this.posAt = pos; this.posClock = SystemClock.elapsedRealtime(); this.speed = speed;
        invalidate();
    }

    void setArt(Bitmap b) { art = b; invalidate(); }

    private long position() {
        long pos = posAt;
        if (playing) pos += (long) ((SystemClock.elapsedRealtime() - posClock) * speed);
        if (duration > 0) pos = Math.min(pos, duration);
        return pos;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { layoutParts(w, h); }

    private void layoutParts(int w, int h) {
        float pad = 16 * d;
        tall = h > w * 0.9f;
        if (tall) {
            float artSize = Math.min(w - 2 * pad, h * 0.42f);
            rArt.set((w - artSize) / 2, pad * 1.5f, (w + artSize) / 2, pad * 1.5f + artSize);
            textX = pad; textW = w - 2 * pad; textY = rArt.bottom + pad * 2f;
            centered = true;
            float barY = textY + 64 * d;
            rBar.set(pad, barY, w - pad, barY + 4 * d);
            float btn = Math.min(84 * d, (w - 2 * pad) / 3.6f);
            float by = Math.min(h - pad - btn, rBar.bottom + 40 * d);
            float cx = w / 2f;
            rPlay.set(cx - btn / 2, by, cx + btn / 2, by + btn);
            rPrev.set(rPlay.left - btn * 1.2f, by, rPlay.left - btn * 0.2f, by + btn);
            rNext.set(rPlay.right + btn * 0.2f, by, rPlay.right + btn * 1.2f, by + btn);
        } else {
            float artSize = Math.min(h - 2 * pad, w * 0.22f);
            rArt.set(pad, (h - artSize) / 2, pad + artSize, (h + artSize) / 2);
            // keep at least ~45% of the width after the art for text
            float btn = Math.min(Math.min(h * 0.5f, 64 * d), (w - rArt.right - pad) * 0.55f / 3.45f);
            float by = (h - btn) / 2 - 6 * d;
            rNext.set(w - pad - btn, by, w - pad, by + btn);
            rPlay.set(rNext.left - btn * 1.15f, by, rNext.left - btn * 0.15f, by + btn);
            rPrev.set(rPlay.left - btn * 1.15f, by, rPlay.left - btn * 0.15f, by + btn);
            textX = rArt.right + pad; textW = rPrev.left - pad - textX; textY = pad + 22 * d;
            centered = false;
            rBar.set(textX, h - pad - 4 * d, w - pad, h - pad);
        }
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(0xFF16171B);
        // art
        p.setStyle(Paint.Style.FILL);
        float rad = 12 * d;
        if (art != null) {
            BitmapShader sh = new BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            float s = Math.max(rArt.width() / art.getWidth(), rArt.height() / art.getHeight());
            m.setScale(s, s);
            m.postTranslate(rArt.centerX() - art.getWidth() * s / 2, rArt.centerY() - art.getHeight() * s / 2);
            sh.setLocalMatrix(m);
            p.setShader(sh);
            c.drawRoundRect(rArt, rad, rad, p);
            p.setShader(null);
        } else {
            p.setColor(0xFF2A2C31);
            c.drawRoundRect(rArt, rad, rad, p);
            p.setColor(0xFF55585F);
            tp.setColor(0xFF55585F);
            tp.setTextSize(rArt.height() * 0.4f);
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText("♪", rArt.centerX(), rArt.centerY() + rArt.height() * 0.14f, tp);
        }
        // text
        tp.setTextAlign(centered ? Paint.Align.CENTER : Paint.Align.LEFT);
        float tx = centered ? textX + textW / 2 : textX;
        float big = tall ? 22 * d : 19 * d;
        tp.setTextSize(big);
        tp.setColor(0xFFF2F2F4);
        tp.setFakeBoldText(true);
        String t = title.isEmpty() ? "Nothing playing" : title;
        c.drawText(TextUtils.ellipsize(t, tp, textW, TextUtils.TruncateAt.END).toString(), tx, textY, tp);
        tp.setFakeBoldText(false);
        tp.setTextSize(big * 0.78f);
        tp.setColor(0xFFA9ACB3);
        String sub = artist.isEmpty() ? app : (app.isEmpty() ? artist : artist);
        c.drawText(TextUtils.ellipsize(sub, tp, textW, TextUtils.TruncateAt.END).toString(), tx, textY + big * 1.35f, tp);
        if (tall && !app.isEmpty()) {
            tp.setTextSize(big * 0.6f);
            tp.setColor(0xFF6E7179);
            c.drawText(app, tx, textY + big * 2.4f, tp);
        }
        // progress
        p.setColor(0xFF34363C);
        c.drawRoundRect(rBar, 2 * d, 2 * d, p);
        long pos = position();
        if (duration > 0) {
            float f = Math.max(0, Math.min(1, pos / (float) duration));
            p.setColor(0xFFFF2D55);
            c.drawRoundRect(new RectF(rBar.left, rBar.top, rBar.left + rBar.width() * f, rBar.bottom), 2 * d, 2 * d, p);
            tp.setTextSize(12 * d);
            tp.setColor(0xFF8A8D94);
            if (tall) {
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText(fmt(pos), rBar.left, rBar.bottom + 18 * d, tp);
                tp.setTextAlign(Paint.Align.RIGHT);
                c.drawText(fmt(duration), rBar.right, rBar.bottom + 18 * d, tp);
            } else {
                tp.setTextAlign(Paint.Align.LEFT);
                c.drawText(fmt(pos) + " / " + fmt(duration), textX, rBar.top - 8 * d, tp);
            }
        }
        // buttons
        drawBtn(c, rPrev, 1);
        drawBtn(c, rPlay, 2);
        drawBtn(c, rNext, 3);
        if (playing) postInvalidateDelayed(500);
    }

    private static String fmt(long ms) {
        long s = ms / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    private void drawBtn(Canvas c, RectF r, int which) {
        float cx = r.centerX(), cy = r.centerY(), s = r.width() * 0.22f;
        p.setStyle(Paint.Style.FILL);
        if (which == 2) {
            p.setColor(pressed == 2 ? 0xFFCCCCCC : 0xFFF2F2F4);
            c.drawCircle(cx, cy, r.width() / 2, p);
            p.setColor(0xFF16171B);
        } else {
            if (pressed == which) { p.setColor(0xFF2C2E33); c.drawCircle(cx, cy, r.width() / 2, p); }
            p.setColor(0xFFF2F2F4);
        }
        path.reset();
        if (which == 2) {
            if (playing) {
                c.drawRect(cx - s * 0.75f, cy - s, cx - s * 0.25f, cy + s, p);
                c.drawRect(cx + s * 0.25f, cy - s, cx + s * 0.75f, cy + s, p);
            } else {
                path.moveTo(cx - s * 0.6f, cy - s); path.lineTo(cx + s, cy); path.lineTo(cx - s * 0.6f, cy + s); path.close();
                c.drawPath(path, p);
            }
        } else {
            float dir = which == 3 ? 1 : -1;
            path.moveTo(cx - dir * s, cy - s); path.lineTo(cx + dir * s * 0.5f, cy); path.lineTo(cx - dir * s, cy + s); path.close();
            c.drawPath(path, p);
            c.drawRect(Math.min(cx + dir * s * 0.5f, cx + dir * s * 0.85f), cy - s, Math.max(cx + dir * s * 0.5f, cx + dir * s * 0.85f), cy + s, p);
        }
    }

    private int hit(float x, float y) {
        float slop = 10 * d;
        if (grow(rPrev, slop).contains(x, y)) return 1;
        if (grow(rPlay, slop).contains(x, y)) return 2;
        if (grow(rNext, slop).contains(x, y)) return 3;
        return 0;
    }

    private static RectF grow(RectF r, float s) { return new RectF(r.left - s, r.top - s, r.right + s, r.bottom + s); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = hit(e.getX(), e.getY());
                invalidate();
                return true;
            case MotionEvent.ACTION_UP: {
                int h = hit(e.getX(), e.getY());
                if (h != 0 && h == pressed) {
                    control.media(h == 1 ? Proto.CMD_PREV : h == 2 ? Proto.CMD_PLAYPAUSE : Proto.CMD_NEXT, 0);
                    if (h == 2) { playing = !playing; posAt = position(); posClock = SystemClock.elapsedRealtime(); }
                } else if (pressed == 0 && duration > 0 && grow(rBar, 18 * d).contains(e.getX(), e.getY())) {
                    long to = (long) (duration * Math.max(0, Math.min(1, (e.getX() - rBar.left) / rBar.width())));
                    control.media(Proto.CMD_SEEK, to);
                    setState(playing, to, speed);
                }
                pressed = 0;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = 0;
                invalidate();
                return true;
        }
        return true;
    }
}
