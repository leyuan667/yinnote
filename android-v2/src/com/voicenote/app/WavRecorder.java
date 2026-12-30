package com.voicenote.app;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 16k 单声道录音，同时写出 WAV 文件，并按 VAD 需要的帧长回调 PCM。
 */
public class WavRecorder {

    public interface FrameListener {
        void onFrame(float[] samples);
        void onStart();
    }

    private AudioRecord record;
    private Thread thread;
    private volatile boolean running;
    private File outFile;
    private RandomAccessFile raf;
    private long dataBytes;
    private int sampleRate = AsrEngine.SAMPLE_RATE;

    public boolean isRecording() {
        return running;
    }

    public File getFile() {
        return outFile;
    }

    @SuppressLint("MissingPermission")
    public void start(File file, int sr, FrameListener listener) {
        if (running) return;
        this.sampleRate = sr;
        this.outFile = file;
        this.dataBytes = 0;

        int minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 4, sr * 2); // 至少 0.5 秒
        record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("麦克风初始化失败（可能被其他应用占用）");
        }

        try {
            file.getParentFile().mkdirs();
            raf = new RandomAccessFile(file, "rw");
            raf.setLength(0);
            writeHeader(raf, sr, 0);
        } catch (Exception e) {
            throw new RuntimeException("无法创建录音文件：" + e);
        }

        running = true;
        record.startRecording();
        if (listener != null) listener.onStart();

        final int frameLen = AsrEngine.VAD_WINDOW;
        thread = new Thread(() -> {
            short[] buf = new short[frameLen];
            float[] frame = new float[frameLen];
            int filled = 0;
            byte[] raw = new byte[frameLen * 2];
            while (running) {
                int n = record.read(buf, 0, frameLen);
                if (n <= 0) continue;
                // 写 WAV
                try {
                    for (int i = 0; i < n; i++) {
                        short s = buf[i];
                        raw[i * 2] = (byte) (s & 0xff);
                        raw[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
                    }
                    raf.write(raw, 0, n * 2);
                    dataBytes += n * 2;
                } catch (Exception ignore) {
                }
                // 攒够一帧再喂 VAD
                for (int i = 0; i < n; i++) {
                    frame[filled++] = buf[i] / 32768.0f;
                    if (filled == frameLen) {
                        filled = 0;
                        if (listener != null) listener.onFrame(frame.clone());
                    }
                }
            }
        }, "vn-recorder");
        thread.start();
    }

    public void stop() {
        running = false;
        try {
            if (thread != null) thread.join(1500);
        } catch (InterruptedException ignore) {
        }
        thread = null;
        try {
            if (record != null) {
                record.stop();
            }
        } catch (Exception ignore) {
        }
        try {
            if (record != null) record.release();
        } catch (Exception ignore) {
        }
        record = null;
        try {
            if (raf != null) {
                raf.seek(0);
                writeHeader(raf, sampleRate, dataBytes);
                raf.close();
            }
        } catch (Exception ignore) {
        }
        raf = null;
    }

    private static void writeHeader(RandomAccessFile f, int sampleRate, long dataLen) throws Exception {
        long byteRate = sampleRate * 2L;
        f.writeBytes("RIFF");
        f.write(intLE(36 + dataLen));
        f.writeBytes("WAVEfmt ");
        f.write(intLE(16));
        f.write(shortLE((short) 1));  // PCM
        f.write(shortLE((short) 1));  // mono
        f.write(intLE(sampleRate));
        f.write(intLE(byteRate));
        f.write(shortLE((short) 2));
        f.write(shortLE((short) 16));
        f.writeBytes("data");
        f.write(intLE(dataLen));
    }

    private static byte[] intLE(long v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff), (byte) ((v >> 16) & 0xff), (byte) ((v >> 24) & 0xff)};
    }

    private static byte[] shortLE(short v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff)};
    }
}
