package com.voicenote.app;

import android.content.Context;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig;
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.TenVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.File;

/**
 * 端上语音识别引擎：sherpa-onnx + SenseVoice（离线）+ Silero VAD 自动断句。
 * 模型文件放在 App 外部私有目录 models/sense-voice/ 下。
 */
public class AsrEngine {

    public static final int SAMPLE_RATE = 16000;
    public static final int VAD_WINDOW = 512; // 32ms @16k，Silero 要求
    public static final String[] MODEL_FILES = {"model.int8.onnx", "tokens.txt", "silero_vad.onnx"};

    public interface Listener {
        /** 每识别完一句回调一次（已在后台线程） */
        void onSentence(String text);
        void onError(String message);
    }

    private OfflineRecognizer recognizer;
    private Vad vad;
    /** 连续判为语音的帧数（32ms/帧），用于兜底强切 */
    private int pendFrames = 0;
    private static final int MAX_SPEECH_FRAMES = 500; // ≈16 秒
    private final File modelDir;
    private final android.content.res.AssetManager assets;

    public AsrEngine(Context ctx) {
        this.modelDir = new File(ctx.getFilesDir(), "models/sense-voice");
        this.assets = ctx.getAssets();
    }

    /** 模型是否已就位，返回缺失文件名，全部就位返回 null */
    public String missingModel() {
        return missing(modelDir);
    }

    private static String missing(File dir) {
        for (String n : MODEL_FILES) {
            File f = new File(dir, n);
            if (!f.exists() || f.length() == 0) return n;
        }
        return null;
    }

    public interface Progress {
        void onProgress(int percent);
    }

    private static final Object MODEL_LOCK = new Object();

