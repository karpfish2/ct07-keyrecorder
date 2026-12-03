package io.github.keyrec;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaScannerConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;

/**
 * Держит запись живой, пока экран выключен или приложение свёрнуто: foreground-сервис с уведомлением
 * и partial WakeLock. Активити того же процесса обращается к нему напрямую через {@link #get()}.
 */
public final class RecordService extends Service implements AacRecorder.Listener {
    interface Callback {
        void onRecordStateChanged(File saved, String error);
    }

    private static final String A_START = "start", A_STOP = "stop";
    private static RecordService instance;
    static Callback callback;

    private AacRecorder rec;
    private PowerManager.WakeLock wake;
    private final Handler h = new Handler();
    private boolean lastPaused;

    /** Следит за паузой «из-за звонка»: обновляет уведомление и экран. */
    private final Runnable watch = new Runnable() {
        @Override
        public void run() {
            if (rec == null) return;
            if (rec.paused != lastPaused) {
                lastPaused = rec.paused;
                notifyState();
                if (callback != null) callback.onRecordStateChanged(null, null);
            }
            h.postDelayed(this, 500);
        }
    };

    static RecordService get() {
        return instance;
    }

    static AacRecorder current() {
        return instance != null ? instance.rec : null;
    }

    static void start(Context c, int quality) {
        c.startService(new Intent(c, RecordService.class).setAction(A_START).putExtra("q", quality));
    }

    static void stop(Context c) {
        c.startService(new Intent(c, RecordService.class).setAction(A_STOP));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "keyrec:rec");
        wake.setReferenceCounted(false);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        String a = i != null ? i.getAction() : null;
        if (A_START.equals(a) && rec == null) {
            begin(i.getIntExtra("q", 1));
        } else if (A_STOP.equals(a) && rec != null) {
            rec.requestStop();
        } else if (rec == null) {
            stopSelf(); // перезапуск системой без записи — нечего делать
        }
        return START_NOT_STICKY;
    }

    private void begin(int q) {
        File f = Store.newFile(".aac");
        rec = new AacRecorder(f, Store.RATE[q], Store.BITRATE[q], (AudioManager) getSystemService(AUDIO_SERVICE), this);
        lastPaused = false;
        wake.acquire();
        startForeground(1, notification());
        rec.start();
        h.postDelayed(watch, 500);
    }

    void setPaused(boolean p) {
        if (rec == null) return;
        rec.setPaused(p);
        lastPaused = p;
        notifyState();
    }

    private void notifyState() {
        if (rec == null) return;
        android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, notification());
    }

    private Notification notification() {
        Intent open = new Intent(this, RecorderActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean p = rec != null && rec.paused;
        long el = rec != null ? rec.elapsedMs : 0;
        Notification.Builder b = new Notification.Builder(this)
                .setSmallIcon(R.drawable.ic_stat_rec)
                .setContentTitle(p ? "Запись на паузе" : "Идёт запись")
                .setContentText(p ? Store.time(el) + " · откройте Диктофон, чтобы продолжить" : "Диктофон")
                .setOngoing(true)
                .setShowWhen(!p)
                .setUsesChronometer(!p)
                .setWhen(System.currentTimeMillis() - el)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT));
        return b.build();
    }

    @Override
    public void onFinished(final AacRecorder r) {
        h.post(new Runnable() {
            @Override
            public void run() {
                finished(r);
            }
        });
    }

    private void finished(AacRecorder r) {
        h.removeCallbacks(watch);
        File saved = null;
        if (r.file.exists()) {
            saved = r.file;
            new Store(this).putDuration(saved, r.elapsedMs);
            MediaScannerConnection.scanFile(getApplicationContext(), new String[]{saved.getPath()}, new String[]{"audio/aac"}, null);
        }
        if (rec == r) rec = null;
        stopForeground(true);
        wake.release();
        if (callback != null) callback.onRecordStateChanged(saved, r.error);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (rec != null) rec.requestStop(); // система всё же гасит сервис — закрываем файл
        if (instance == this) instance = null;
        wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
