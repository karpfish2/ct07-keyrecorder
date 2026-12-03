package io.github.keyrec;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Запись микрофона: AudioRecord (моно, 16 бит) → MediaCodec AAC-LC → поток ADTS (.aac).
 * ADTS, а не MP4: файл читается до последнего записанного кадра, даже если процесс убьют посреди
 * записи (у MP4 без финального moov-атома такой файл был бы потерян). Пауза — просто не подаём PCM
 * в кодер (MediaRecorder.pause() появился только в API 24).
 * Работает в своём потоке; управление — volatile-флагами.
 */
final class AacRecorder implements Runnable {
    interface Listener {
        /** Вызывается из потока записи, когда файл закрыт (или запись не удалась: error != null). */
        void onFinished(AacRecorder r);
    }

    static final int WAVE = 512; // кольцо уровней, по одному на 100 мс записанного звука

    final File file;
    final int rate, bitrate;
    final byte[] wave = new byte[WAVE]; // 0..100
    volatile int waveN;                 // сколько уровней записано всего
    volatile boolean paused, callPaused;
    volatile long elapsedMs;
    volatile String error;

    private volatile boolean stopping;
    private final Listener listener;
    private final AudioManager audio;
    private Thread thread;

    AacRecorder(File file, int rate, int bitrate, AudioManager audio, Listener l) {
        this.file = file;
        this.rate = rate;
        this.bitrate = bitrate;
        this.audio = audio;
        this.listener = l;
    }

    void start() {
        thread = new Thread(this, "rec");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void requestStop() {
        stopping = true;
    }

    boolean isStopping() {
        return stopping;
    }

    void setPaused(boolean p) {
        paused = p;
        if (!p) callPaused = false;
    }

    @Override
    public void run() {
        AudioRecord ar = null;
        MediaCodec enc = null;
        OutputStream out = null;
        long frames = 0;
        try {
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException("частота не поддерживается");
            ar = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, rate)); // буфер ≥ 0,5 с
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("микрофон занят");

            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();

            out = new BufferedOutputStream(new FileOutputStream(file), 32 * 1024);
            ar.startRecording();
            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("микрофон занят");

            short[] pcm = new short[1024];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int perLevel = rate / 10, levelCount = 0, peak = 0, loops = 0;
            long lastFlush = System.currentTimeMillis();

            while (!stopping) {
                int n = ar.read(pcm, 0, pcm.length);
                if (n < 0) throw new IllegalStateException("ошибка микрофона " + n);
                if (++loops % 20 == 0) checkCall();
                if (!paused && n > 0) {
                    // уровень для индикатора: пик за каждые 100 мс записанного звука
                    for (int i = 0; i < n; i++) {
                        int v = pcm[i];
                        if (v < 0) v = -v;
                        if (v > peak) peak = v;
                        if (++levelCount >= perLevel) {
                            pushLevel(peak);
                            peak = 0;
                            levelCount = 0;
                        }
                    }
                    int off = 0;
                    while (off < n) {
                        int idx = enc.dequeueInputBuffer(20000);
                        if (idx < 0) break; // кодер не успевает — отбрасываем кусок
                        ByteBuffer ib = enc.getInputBuffer(idx);
                        ib.clear();
                        int cnt = Math.min(n - off, ib.remaining() / 2);
                        ib.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, off, cnt);
                        enc.queueInputBuffer(idx, 0, cnt * 2, frames * 1000000L / rate, 0);
                        frames += cnt;
                        off += cnt;
                    }
                    elapsedMs = frames * 1000L / rate;
                }
                drain(enc, info, out, false);
                long now = System.currentTimeMillis();
                if (now - lastFlush > 2000) { // данные на карте — переживут убийство процесса
                    out.flush();
                    lastFlush = now;
                    if (file.getParentFile().getUsableSpace() < 2L * 1024 * 1024) {
                        error = "Память заполнена — запись остановлена";
                        break;
                    }
                }
            }
            // конец потока: дописать хвост кодера
            for (int k = 0; k < 50; k++) {
                int idx = enc.dequeueInputBuffer(20000);
                if (idx >= 0) {
                    enc.queueInputBuffer(idx, 0, 0, frames * 1000000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                drain(enc, info, out, false);
            }
            drain(enc, info, out, true);
        } catch (Throwable e) {
            if (error == null) error = e.getMessage() != null ? e.getMessage() : e.toString();
        } finally {
            if (ar != null) {
                try { ar.stop(); } catch (Throwable ignored) { }
                ar.release();
            }
            if (enc != null) {
                try { enc.stop(); } catch (Throwable ignored) { }
                enc.release();
            }
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) { }
            }
            if (frames == 0 || file.length() == 0) file.delete();
            listener.onFinished(this);
        }
    }

    /** Звонок или звонок звонит — пауза (микрофон всё равно отдадут разговору). */
    private void checkCall() {
        int m = audio.getMode();
        if (!paused && (m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_RINGTONE
                || m == AudioManager.MODE_IN_COMMUNICATION)) {
            paused = true;
            callPaused = true;
        }
    }

    private void pushLevel(int peak) {
        // -50…0 дБ → 0…100
        double db = peak <= 0 ? -100 : 20 * Math.log10(peak / 32767.0);
        int v = (int) Math.round((db + 50) * 2);
        wave[waveN % WAVE] = (byte) Math.max(0, Math.min(100, v));
        waveN++;
    }

    private final byte[] header = new byte[7];
    private byte[] chunk = new byte[2048];

    private void drain(MediaCodec enc, MediaCodec.BufferInfo info, OutputStream out, boolean eos) throws Exception {
        int idle = 0;
        while (true) {
            int idx = enc.dequeueOutputBuffer(info, eos ? 20000 : 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!eos || ++idle > 50) return;
                continue;
            }
            if (idx < 0) continue; // смена формата / буферов — для ADTS не важно
            boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                ByteBuffer ob = enc.getOutputBuffer(idx);
                ob.position(info.offset);
                ob.limit(info.offset + info.size);
                if (chunk.length < info.size) chunk = new byte[info.size];
                ob.get(chunk, 0, info.size);
                adts(info.size + 7);
                out.write(header);
                out.write(chunk, 0, info.size);
            }
            enc.releaseOutputBuffer(idx, false);
            if (end) return;
        }
    }

    private void adts(int len) {
        int freq;
        switch (rate) {
            case 48000: freq = 3; break;
            case 44100: freq = 4; break;
            case 32000: freq = 5; break;
            case 24000: freq = 6; break;
            case 22050: freq = 7; break;
            case 16000: freq = 8; break;
            case 8000: freq = 11; break;
            default: freq = 4;
        }
        int profile = 2, chan = 1; // AAC-LC, моно
        header[0] = (byte) 0xFF;
        header[1] = (byte) 0xF1;
        header[2] = (byte) (((profile - 1) << 6) | (freq << 2) | (chan >> 2));
        header[3] = (byte) (((chan & 3) << 6) | (len >> 11));
        header[4] = (byte) ((len & 0x7FF) >> 3);
        header[5] = (byte) (((len & 7) << 5) | 0x1F);
        header[6] = (byte) 0xFC;
    }
}