    /**
     * 首启自解包：把 APK 里 assets/models/sense-voice/ 下的模型拷到应用私有目录。
     * 已存在则直接返回，重复调用安全（内部加锁）。
     */
    public static void ensureModel(Context ctx, Progress p) throws Exception {
        File dir = new File(ctx.getFilesDir(), "models/sense-voice");
        synchronized (MODEL_LOCK) {
            if (missing(dir) == null) {
                if (p != null) p.onProgress(100);
                return;
            }
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建模型目录");
            android.content.res.AssetManager am = ctx.getAssets();

            long total = 0;
            for (String n : MODEL_FILES) total += assetLength(am, "models/sense-voice/" + n);
            long copied = 0;
            byte[] buf = new byte[256 * 1024];

            for (String n : MODEL_FILES) {
                File dst = new File(dir, n);
                if (dst.exists() && dst.length() > 0) continue;
                String asset = "models/sense-voice/" + n;
                java.io.InputStream in;
                try {
                    in = am.open(asset);
                } catch (Exception e) {
                    throw new Exception("安装包里缺少模型：" + n);
                }
                File tmp = new File(dir, n + ".part");
                java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                try {
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        out.write(buf, 0, r);
                        copied += r;
                        // 拿不到总长度时退化成"按已拷贝字节数"给个粗略进度，但绝不因此判定文件缺失
                        if (p != null && total > 0) p.onProgress((int) (copied * 100 / total));
                    }
                    out.getFD().sync();
                } finally {
                    try { in.close(); } catch (Exception ignore) { }
                    try { out.close(); } catch (Exception ignore) { }
                }
                if (!tmp.renameTo(dst)) throw new Exception("模型落盘失败：" + n);
            }
            if (missing(dir) != null) throw new Exception("模型解包不完整");
            if (p != null) p.onProgress(100);
        }
    }

    private static long assetLength(android.content.res.AssetManager am, String name) {
        android.content.res.AssetFileDescriptor fd = null;
        try {
            fd = am.openFd(name);
            return fd.getLength();
        } catch (Exception e) {
            return 0; // assets 被压缩时拿不到长度，回调进度会退化为按文件计
        } finally {
            if (fd != null) try { fd.close(); } catch (Exception ignore) { }
        }
    }

    public File getModelDir() {
        return modelDir;
    }

    public void init() {
        if (recognizer != null) return;
        String model = new File(modelDir, "model.int8.onnx").getAbsolutePath();
        String tokens = new File(modelDir, "tokens.txt").getAbsolutePath();
        String vadModel = new File(modelDir, "silero_vad.onnx").getAbsolutePath();

        QnnConfig noQnn = new QnnConfig("", "", "");

        OfflineModelConfig modelConfig = new OfflineModelConfig(
                new OfflineTransducerModelConfig("", "", ""),
                new OfflineParaformerModelConfig(""),
                new OfflineWhisperModelConfig("", "", "", "", -1),
                new OfflineFireRedAsrModelConfig("", ""),
                new OfflineMoonshineModelConfig("", "", "", ""),
                new OfflineNemoEncDecCtcModelConfig(""),
                new OfflineSenseVoiceModelConfig(model, "zh", true, noQnn),
                new OfflineDolphinModelConfig(""),
                new OfflineZipformerCtcModelConfig("", noQnn),
                new OfflineWenetCtcModelConfig(""),
                new OfflineOmnilingualAsrCtcModelConfig(""),
                new OfflineCanaryModelConfig("", "", "", "", true),
                "",         // teleSpeech
                2,          // numThreads
                false,      // debug
                "cpu",      // provider
                "",         // modelType
                tokens,     // tokens.txt
                "",         // modelingUnit
                "");        // bpeVocab

        OfflineRecognizerConfig cfg = new OfflineRecognizerConfig(
                new FeatureConfig(SAMPLE_RATE, 80, 0.0f),
                modelConfig,
                new HomophoneReplacerConfig("", "", ""),
                "greedy_search",
                4,
                "",
                1.5f,
                "",
                "",
                0.0f);

        recognizer = new OfflineRecognizer(null, cfg);

        VadModelConfig vadConfig = new VadModelConfig(
                new SileroVadModelConfig(vadModel, 0.4f, 0.5f, 0.25f, VAD_WINDOW, 20.0f),
                new TenVadModelConfig("", 0.5f, 0.25f, 0.25f, 256, 20.0f),
                SAMPLE_RATE, 1, "cpu", false);
        vad = new Vad(null, vadConfig);
    }

    /** 喂 32ms 一帧的音频，内部自动断句并识别 */
    public void feed(float[] frame, Listener l) {
        try {
            vad.acceptWaveform(frame);
            drain(l);
            // 兜底：连续讲课没有静音时 VAD 不肯切句，按累计语音时长强切，避免整段只有一句或丢句
            if (vad.isSpeechDetected()) {
                pendFrames++;
                if (pendFrames >= MAX_SPEECH_FRAMES) {
                    vad.flush();
                    drain(l);
                    pendFrames = 0;
                }
            } else {
                pendFrames = 0;
            }
        } catch (Throwable t) {
            l.onError("识别出错：" + t);
        }
    }

    private void drain(Listener l) {
        while (!vad.empty()) {
            SpeechSegment seg = vad.front();
            String text = recognize(seg.getSamples());
            vad.pop();
            if (text != null && !text.trim().isEmpty()) l.onSentence(text.trim());
        }
    }

    public String recognize(float[] samples) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            recognizer.decode(stream);
            OfflineRecognizerResult r = recognizer.getResult(stream);
            return r.getText();
        } finally {
            stream.release();
        }
    }

    /** 结束录音时让 VAD 把残留的尾段吐出来并识别 */
    public void flush(Listener l) {
        try {
            vad.flush();
            drain(l);
        } catch (Throwable t) {
            l.onError("收尾出错：" + t);
        }
    }

    public void release() {
        if (vad != null) { vad.release(); vad = null; }
        if (recognizer != null) { recognizer.release(); recognizer = null; }
    }
}
