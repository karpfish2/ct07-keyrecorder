package io.github.keyrec;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.util.DisplayMetrics;
import android.view.View;

/**
 * Весь экран — один View: экран записи, список записей, плеер, выдвижная панель, всплывашка и бар
 * софт-клавиш. Состояние и подписи задаёт активити, здесь только отрисовка.
 */
final class RecorderView extends View {
    static final int MAIN = 0, LIST = 1, PLAYER = 2;
    static final int IDLE = 0, REC = 1, PAUSED = 2, DONE = 3;

    /** Выдвижная панель-список. */
    static final class Sheet {
        String title;
        String[] main = new String[0], value;
        boolean[] adjust;
        int[] ids;
        int sel, top, kind;
        boolean info; // только просмотр: без подсветки строки

        int size() {
            return main.length;
        }
    }

    ThemeColors t;
    Store st;
    int screen;
    String title = "Диктофон";
    String softLeft = "", softCenter = "", softRight = "";
    Sheet sheet;

    // экран записи
    int recState;
    long recMs;
    byte[] wave;
    int waveN;
    String status = "", hint = "", chip = "";
    boolean blink;

    // список
    int sel;
    private int listTop;
    String empty = "Пока нет записей";

    // плеер
    Store.Rec rec;
    long pos, dur, scrub = -1;
    boolean playing;
    String playerInfo = "";

    private final float d, baseSp;
    private float sp, fontScale = 1f;
    private String snack;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface light = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final RectF r = new RectF();
    private final Path path = new Path();

    private final Runnable hideSnack = new Runnable() {
        @Override
        public void run() {
            snack = null;
            invalidate();
        }
    };

    RecorderView(Context c) {
        super(c);
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        d = dm.density;
        baseSp = dm.scaledDensity;
        sp = baseSp;
    }

    void setFontScale(float s) {
        fontScale = s;
        sp = baseSp * s;
        invalidate();
    }

    void showSnack(String s) {
        snack = s;
        removeCallbacks(hideSnack);
        postDelayed(hideSnack, 2500);
        invalidate();
    }

    /** Сколько строк списка видно (для постраничной прокрутки). */
    int pageRows() {
        return Math.max(1, (int) ((getHeight() - softH() - headH()) / rowH()));
    }

    private float softH() {
        return Math.max(28 * d, 15 * sp * 1.9f);
    }

    private float headH() {
        return Math.max(34 * d, 17 * sp * 2.1f);
    }

    private float rowH() {
        return (16 + 13) * sp * 1.4f + 10 * d;
    }

    private float mid(float cy) {
        return cy - (text.ascent() + text.descent()) / 2;
    }

    private void set(Typeface tf, float size, int color) {
        text.setTypeface(tf);
        text.setTextSize(size);
        text.setColor(color);
    }

    private void center(Canvas c, String s, float cx, float base) {
        c.drawText(s, cx - text.measureText(s) / 2, base, text);
    }

