package com.voicenote.app;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 把任意音频文件（wav/mp3/m4a/amr/ogg…）解成 16k 单声道 float 样本，
 * 好让端上 SenseVoice 直接识别——导入功能不走电脑服务，离线也能用。
 */
final class AudioImport {

    static final int TARGET_RATE = 16000;

    private AudioImport() {
    }

    static float[] decode(File f) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat m = ex.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = m;
                    break;
                }
            }
            if (track < 0) throw new IOException("这个文件里没有音频");
            ex.selectTrack(track);
            int sr = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : TARGET_RATE;
            int ch = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            List<short[]> chunks = new ArrayList<>();
            if (mime != null && mime.startsWith("audio/raw")) {
                readRaw(ex, chunks);
            } else {
                decodeWithCodec(ex, fmt, mime, chunks);
            }
            float[] mono = toMono(chunks, Math.max(1, ch));
            if (mono.length == 0) throw new IOException("解码后没有声音数据");
            return sr == TARGET_RATE ? mono : resample(mono, sr, TARGET_RATE);
        } finally {
            try {
                ex.release();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void readRaw(MediaExtractor ex, List<short[]> out) {
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        buf.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        while (true) {
            int n = ex.readSampleData(buf, 0);
            if (n <= 0) break;
            buf.position(0);
            buf.limit(n);
            short[] s = new short[n / 2];
            buf.asShortBuffer().get(s);
            out.add(s);
            if (!ex.advance()) break;
        }
    }

    private static void decodeWithCodec(MediaExtractor ex, MediaFormat fmt, String mime, List<short[]> out) throws IOException {
        MediaCodec codec;
        try {
            codec = MediaCodec.createDecoderByType(mime);
        } catch (Throwable t) {
            throw new IOException("这台手机解不了这种格式（" + mime + "）");
        }
        try {
            codec.configure(fmt, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean eos = false;
            long guard = System.currentTimeMillis();
            while (!eos) {
                if (System.currentTimeMillis() - guard > 600000) throw new IOException("解码超时");
                int in = codec.dequeueInputBuffer(10000);
                if (in >= 0) {
                    ByteBuffer ib = codec.getInputBuffer(in);
                    int sz = ex.readSampleData(ib, 0);
                    if (sz < 0) {
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    } else {
                        codec.queueInputBuffer(in, 0, sz, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
                int o = codec.dequeueOutputBuffer(info, 10000);
                while (o >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(o);
                    if (ob != null && info.size >= 2) {
                        ob.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        short[] s = new short[info.size / 2];
                        ob.asShortBuffer().get(s);
                        out.add(s);
                    }
                    boolean last = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(o, false);
                    if (last) {
                        eos = true;
                        break;
                    }
                    o = codec.dequeueOutputBuffer(info, 0);
                }
            }
        } finally {
            try {
                codec.stop();
            } catch (Throwable ignore) {
            }
            try {
                codec.release();
            } catch (Throwable ignore) {
            }
        }
    }

    private static float[] toMono(List<short[]> chunks, int ch) {
        int total = 0;
        for (short[] c : chunks) total += c.length;
        int frames = total / ch;
        float[] mono = new float[frames];
        int k = 0;
        for (short[] c : chunks) {
            for (int i = 0; i + ch <= c.length && k < frames; i += ch) {
                float v = 0f;
                for (int j = 0; j < ch; j++) v += c[i + j] / 32768f;
                mono[k++] = v / ch;
            }
        }
        if (k == frames) return mono;
        float[] t = new float[k];
        System.arraycopy(mono, 0, t, 0, k);
        return t;
    }

    static float[] resample(float[] in, int from, int to) {
        if (in.length == 0) return in;
        int n = Math.max(1, (int) ((long) in.length * to / from));
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            double x = (double) i * from / to;
            int i0 = (int) x;
            if (i0 >= in.length - 1) {
                out[i] = in[in.length - 1];
                continue;
            }
            double t = x - i0;
            out[i] = (float) (in[i0] * (1 - t) + in[i0 + 1] * t);
        }
        return out;
    }

    /** 写一份 16k 单声道 wav 到缓存目录，方便回放和分享 */
    static File writeWav(File dir, String name, float[] pcm) throws IOException {
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, name);
        byte[] data = new byte[pcm.length * 2];
        for (int i = 0; i < pcm.length; i++) {
            int v = Math.round(pcm[i] * 32767f);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            data[i * 2] = (byte) (v & 0xff);
            data[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write("RIFF".getBytes("US-ASCII"));
            o.write(intLE(36L + data.length));
            o.write("WAVEfmt ".getBytes("US-ASCII"));
            o.write(intLE(16));
            o.write(shortLE((short) 1));
            o.write(shortLE((short) 1));
            o.write(intLE(TARGET_RATE));
            o.write(intLE(TARGET_RATE * 2L));
            o.write(shortLE((short) 2));
            o.write(shortLE((short) 16));
            o.write("data".getBytes("US-ASCII"));
            o.write(intLE(data.length));
            o.write(data);
        } finally {
            o.close();
        }
        return f;
    }

    private static byte[] intLE(long v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff), (byte) ((v >> 16) & 0xff), (byte) ((v >> 24) & 0xff)};
    }

    private static byte[] shortLE(short v) {
        return new byte[]{(byte) (v & 0xff), (byte) ((v >> 8) & 0xff)};
    }
}
