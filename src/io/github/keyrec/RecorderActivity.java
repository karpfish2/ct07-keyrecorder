package io.github.keyrec;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Диктофон для кнопочного CT07.
 * Запись: OK — старт/пауза, зелёная или левая софт — сохранить, правая — свернуть (запись идёт дальше).
 * ↓ — список записей; в нём OK — слушать, левая — меню. Плеер: OK — пауза, ←/→ — перемотка,
 * 4/6 — ±30 с, ↑/↓ — громкость, левая — скорость.
 */
public final class RecorderActivity extends Activity implements RecordService.Callback {
    private static final float[] SPEED = {1f, 1.25f, 1.5f, 2f, 0.75f};
    private static final int SHEET_MENU = 1, SHEET_CONFIRM = 2, SHEET_INFO = 3;
    private static final int M_LIST = 0, M_PLAY = 1, M_DELETE = 2, M_SHARE = 3, M_INFO = 4,
            M_QUALITY = 5, M_COLOR = 6, M_THEME = 7, M_FONT = 8, M_EXIT = 9;

    private RecorderView view;
    private Store st;
    private AudioManager audio;
    private final Handler h = new Handler();
    private HandlerThread loader;
    private Handler loaderH;
    private int downCode = -1;
    private boolean okMain, starting, saving, resumed;

    private MediaPlayer mp;
    private boolean prepared;
    private int speed;

    private final ContentObserver mouseObserver = new ContentObserver(new Handler()) {
        @Override
        public void onChange(boolean self) {
            MouseMode.removeSelf(RecorderActivity.this);
        }
    };

    private boolean ticking;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            ticking = false;
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        MouseMode.removeSelf(this);
        super.onCreate(b);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        st = new Store(this);
        view = new RecorderView(this);
        view.setFocusable(false); // все клавиши приходят в onKeyDown активити
        view.st = st;
        view.setFontScale(Store.FONT[st.font]);
        setContentView(view);
        loader = new HandlerThread("durations");
        loader.start();
        loaderH = new Handler(loader.getLooper());
        applyTheme();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (RecordService.current() != null && view.screen != RecorderView.MAIN) { // из уведомления
            closePlayer();
            view.sheet = null;
            view.screen = RecorderView.MAIN;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        MouseMode.removeSelf(this);
        getContentResolver().registerContentObserver(MouseMode.URI, false, mouseObserver);
        RecordService.callback = this;
        rescan();
        kick();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        getContentResolver().unregisterContentObserver(mouseObserver);
        h.removeCallbacks(tick);
        ticking = false;
        if (mp != null && view.playing) {
            mp.pause();
            view.playing = false;
        }
    }

    @Override
    protected void onDestroy() {
        if (RecordService.callback == this) RecordService.callback = null;
        releasePlayer();
        loader.quit();
        super.onDestroy();
    }

    private void kick() {
        h.removeCallbacks(tick);
        ticking = false;
        refresh();
    }

