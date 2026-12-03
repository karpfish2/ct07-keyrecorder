package io.github.keyrec;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;

import java.io.File;

/**
 * Запись по запросу другого приложения (MediaStore.RECORD_SOUND, GET_CONTENT audio/amr|audio/3gpp):
 * маленький AMR-файл с учётом лимита размера, результат — content:// из MediaStore.
 * Ожидание: OK — запись. Запись: OK — стоп. Готово: OK — прикрепить, левая — заново, правая — отмена.
 */
public final class PickActivity extends Activity {
    private static final String EXTRA_MAX_BYTES = "android.provider.MediaStore.extra.MAX_BYTES";

    private RecorderView view;
    private final Handler h = new Handler();
    private MediaRecorder mr;
    private File file;
    private boolean threeGpp, delivering;
    private long startedAt, finalMs, maxBytes;
    private int downCode = -1;
    private final byte[] wave = new byte[AacRecorder.WAVE];
    private int waveN;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (mr == null) return;
            try {
                int a = mr.getMaxAmplitude();
                double db = a <= 0 ? -100 : 20 * Math.log10(a / 32767.0);
                wave[waveN % wave.length] = (byte) Math.max(0, Math.min(100, (int) ((db + 50) * 2)));
                waveN++;
            } catch (Exception ignored) {
            }
            refresh();
            h.postDelayed(this, 100);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        MouseMode.removeSelf(this);
        super.onCreate(b);
        Intent i = getIntent();
        threeGpp = "audio/3gpp".equals(i.getType());
        maxBytes = i.getLongExtra(EXTRA_MAX_BYTES, 0);
        Store st = new Store(this);
        view = new RecorderView(this);
        view.setFocusable(false);
        view.st = st;
        view.setFontScale(Store.FONT[st.font]);
        view.title = "Запись для сообщения";
        view.wave = wave;
        ThemeColors t = ThemeColors.from(ThemeColors.SEEDS[st.seed], st.dark);
        view.t = t;
        Window w = getWindow();
        w.setStatusBarColor(t.surface);
        w.setNavigationBarColor(t.surface);
        w.getDecorView().setSystemUiVisibility(st.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        setContentView(view);
        setResult(RESULT_CANCELED);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        MouseMode.removeSelf(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mr != null) stop(); // свернули во время записи — сохраняем, что есть
    }

    @Override
    protected void onDestroy() {
        if (mr != null) stop();
        if (!delivering && file != null && isFinishing()) file.delete(); // отменили — не оставляем мусор
        super.onDestroy();
    }

    private void refresh() {
        RecorderView v = view;
        v.waveN = waveN;
        v.chip = threeGpp ? "3GP" : "AMR";
        if (mr != null) {
            v.recState = RecorderView.REC;
            v.recMs = SystemClock.elapsedRealtime() - startedAt;
            v.blink = (SystemClock.uptimeMillis() / 500) % 2 == 1;
            v.status = "Идёт запись";
            v.hint = maxBytes > 0 ? "Лимит " + Store.size(maxBytes) : "";
            v.softLeft = "";
            v.softCenter = "Стоп";
            v.softRight = "Отмена";
        } else if (file != null) {
            v.recState = RecorderView.DONE;
            v.recMs = finalMs;
            v.blink = false;
            v.status = "Готово · " + Store.size(file.length());
            v.hint = "";
            v.softLeft = "Заново";
            v.softCenter = "Прикрепить";
            v.softRight = "Отмена";
        } else {
            v.recState = RecorderView.IDLE;
            v.recMs = 0;
            v.status = "Нажмите OK, чтобы записать";
            v.hint = maxBytes > 0 ? "Лимит " + Store.size(maxBytes) : "";
            v.softLeft = "";
            v.softCenter = "Запись";
            v.softRight = "Отмена";
        }
        v.invalidate();
    }

    private void start() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            return;
        }
        discard();
        file = Store.newFile(threeGpp ? ".3gpp" : ".amr");
        mr = new MediaRecorder();
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC);
            mr.setOutputFormat(threeGpp ? MediaRecorder.OutputFormat.THREE_GPP : MediaRecorder.OutputFormat.AMR_NB);
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
            mr.setOutputFile(file.getPath());
            if (maxBytes > 0) mr.setMaxFileSize(maxBytes);
            mr.setOnInfoListener(new MediaRecorder.OnInfoListener() {
                @Override
                public void onInfo(MediaRecorder r, int what, int extra) {
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                        stop();
                        view.showSnack("Достигнут лимит размера");
                    }
                }
            });
            mr.prepare();
            mr.start();
            startedAt = SystemClock.elapsedRealtime();
            waveN = 0;
            h.post(tick);
        } catch (Exception e) {
            mr.release();
            mr = null;
            file.delete();
            file = null;
            view.showSnack("Микрофон недоступен");
        }
        refresh();
    }

    private void stop() {
        if (mr == null) return;
        h.removeCallbacks(tick);
        finalMs = SystemClock.elapsedRealtime() - startedAt;
        try {
            mr.stop();
        } catch (Exception e) { // слишком короткая запись
            if (file != null) file.delete();
            file = null;
        }
        mr.release();
        mr = null;
        if (file != null && file.length() == 0) {
            file.delete();
            file = null;
        }
        refresh();
    }

    private void discard() {
        if (file != null) file.delete();
        file = null;
    }

    private void deliver() {
        if (file == null || delivering) return;
        delivering = true;
        final File f = file;
        new Store(this).putDuration(f, finalMs);
        view.status = "Сохранение…";
        view.softCenter = view.softLeft = "";
        view.invalidate();
        MediaScannerConnection.scanFile(getApplicationContext(), new String[]{f.getPath()},
                new String[]{threeGpp ? "audio/3gpp" : "audio/amr"},
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override
                    public void onScanCompleted(String path, final Uri uri) {
                        h.post(new Runnable() {
                            @Override
                            public void run() {
                                Intent res = new Intent().setData(uri != null ? uri : Uri.fromFile(f))
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                setResult(RESULT_OK, res);
                                finish();
                            }
                        });
                    }
                });
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        for (int g : res) {
            if (g != PackageManager.PERMISSION_GRANTED) {
                view.showSnack("Нет доступа к микрофону");
                return;
            }
        }
        start();
    }

    // ---------------- клавиши ----------------

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (e.getRepeatCount() == 0) downCode = code;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
            case KeyEvent.KEYCODE_CALL:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        boolean mine = code == downCode && !e.isCanceled();
        if (code == downCode) downCode = -1;
        if (delivering) return true;
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_SOFT_RIGHT:
                if (mine) {
                    if (mr != null) stop();
                    discard();
                    finish();
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SOFT_LEFT:
                if (mine && mr == null && file != null) {
                    discard();
                    start();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_CALL:
                if (!mine) return true;
                if (mr != null) stop();
                else if (file != null) deliver();
                else start();
                return true;
        }
        return super.onKeyUp(code, e);
    }
}