    private String fit(String s, float maxW) {
        if (text.measureText(s) <= maxW) return s;
        while (s.length() > 1 && text.measureText(s + "…") > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    // ---------------- отрисовка ----------------

    @Override
    protected void onDraw(Canvas c) {
        if (t == null) return;
        int w = getWidth(), h = getHeight();
        c.drawColor(t.surface);
        float bottom = h - softH();
        switch (screen) {
            case MAIN: drawMain(c, w, bottom); break;
            case LIST: drawList(c, w, bottom); break;
            case PLAYER: drawPlayer(c, w, bottom); break;
        }
        if (sheet != null) {
            fill.setColor(t.scrim);
            c.drawRect(0, 0, w, h, fill);
            drawSheet(c, w, h);
        }
        drawSoftBar(c, w, h);
        if (snack != null) drawSnack(c, w, h);
    }

    private void drawHeader(Canvas c, int w, String head, String right) {
        float hh = headH();
        float base = mid(hh / 2);
        float rightW = 0;
        if (right != null && !right.isEmpty()) {
            set(medium, 12 * sp, t.onSecondaryContainer);
            float tw = text.measureText(right);
            float ch = 12 * sp * 2f;
            r.set(w - 12 * d - tw - 20 * d, hh / 2 - ch / 2, w - 12 * d, hh / 2 + ch / 2);
            fill.setColor(t.secondaryContainer);
            c.drawRoundRect(r, ch / 2, ch / 2, fill);
            c.drawText(right, r.left + 10 * d, mid(hh / 2), text);
            rightW = r.width() + 8 * d;
        }
        set(medium, 17 * sp, t.onSurface);
        c.drawText(fit(head, w - 24 * d - rightW), 12 * d, base, text);
    }

    private void drawMain(Canvas c, int w, float bottom) {
        drawHeader(c, w, title, chip);
        float top = headH(), avail = bottom - top;
        float cx = w / 2f;

        // таймер
        set(light, 46 * sp, recState == PAUSED && blink ? ThemeColors.withAlpha(t.onSurface, 0x60) : t.onSurface);
        center(c, Store.time(recMs), cx, top + avail * 0.24f + 16 * sp);

        // строка состояния
        float sy = top + avail * 0.24f + 16 * sp + 22 * sp;
        set(recState == REC ? medium : regular, 14 * sp, recState == REC ? t.error : t.onSurfaceVariant);
        String s = fit(status, w - 40 * d);
        float tw = text.measureText(s);
        if (recState == REC) {
            float dotR = 4 * d;
            float x0 = cx - (tw + dotR * 2 + 6 * d) / 2;
            if (!blink) {
                fill.setColor(t.error);
                c.drawCircle(x0 + dotR, sy - 5 * sp, dotR, fill);
            }
            c.drawText(s, x0 + dotR * 2 + 6 * d, sy, text);
        } else {
            c.drawText(s, cx - tw / 2, sy, text);
        }

        // уровень
        float wy = top + avail * 0.55f, wh = Math.min(64 * d, avail * 0.2f);
        drawWave(c, w, wy, wh);

        // большая кнопка
        float by = top + avail * 0.82f, br = Math.min(28 * d * Math.min(fontScale, 1.1f), avail * 0.12f);
        switch (recState) {
            case REC:
                fill.setColor(t.error);
                c.drawCircle(cx, by, br, fill);
                fill.setColor(t.dark ? 0xFF601410 : 0xFFFFFFFF);
                pause(c, cx, by, br * 0.42f);
                break;
            case PAUSED:
                fill.setColor(t.primaryContainer);
                c.drawCircle(cx, by, br, fill);
                fill.setColor(t.error);
                c.drawCircle(cx, by, br * 0.38f, fill);
                break;
            case DONE:
                fill.setColor(t.primary);
                c.drawCircle(cx, by, br, fill);
                stroke.setColor(t.onPrimary);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(3 * d);
                stroke.setStrokeCap(Paint.Cap.ROUND);
                stroke.setStrokeJoin(Paint.Join.ROUND);
                path.reset();
                path.moveTo(cx - br * 0.38f, by + br * 0.02f);
                path.lineTo(cx - br * 0.1f, by + br * 0.3f);
                path.lineTo(cx + br * 0.4f, by - br * 0.25f);
                c.drawPath(path, stroke);
                break;
            default:
                fill.setColor(t.primaryContainer);
                c.drawCircle(cx, by, br, fill);
                fill.setColor(t.error);
                c.drawCircle(cx, by, br * 0.38f, fill);
        }

        // подсказка
        if (hint != null && !hint.isEmpty()) {
            set(regular, 13 * sp, t.onSurfaceVariant);
            center(c, fit(hint, w - 24 * d), cx, bottom - 8 * d);
        }
    }

    private void drawWave(Canvas c, int w, float cy, float hgt) {
        float step = Math.max(3, Math.round(4 * d)), bar = Math.max(2, step - Math.max(1, Math.round(d)));
        float margin = 16 * d;
        int n = (int) ((w - 2 * margin) / step);
        float x0 = (w - n * step) / 2f;
        boolean live = recState == REC;
        int have = wave == null ? 0 : Math.min(waveN, Math.min(n, wave.length));
        // старые слева, свежие справа; пустое место — точки
        for (int k = 0; k < n; k++) {
            int age = n - 1 - k; // 0 — самый свежий
            float x = x0 + k * step;
            float v;
            if (age < have) {
                int idx = ((waveN - 1 - age) % wave.length + wave.length) % wave.length;
                v = wave[idx] / 100f;
                fill.setColor(live ? (age == 0 ? t.error : t.primary) : ThemeColors.withAlpha(t.onSurfaceVariant, 0x90));
            } else {
                v = 0;
                fill.setColor(t.outlineVariant);
            }
            float bh = Math.max(bar, v * hgt);
            r.set(x, cy - bh / 2, x + bar, cy + bh / 2);
            c.drawRoundRect(r, bar / 2, bar / 2, fill);
        }
    }

    private void pause(Canvas c, float cx, float cy, float s) {
        float bw = s * 0.62f;
        r.set(cx - s * 0.85f, cy - s, cx - s * 0.85f + bw, cy + s);
        c.drawRoundRect(r, bw / 3, bw / 3, fill);
        r.set(cx + s * 0.85f - bw, cy - s, cx + s * 0.85f, cy + s);
        c.drawRoundRect(r, bw / 3, bw / 3, fill);
    }

    private void play(Canvas c, float cx, float cy, float s) {
        path.reset();
        path.moveTo(cx - s * 0.7f, cy - s);
        path.lineTo(cx + s, cy);
        path.lineTo(cx - s * 0.7f, cy + s);
        path.close();
        c.drawPath(path, fill);
    }

    private void drawList(Canvas c, int w, float bottom) {
        int n = st == null ? 0 : st.recs.size();
        drawHeader(c, w, "Записи", n > 0 ? (sel + 1) + "/" + n : null);
        float top = headH();
        if (n == 0) {
            set(regular, 15 * sp, t.onSurfaceVariant);
            center(c, empty, w / 2f, mid(top + (bottom - top) * 0.4f));
            return;
        }
        float rh = rowH();
        int vis = Math.max(1, (int) ((bottom - top) / rh));
        if (sel < listTop) listTop = sel;
        if (sel >= listTop + vis) listTop = sel - vis + 1;
        if (listTop > Math.max(0, n - vis)) listTop = Math.max(0, n - vis);
        float y = top;
        for (int k = listTop; k < Math.min(n, listTop + vis); k++, y += rh) {
            Store.Rec it = st.recs.get(k);
            boolean on = k == sel;
            if (on) {
                fill.setColor(t.primaryContainer);
                r.set(6 * d, y + 2 * d, w - 6 * d, y + rh - 2 * d);
                c.drawRoundRect(r, 16 * d, 16 * d, fill);
            }
            float left = 16 * d, right = w - 16 * d;
            set(on ? medium : regular, 16 * sp, on ? t.onPrimaryContainer : t.onSurface);
            float b1 = y + 5 * d + 16 * sp * 1.1f;
            c.drawText(fit(it.name, right - left), left, b1, text);
            set(regular, 13 * sp, on ? t.onPrimaryContainer : t.onSurfaceVariant);
            String sub = (it.dur >= 0 ? Store.time(it.dur) : "…") + "  ·  " + Store.size(it.size) + "  ·  " + Store.date(it.time);
            c.drawText(fit(sub, right - left), left, b1 + 13 * sp * 1.45f, text);
        }
        // полоса прокрутки
        if (n > vis) {
            float trackH = bottom - top - 8 * d;
            float th = Math.max(12 * d, trackH * vis / n);
            float ty = top + 4 * d + (trackH - th) * listTop / Math.max(1, n - vis);
            fill.setColor(t.outlineVariant);
            r.set(w - 4 * d, ty, w - 2 * d, ty + th);
            c.drawRoundRect(r, d, d, fill);
        }
    }

    private void drawPlayer(Canvas c, int w, float bottom) {
        if (rec == null) return;
        drawHeader(c, w, rec.name, null);
        float top = headH(), avail = bottom - top, cx = w / 2f;
        long shown = scrub >= 0 ? scrub : pos;

        set(light, 40 * sp, t.onSurface);
        center(c, Store.time(shown), cx, top + avail * 0.22f + 14 * sp);
        set(regular, 14 * sp, t.onSurfaceVariant);
        center(c, "из " + Store.time(dur), cx, top + avail * 0.22f + 14 * sp + 22 * sp);

        // прогресс
        float py = top + avail * 0.52f, x0 = 20 * d, x1 = w - 20 * d;
        float frac = dur > 0 ? Math.max(0, Math.min(1, shown / (float) dur)) : 0;
        float tr = 3 * d;
        fill.setColor(t.surfaceContainerHighest);
        r.set(x0, py - tr, x1, py + tr);
        c.drawRoundRect(r, tr, tr, fill);
        fill.setColor(t.primary);
        r.set(x0, py - tr, x0 + (x1 - x0) * frac, py + tr);
        c.drawRoundRect(r, tr, tr, fill);
        c.drawCircle(x0 + (x1 - x0) * frac, py, scrub >= 0 ? 8 * d : 6 * d, fill);

        // кнопка
        float by = top + avail * 0.76f, br = Math.min(28 * d * Math.min(fontScale, 1.1f), avail * 0.12f);
        fill.setColor(t.primary);
        c.drawCircle(cx, by, br, fill);
        fill.setColor(t.onPrimary);
        if (playing) pause(c, cx, by, br * 0.42f);
        else play(c, cx + br * 0.06f, by, br * 0.42f);

        set(regular, 13 * sp, t.onSurfaceVariant);
        center(c, fit(playerInfo, w - 24 * d), cx, bottom - 8 * d);
    }

    // ---------------- бар софт-клавиш, панель, всплывашка ----------------

    private void drawSoftBar(Canvas c, int w, int h) {
        float softH = softH(), top = h - softH;
        fill.setColor(sheet != null ? t.surfaceContainerHigh : t.surfaceContainer);
        c.drawRect(0, top, w, h, fill);
        String left = softLeft, center = softCenter, right = softRight;
        if (sheet != null) {
            left = "";
            center = sheet.info ? "OK" : sheet.size() > 0 ? "Выбрать" : "";
            right = "Назад";
        }
        set(medium, 15 * sp, t.onSurface);
        float base = mid(top + softH / 2);
        c.drawText(left, 10 * d, base, text);
        c.drawText(right, w - 10 * d - text.measureText(right), base, text);
        text.setColor(t.primary);
        c.drawText(center, (w - text.measureText(center)) / 2, base, text);
    }

    private void drawSheet(Canvas c, int w, int h) {
        Sheet s = sheet;
        float rowH = 34 * sp / baseSp * d;
        float titleH = 40 * d * fontScale;
        float bottom = h - softH();
        float maxList = h * 0.82f - softH() - titleH;
        int visible = Math.max(1, (int) (maxList / rowH));
        int rows = Math.min(visible, Math.max(1, s.size()));
        if (s.sel < s.top) s.top = s.sel;
        if (s.sel >= s.top + visible) s.top = s.sel - visible + 1;
        float top = bottom - titleH - rows * rowH - 8 * d;
        float rad = 24 * d;

        fill.setColor(t.surfaceContainerHigh);
        r.set(0, top, w, bottom + rad);
        c.drawRoundRect(r, rad, rad, fill);

        set(medium, 17 * sp, t.onSurface);
        float tb = mid(top + titleH / 2) + 2 * d;
        String pos = s.size() > visible ? (s.sel + 1) + "/" + s.size() : null;
        float posW = 0;
        if (pos != null) {
            set(regular, 13 * sp, t.onSurfaceVariant);
            posW = text.measureText(pos) + 8 * d;
            c.drawText(pos, w - 20 * d - text.measureText(pos), tb, text);
            set(medium, 17 * sp, t.onSurface);
        }
        c.drawText(fit(s.title, w - 40 * d - posW), 20 * d, tb, text);
        float y = top + titleH;
        for (int k = s.top; k < Math.min(s.size(), s.top + visible); k++, y += rowH) {
            boolean sel = k == s.sel && !s.info;
            if (sel) {
                fill.setColor(t.primaryContainer);
                r.set(8 * d, y + 2 * d, w - 8 * d, y + rowH - 2 * d);
                c.drawRoundRect(r, (rowH - 4 * d) / 2, (rowH - 4 * d) / 2, fill);
            }
            float left = 20 * d, right = w - 20 * d;
            String val = s.value != null ? s.value[k] : null;
            if (val != null) {
                if (sel && s.adjust != null && s.adjust[k]) val = "‹ " + val + " ›";
                set(regular, 15 * sp, sel ? t.onPrimaryContainer : t.onSurfaceVariant);
                val = fit(val, (right - left) * 0.62f);
                float vw = text.measureText(val);
                c.drawText(val, right - vw, mid(y + rowH / 2), text);
                right -= vw + 8 * d;
            }
            set(sel ? medium : regular, 16 * sp, sel ? t.onPrimaryContainer : t.onSurface);
            c.drawText(fit(s.main[k], right - left), left, mid(y + rowH / 2), text);
        }
    }

    private void drawSnack(Canvas c, int w, int h) {
        set(regular, 14 * sp, t.surface);
        String s = fit(snack, w - 48 * d);
        float tw = text.measureText(s);
        float ch = 14 * sp * 2.2f;
        float bottom = h - softH() - 8 * d;
        r.set((w - tw) / 2 - 16 * d, bottom - ch, (w + tw) / 2 + 16 * d, bottom);
        fill.setColor(t.onSurface);
        c.drawRoundRect(r, ch / 2, ch / 2, fill);
        c.drawText(s, (w - tw) / 2, mid(r.centerY()), text);
    }
}