    private void applyTheme() {
        ThemeColors t = ThemeColors.from(ThemeColors.SEEDS[st.seed], st.dark);
        view.t = t;
        Window w = getWindow();
        w.setStatusBarColor(t.surface);
        w.setNavigationBarColor(t.surface);
        w.getDecorView().setSystemUiVisibility(st.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        view.invalidate();
    }

    /** Перечитать каталог и досчитать неизвестные длительности в фоне. */
    private void rescan() {
        st.scan(activeFile());
        view.sel = Math.max(0, Math.min(view.sel, st.recs.size() - 1));
        final List<Store.Rec> todo = new ArrayList<>();
        for (Store.Rec r : st.recs) if (r.dur < 0) todo.add(r);
        if (todo.isEmpty()) return;
        loaderH.post(new Runnable() {
            @Override
            public void run() {
                for (final Store.Rec r : todo) {
                    final long ms = st.measure(r);
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            r.dur = ms;
                            view.invalidate();
                        }
                    });
                }
            }
        });
    }

    /** Подписи и состояние экрана из текущего положения дел. */
    private void refresh() {
        RecorderView v = view;
        AacRecorder r = RecordService.current();
        if (r != null && !r.isStopping()) starting = false;
        long now = SystemClock.uptimeMillis();
        switch (v.screen) {
            case RecorderView.MAIN:
                v.chip = Store.QUALITY[st.quality];
                if (r != null && !r.isStopping()) {
                    v.recState = r.paused ? RecorderView.PAUSED : RecorderView.REC;
                    v.recMs = r.elapsedMs;
                    v.wave = r.wave;
                    v.waveN = r.waveN;
                    v.blink = (now / 500) % 2 == 1;
                    v.status = r.paused ? (r.callPaused ? "Пауза: звонок" : "Пауза") : "Идёт запись";
                    v.hint = "Зелёная — сохранить  ·  ↓ записи";
                    v.softLeft = "Стоп";
                    v.softCenter = r.paused ? "Дальше" : "Пауза";
                    v.softRight = "Свернуть";
                } else if (starting || saving) {
                    v.recState = starting ? RecorderView.REC : RecorderView.IDLE;
                    v.status = starting ? "Запуск…" : "Сохранение…";
                    v.softLeft = v.softCenter = v.softRight = "";
                } else {
                    v.recState = RecorderView.IDLE;
                    v.recMs = 0;
                    v.wave = null;
                    v.waveN = 0;
                    v.blink = false;
                    v.status = "Можно записать ≈ " + st.freeTime();
                    v.hint = "↓  Записи (" + st.recs.size() + ")";
                    v.softLeft = "Меню";
                    v.softCenter = "Запись";
                    v.softRight = "Выход";
                }
                break;
            case RecorderView.LIST:
                v.softLeft = "Меню";
                v.softCenter = st.recs.isEmpty() ? "" : "Слушать";
                v.softRight = "Назад";
                break;
            case RecorderView.PLAYER:
                if (mp != null && prepared) {
                    v.pos = mp.getCurrentPosition();
                    if (!v.playing && v.pos >= v.dur - 300) v.pos = v.dur;
                }
                v.softLeft = speedName(SPEED[speed]);
                v.softCenter = v.playing ? "Пауза" : "Играть";
                v.softRight = "Назад";
                v.playerInfo = "Громкость " + audio.getStreamVolume(AudioManager.STREAM_MUSIC) + "/"
                        + audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + "  ·  ←→ перемотка";
                break;
        }
        v.invalidate();
        // перерисовка по таймеру: таймер записи / индикатор уровня / прогресс плеера
        long delay = 0;
        if (v.screen == RecorderView.MAIN && (starting || saving || r != null)) delay = 100;
        else if (v.screen == RecorderView.PLAYER && v.playing) delay = 250;
        if (delay > 0 && resumed && !ticking) {
            ticking = true;
            h.postDelayed(tick, delay);
        }
    }

    private static String speedName(float s) {
        String v = s == (int) s ? String.valueOf((int) s) : String.format(Locale.US, "%s", s).replace('.', ',');
        return v + "×";
    }

    // ---------------- запись ----------------

    @Override
    public void onRecordStateChanged(File saved, String error) {
        if (saved != null || error != null) {
            saving = false;
            starting = false;
            rescan();
            if (error != null) view.showSnack(error);
            else view.showSnack("Сохранено: " + saved.getName().replaceFirst("\\.[^.]+$", ""));
        }
        kick();
    }

    private void startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            return;
        }
        if (Store.dir().getParentFile().getUsableSpace() < 4L * 1024 * 1024) {
            view.showSnack("Недостаточно памяти");
            return;
        }
        releasePlayer();
        starting = true;
        RecordService.start(this, st.quality);
        kick();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        for (int g : res) {
            if (g != PackageManager.PERMISSION_GRANTED) {
                view.showSnack("Нет доступа к микрофону");
                return;
            }
        }
        startRecording();
    }

    private void stopRecording() {
        if (RecordService.current() == null) return;
        saving = true;
        RecordService.stop(this);
        kick();
    }

    private void togglePause() {
        AacRecorder r = RecordService.current();
        RecordService s = RecordService.get();
        if (r == null || s == null) return;
        s.setPaused(!r.paused);
        kick();
    }

    private boolean recording() {
        return RecordService.current() != null || starting;
    }

    /** Файл, который пишется прямо сейчас; null, если записи нет. */
    private static File activeFile() {
        AacRecorder r = RecordService.current();
        return r != null ? r.file : null;
    }

    /** true, если файл — текущая запись: его нельзя удалять или отправлять. */
    private static boolean isActive(File f) {
        File a = activeFile();
        return a != null && a.equals(f);
    }

    // ---------------- плеер ----------------

    private void openPlayer(Store.Rec r) {
        if (recording()) {
            view.showSnack("Сначала остановите запись");
            return;
        }
        releasePlayer();
        view.rec = r;
        view.pos = 0;
        view.dur = Math.max(0, r.dur);
        view.scrub = -1;
        view.playing = false;
        view.screen = RecorderView.PLAYER;
        prepared = false;
        try {
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(r.file.getPath());
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer p) {
                    if (p != mp) return;
                    prepared = true;
                    view.dur = p.getDuration();
                    play();
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer p) {
                    view.playing = false;
                    view.pos = view.dur;
                    refresh();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer p, int what, int extra) {
                    view.showSnack("Не удалось воспроизвести");
                    releasePlayer();
                    refresh();
                    return true;
                }
            });
            mp.prepareAsync();
        } catch (Exception e) {
            view.showSnack("Не удалось открыть файл");
            releasePlayer();
        }
        refresh();
    }

    private void play() {
        if (mp == null || !prepared) return;
        if (mp.getCurrentPosition() >= view.dur - 300) mp.seekTo(0);
        mp.start();
        view.playing = true;
        applySpeed();
        kick();
    }

    /** На API 23 setPlaybackParams на паузе запускает воспроизведение — поэтому только во время игры. */
    private void applySpeed() {
        if (mp == null || !view.playing) return;
        try {
            PlaybackParams pp = mp.getPlaybackParams();
            if (pp.getSpeed() != SPEED[speed]) mp.setPlaybackParams(pp.setSpeed(SPEED[speed]));
        } catch (Exception e) {
            if (speed != 0) view.showSnack("Скорость не поддерживается");
            speed = 0;
        }
    }

    private void togglePlay() {
        if (mp == null || !prepared) return;
        if (view.playing) {
            mp.pause();
            view.playing = false;
        } else {
            play();
        }
    }

    private void seekBy(long ms) {
        if (mp == null || !prepared) return;
        long p = Math.max(0, Math.min(view.dur, mp.getCurrentPosition() + ms));
        mp.seekTo((int) p);
        view.pos = p;
    }

    private void releasePlayer() {
        if (mp != null) {
            try { mp.release(); } catch (Exception ignored) { }
            mp = null;
        }
        prepared = false;
        view.playing = false;
    }

    private void closePlayer() {
        releasePlayer();
        if (view.screen == RecorderView.PLAYER) view.screen = RecorderView.LIST;
    }

    // ---------------- клавиши ----------------

    private static boolean isDigit(int code) {
        return code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        if (first) { downCode = code; okMain = false; }
        boolean handled;
        if (view.sheet != null) handled = sheetKeyDown(code, e);
        else if (view.screen == RecorderView.LIST) handled = listKeyDown(code, e);
        else if (view.screen == RecorderView.PLAYER) handled = playerKeyDown(code, e);
        else handled = mainKeyDown(code, e);
        if (handled) refresh();
        return handled || super.onKeyDown(code, e);
    }

    private boolean commonDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
            case KeyEvent.KEYCODE_CALL:
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (e.getRepeatCount() == 0) { okMain = true; e.startTracking(); }
                return true;
        }
        return isDigit(code) || code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_POUND;
    }

    private boolean mainKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_2:
                if (e.getRepeatCount() == 0 && !starting && !saving) openList();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return true;
        }
        return commonDown(code, e);
    }

    private void openList() {
        rescan();
        view.screen = RecorderView.LIST;
    }

    private boolean listKeyDown(int code, KeyEvent e) {
        int n = st.recs.size();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (n > 0) view.sel = e.getRepeatCount() == 0 ? (view.sel + n - 1) % n : Math.max(0, view.sel - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (n > 0) view.sel = e.getRepeatCount() == 0 ? (view.sel + 1) % n : Math.min(n - 1, view.sel + 1);
                return true;
            case KeyEvent.KEYCODE_STAR:
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (n > 0) view.sel = Math.max(0, view.sel - view.pageRows());
                return true;
            case KeyEvent.KEYCODE_POUND:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (n > 0) view.sel = Math.min(n - 1, view.sel + view.pageRows());
                return true;
        }
        return commonDown(code, e);
    }

    private boolean playerKeyDown(int code, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                if (mp == null || !prepared) return true;
                if (view.scrub < 0) view.scrub = mp.getCurrentPosition();
                long step = first ? 5000 : 1000;
                view.scrub += code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step;
                view.scrub = Math.max(0, Math.min(view.dur, view.scrub));
                return true;
            }
            case KeyEvent.KEYCODE_4:
                seekBy(-30000);
                return true;
            case KeyEvent.KEYCODE_6:
                seekBy(30000);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, code == KeyEvent.KEYCODE_DPAD_UP
                        ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
                return true;
        }
        return commonDown(code, e);
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (view.sheet == null && view.screen == RecorderView.LIST && okMain
                && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
            okMain = false;
            if (!st.recs.isEmpty()) openMenu(-1); // долгое OK — меню записи
            refresh();
        }
        return true;
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        boolean mine = code == downCode; // нажатие началось у нас, а не в другом окне
        if (mine) downCode = -1;
        boolean longPress = e.isCanceled() || (e.getFlags() & KeyEvent.FLAG_CANCELED_LONG_PRESS) != 0;
        boolean act = mine && !longPress;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
            case KeyEvent.KEYCODE_DEL:
                if (act) back();
                break;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
                if (act) left();
                break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (act && okMain && view.sheet == null) ok();
                okMain = false;
                break;
            case KeyEvent.KEYCODE_CALL:
                if (act && view.sheet == null) green();
                break; // иначе PhoneWindow откроет звонилку
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (view.screen == RecorderView.PLAYER && view.scrub >= 0) {
                    if (mp != null && prepared) {
                        mp.seekTo((int) view.scrub);
                        view.pos = view.scrub;
                    }
                    view.scrub = -1;
                    break;
                }
                return super.onKeyUp(code, e);
            default:
                return super.onKeyUp(code, e);
        }
        refresh();
        return true;
    }

    private void ok() {
        switch (view.screen) {
            case RecorderView.MAIN:
                if (starting || saving) return;
                if (RecordService.current() != null) togglePause();
                else startRecording();
                break;
            case RecorderView.LIST:
                if (!st.recs.isEmpty()) openPlayer(st.recs.get(view.sel));
                break;
            case RecorderView.PLAYER:
                togglePlay();
                break;
        }
    }

    private void green() {
        if (view.screen == RecorderView.MAIN) {
            if (RecordService.current() != null) stopRecording();
            else if (!starting && !saving) startRecording();
        } else if (view.screen == RecorderView.LIST && !st.recs.isEmpty()) {
            openPlayer(st.recs.get(view.sel));
        } else if (view.screen == RecorderView.PLAYER) {
            togglePlay();
        }
    }

    private void left() {
        if (view.sheet != null) {
            view.sheet = null;
            return;
        }
        switch (view.screen) {
            case RecorderView.MAIN:
                if (RecordService.current() != null) stopRecording();
                else if (!starting && !saving) openMenu(-1);
                break;
            case RecorderView.LIST:
                openMenu(-1);
                break;
            case RecorderView.PLAYER:
                speed = (speed + 1) % SPEED.length;
                applySpeed();
                break;
        }
    }

    private void back() {
        if (view.sheet != null) {
            view.sheet = null;
            return;
        }
        switch (view.screen) {
            case RecorderView.MAIN:
                if (recording() || saving) moveTaskToBack(true); // запись продолжается в фоне
                else finish();
                break;
            case RecorderView.LIST:
                view.screen = RecorderView.MAIN;
                break;
            case RecorderView.PLAYER:
                closePlayer();
                break;
        }
    }

    // ---------------- панели ----------------

    private void openMenu(int selId) {
        List<Integer> ids = new ArrayList<>();
        boolean onRec = view.screen == RecorderView.LIST && !st.recs.isEmpty();
        final Store.Rec cur = onRec ? st.recs.get(view.sel) : null;
        boolean active = cur != null && isActive(cur.file);
        if (view.screen == RecorderView.MAIN) ids.add(M_LIST);
        if (onRec) {
            ids.add(M_PLAY);
            if (!active) { // активную запись нельзя удалять или отправлять
                ids.add(M_DELETE);
                ids.add(M_SHARE);
            }
            ids.add(M_INFO);
        }
        ids.add(M_QUALITY);
        ids.add(M_COLOR);
        ids.add(M_THEME);
        ids.add(M_FONT);
        if (view.screen == RecorderView.MAIN) ids.add(M_EXIT);
        RecorderView.Sheet s = new RecorderView.Sheet();
        s.kind = SHEET_MENU;
        s.title = cur != null ? cur.name + (active ? " · пишется" : "") : "Меню";
        int n = ids.size();
        s.ids = new int[n];
        s.main = new String[n];
        s.value = new String[n];
        s.adjust = new boolean[n];
        for (int k = 0; k < n; k++) {
            int id = ids.get(k);
            s.ids[k] = id;
            if (id == selId) s.sel = k;
            switch (id) {
                case M_LIST: s.main[k] = "Записи"; s.value[k] = String.valueOf(st.recs.size()); break;
                case M_PLAY: s.main[k] = "Слушать"; break;
                case M_DELETE: s.main[k] = "Удалить"; break;
                case M_SHARE: s.main[k] = "Отправить"; break;
                case M_INFO: s.main[k] = "Сведения"; break;
                case M_QUALITY: s.main[k] = "Качество"; s.value[k] = Store.QUALITY[st.quality]; break;
                case M_COLOR: s.main[k] = "Цвет"; s.value[k] = ThemeColors.SEED_NAMES[st.seed]; break;
                case M_THEME: s.main[k] = "Тема"; s.value[k] = st.dark ? "Тёмная" : "Светлая"; break;
                case M_FONT: s.main[k] = "Шрифт"; s.value[k] = Math.round(Store.FONT[st.font] * 100) + " %"; break;
                case M_EXIT: s.main[k] = "Выход"; break;
            }
            s.adjust[k] = id >= M_QUALITY && id <= M_FONT;
        }
        view.sheet = s;
    }

    private void openConfirm() {
        RecorderView.Sheet s = new RecorderView.Sheet();
        s.kind = SHEET_CONFIRM;
        s.title = "Удалить запись?";
        s.main = new String[]{"Удалить", "Отмена"};
        s.sel = 1;
        view.sheet = s;
    }

    private void openInfo(Store.Rec r) {
        RecorderView.Sheet s = new RecorderView.Sheet();
        s.kind = SHEET_INFO;
        s.info = true;
        s.title = r.name;
        String n = r.file.getName();
        s.main = new String[]{"Длительность", "Размер", "Дата", "Формат", "Папка"};
        s.value = new String[]{r.dur >= 0 ? Store.time(r.dur) : "…", Store.size(r.size), Store.date(r.time),
                n.substring(n.lastIndexOf('.') + 1).toUpperCase(Locale.US), r.file.getParentFile().getName()};
        view.sheet = s;
    }

    private boolean sheetKeyDown(int code, KeyEvent e) {
        RecorderView.Sheet s = view.sheet;
        int n = s.size();
        boolean first = e.getRepeatCount() == 0;
        if (s.info) {
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                if (first) view.sheet = null; // okMain не ставим, чтобы отпускание OK не открыло плеер
                return true;
            }
            return commonDown(code, e) || true;
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (n > 0) s.sel = (s.sel + (code == KeyEvent.KEYCODE_DPAD_UP ? n - 1 : 1)) % n;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (s.kind == SHEET_MENU && first) adjust(s.ids[s.sel], code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (first && n > 0) select(s);
                return true;
        }
        if (isDigit(code) && first && code != KeyEvent.KEYCODE_0 && code - KeyEvent.KEYCODE_1 < n) {
            s.sel = code - KeyEvent.KEYCODE_1; // цифра = номер пункта
            select(s);
            return true;
        }
        return commonDown(code, e) || true;
    }

    private void select(RecorderView.Sheet s) {
        if (s.kind == SHEET_CONFIRM) {
            view.sheet = null;
            if (s.sel == 0) deleteSelected();
            return;
        }
        int id = s.ids[s.sel];
        Store.Rec r = st.recs.isEmpty() ? null : st.recs.get(view.sel);
        switch (id) {
            case M_LIST: view.sheet = null; openList(); break;
            case M_PLAY: view.sheet = null; if (r != null) openPlayer(r); break;
            case M_DELETE: openConfirm(); break;
            case M_SHARE: view.sheet = null; if (r != null) share(r); break;
            case M_INFO: if (r != null) openInfo(r); break;
            case M_EXIT: view.sheet = null; finish(); break;
            default: adjust(id, 1);
        }
    }

    private void adjust(int id, int dir) {
        switch (id) {
            case M_QUALITY:
                st.quality = (st.quality + dir + Store.QUALITY.length) % Store.QUALITY.length;
                break;
            case M_COLOR:
                st.seed = (st.seed + dir + ThemeColors.SEEDS.length) % ThemeColors.SEEDS.length;
                applyTheme();
                break;
            case M_THEME:
                st.dark = !st.dark;
                applyTheme();
                break;
            case M_FONT:
                st.font = Math.max(0, Math.min(Store.FONT.length - 1, st.font + dir));
                view.setFontScale(Store.FONT[st.font]);
                break;
            default:
                return;
        }
        st.save();
        openMenu(id);
    }

    private void deleteSelected() {
        if (st.recs.isEmpty()) return;
        Store.Rec r = st.recs.get(view.sel);
        if (isActive(r.file)) { // защита от удаления файла, в который идёт запись
            view.showSnack("Запись ещё идёт — сначала остановите");
            return;
        }
        st.forget(r.file);
        boolean ok = r.file.delete();
        try {
            getContentResolver().delete(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.MediaColumns.DATA + "=?", new String[]{r.file.getPath()});
        } catch (Exception ignored) {
        }
        rescan();
        view.showSnack(ok ? "Удалено" : "Не удалось удалить");
    }

    private void share(Store.Rec r) {
        if (isActive(r.file)) { // незавершённый файл отправлять нельзя
            view.showSnack("Запись ещё идёт — отправить нельзя");
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(Store.mime(r.file))
                .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(r.file));
        try {
            startActivity(Intent.createChooser(send, "Отправить"));
        } catch (ActivityNotFoundException e) {
            view.showSnack("Некуда отправить");
        }
    }
}
