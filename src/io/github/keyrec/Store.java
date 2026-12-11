package io.github.keyrec;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaMetadataRetriever;
import android.os.Environment;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Настройки и список записей в /sdcard/Recordings. */
final class Store {
    static final float[] FONT = {0.88f, 1f, 1.12f, 1.25f, 1.3f};
    static final String[] QUALITY = {"Эконом", "Стандарт", "Высокое"};
    static final int[] RATE = {16000, 44100, 44100};
    static final int[] BITRATE = {32000, 64000, 128000};
    private static final String[] EXT = {".aac", ".m4a", ".amr", ".3gp", ".3gpp", ".mp3", ".wav", ".ogg"};

    static final class Rec {
        File file;
        String name;
        long size, time, dur = -1;
    }

    int seed, font, quality;
    boolean dark;
    final List<Rec> recs = new ArrayList<>();

    private final SharedPreferences p, durs;

    Store(Context c) {
        p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        durs = c.getSharedPreferences("durations", Context.MODE_PRIVATE);
        seed = Math.max(0, Math.min(ThemeColors.SEEDS.length - 1, p.getInt("seed", ThemeColors.defaultSeed(c, 0))));
        dark = p.getBoolean("dark", true);
        font = Math.max(0, Math.min(FONT.length - 1, p.getInt("font", 1)));
        quality = Math.max(0, Math.min(QUALITY.length - 1, p.getInt("quality", 1)));
    }

    void save() {
        p.edit().putInt("seed", seed).putBoolean("dark", dark).putInt("font", font)
                .putInt("quality", quality).apply();
    }

    static File dir() {
        return new File(Environment.getExternalStorageDirectory(), "Recordings");
    }

    /** «Запись 2026-11-30 17-05.aac»; при совпадении — с секундами, затем с номером. */
    static File newFile(String ext) {
        File d = dir();
        d.mkdirs();
        Date now = new Date();
        String base = "Запись " + new SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(now);
        File f = new File(d, base + ext);
        if (!f.exists()) return f;
        base = "Запись " + new SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(now);
        f = new File(d, base + ext);
        for (int k = 2; f.exists(); k++) f = new File(d, base + " (" + k + ")" + ext);
        return f;
    }

    static boolean isAudio(String n) {
        String l = n.toLowerCase(Locale.US);
        for (String e : EXT) if (l.endsWith(e)) return true;
        return false;
    }

    static String mime(File f) {
        String l = f.getName().toLowerCase(Locale.US);
        if (l.endsWith(".aac")) return "audio/aac";
        if (l.endsWith(".amr")) return "audio/amr";
        if (l.endsWith(".3gp") || l.endsWith(".3gpp")) return "audio/3gpp";
        if (l.endsWith(".m4a")) return "audio/mp4";
        if (l.endsWith(".mp3")) return "audio/mpeg";
        if (l.endsWith(".wav")) return "audio/x-wav";
        if (l.endsWith(".ogg")) return "audio/ogg";
        return "audio/*";
    }

    /** Перечитать каталог (быстро: только имена/размеры, длительности — из кеша).
     *  skip — файл текущей записи: он ещё пишется и в список попадать не должен. */
    void scan(File skip) {
        recs.clear();
        File[] files = dir().listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile() || !isAudio(f.getName())) continue;
            if (skip != null && f.getAbsolutePath().equals(skip.getAbsolutePath())) continue;
            Rec r = new Rec();
            r.file = f;
            String n = f.getName();
            r.name = n.substring(0, n.lastIndexOf('.'));
            r.size = f.length();
            r.time = f.lastModified();
            r.dur = durs.getLong(key(f, r.size), -1);
            recs.add(r);
        }
        Collections.sort(recs, new Comparator<Rec>() {
            @Override
            public int compare(Rec a, Rec b) {
                return Long.compare(b.time, a.time);
            }
        });
    }

    private static String key(File f, long size) {
        return f.getName() + "|" + size;
    }

    void putDuration(File f, long ms) {
        durs.edit().putLong(key(f, f.length()), ms).apply();
    }

    /** Длительность из файла (медленно, вызывать не в UI-потоке) с записью в кеш. */
    long measure(Rec r) {
        long ms = 0;
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(r.file.getPath());
            String v = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (v != null) ms = Long.parseLong(v);
        } catch (Exception ignored) {
        } finally {
            try { m.release(); } catch (Exception ignored) { }
        }
        durs.edit().putLong(key(r.file, r.size), ms).apply();
        return ms;
    }

    void forget(File f) {
        durs.edit().remove(key(f, f.length())).apply();
    }

    // ---------------- форматирование ----------------

    static String time(long ms) {
        long s = Math.max(0, ms) / 1000;
        long h = s / 3600, m = s / 60 % 60;
        s %= 60;
        if (h > 0) return h + ":" + two(m) + ":" + two(s);
        return m + ":" + two(s);
    }

    private static String two(long v) {
        return v < 10 ? "0" + v : String.valueOf(v);
    }

    static String size(long b) {
        if (b < 1024 * 1024) return Math.max(1, b / 1024) + " КБ";
        long t = b * 10 / (1024 * 1024);
        return (t / 10) + "," + (t % 10) + " МБ";
    }

    static String date(long t) {
        return new SimpleDateFormat("d MMM, HH:mm", new Locale("ru")).format(new Date(t));
    }

    /** Сколько ещё можно записать в текущем качестве. */
    String freeTime() {
        long free = dir().exists() ? dir().getUsableSpace() : Environment.getExternalStorageDirectory().getUsableSpace();
        long min = (free - 2L * 1024 * 1024) / (BITRATE[quality] / 8 * 60L);
        if (min <= 0) return "нет места";
        if (min < 60) return min + " мин";
        long h = min / 60;
        return h > 99 ? h + " ч" : h + " ч " + (min % 60) + " мин";
    }
}
