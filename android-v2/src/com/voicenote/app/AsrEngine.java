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
import java.util.ArrayList;
import java.util.List;

/**
 * 端上语音识别引擎：sherpa-onnx + SenseVoice（离线）+ Silero VAD 自动断句。
 * 模型文件放在 App 外部私有目录 models/sense-voice/ 下。
 */
public class AsrEngine {

    public static final int SAMPLE_RATE = 16000;
    public static final int VAD_WINDOW = 512; // 32ms @16k，Silero 要求
    public static final String[] MODEL_FILES = {"model.int8.onnx", "tokens.txt", "silero_vad.onnx", "speaker_campplus.onnx"};

    public interface Listener {
        /** 每识别完一句回调一次（已在后台线程） */
        void onSentence(String text);

        /** 带说话人归属的版本：tag 为 main（主讲人）、other（其他人）或 mixed（两人同时在说） */
        default void onSentenceTagged(String text, String tag, int speakers, float mainShare) {
            onSentence(text);
        }

        /** 再带段序号，结束时可据此重聚类改标签 */
        default void onSentenceTagged(String text, String tag, int speakers, float mainShare, int seq) {
            onSentenceTagged(text, tag, speakers, mainShare);
        }

        void onError(String message);
    }

    private OfflineRecognizer recognizer;
    private Vad vad;
    private SpeakerGate gate;
    /** 最近一句的说话人统计，服务层读来给界面显示 */
    public volatile int speakers = 1;
    public volatile float mainShare = 1f;
    /** 语音段序号，从 0 递增，用于结束重聚类时对齐句子 */
    private int segSeq = 0;
    /** 上一句识别出的文本，用于内容连贯性校正（同一人继续说话） */
    private String lastCleanText = "";
    /** 连续判为语音的帧数（32ms/帧），用于兜底强切 */
    private int pendFrames = 0;
    private static final int MAX_SPEECH_FRAMES = 1875; // ≈60 秒
    private final File modelDir;
    private final android.content.res.AssetManager assets;

    public AsrEngine(Context ctx) {
        this.modelDir = new File(ctx.getFilesDir(), "models/sense-voice");
        this.assets = ctx.getAssets();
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
                // 60 秒上限：长讲话尽量在自然停顿处断句（minSilence 0.35s），避免硬切在词中间；
                // 说话人变化由 SpeakerGate.findChangePoint 单独切分，阈值放宽可捕获更轻的其他人声
                new SileroVadModelConfig(vadModel, 0.35f, 0.35f, 0.25f, VAD_WINDOW, 60.0f),
                new TenVadModelConfig("", 0.5f, 0.25f, 0.25f, 256, 60.0f),
                SAMPLE_RATE, 1, "cpu", false);
        vad = new Vad(null, vadConfig);

        // 说话人闸门：模型缺失时降级为"全部按主讲人处理"，不影响识别本身
        try {
            File spk = new File(modelDir, "speaker_campplus.onnx");
            android.util.Log.i("VNSPK", "模型存在=" + spk.exists() + " 字节=" + spk.length());
            if (spk.exists() && spk.length() > 0) {
                gate = new SpeakerGate();
                gate.init(spk.getAbsolutePath());
                android.util.Log.i("VNSPK", "闸门可用=" + gate.ready());
            }
        } catch (Throwable t) {
            android.util.Log.e("VNSPK", "闸门初始化失败: " + t);
            gate = null;
        }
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
            float[] samples = seg.getSamples();
            // 一段里可能有两次换人：老师讲到一半学生插话。先找换人点，切开分别识别，
            // 否则整段文本会是两个人内容的混合（「小一般用3乘3太小，看不到实用」）。
            int cut = -1;
            if (gate != null && samples.length > 6 * 16000) {
                try {
                    cut = gate.findChangePoint(samples);
                } catch (Throwable ignore) {
                }
            }
            if (cut > 0 && cut < samples.length - 1) {
                float[] a = java.util.Arrays.copyOfRange(samples, 0, cut);
                float[] b = java.util.Arrays.copyOfRange(samples, cut, samples.length);
                vad.pop();
                emit(a, l);
                emit(b, l);
            } else {
                vad.pop();
                emit(samples, l);
            }
        }
    }

    /** 识别一段音频、判说话人、回调 */
    private void emit(float[] samples, Listener l) {
        int seq = segSeq++;
        String text = recognize(samples);
        String clean = text == null ? "" : text.trim();
        String tag = SpeakerGate.MAIN;
        SpeakerGate.Result sr = null;
        if (gate != null) {
            try {
                sr = gate.label(samples, seq, clean.isEmpty() ? 0f : RoleJudge.score(clean));
                tag = sr.tag;
                speakers = sr.speakers;
                mainShare = sr.mainShare;
            } catch (Throwable t) {
                android.util.Log.e("VNSPK", "判说话人出错: " + t);
            }
        }
        // 段里有「和主讲明显不像」的区间：那里极可能是别人在说话。
        // 单独识别这些区间记成其他人，并把它们从主讲音频里抠掉再识别一遍，
        // 否则 ASR 会把两个人的话合成一句（「小一般用3乘3太小」就是这么来的）。
        if (sr != null && !sr.otherSpans.isEmpty() && samples.length >= 3 * 16000) {
            List<int[]> spans = mergeSpans(sr.otherSpans, samples.length);
            List<int[]> maskSpans = new ArrayList<>();
            int cutOut = 0;
            for (int[] sp : spans) {
                float[] sub = java.util.Arrays.copyOfRange(samples, sp[0], sp[1]);
                if (sub.length < 8000) continue;
                String ot = recognize(sub);
                if (ot == null || ot.trim().length() < 2) continue;
                String otText = ot.trim();
                // 内容/连贯性复核：声纹切出来的片段如果不像其他人（如本来就是讲师的课），不抠掉
                String otTag = fuse(SpeakerGate.OTHER, otText, lastCleanText);
                android.util.Log.i("VNSPK", "候选插话 " + sp[0] + "-" + sp[1] + " → [" + otTag + "] " + otText);
                if (SpeakerGate.MAIN.equals(otTag)) {
                    // 留给主片段整体识别，保持上下文完整（避免抠洞后识别变差）
                    continue;
                }
                cutOut++;
                // seq 用 -1：这几句是从主讲音频里切出来的，结束时不要被重聚类改写
                l.onSentenceTagged(otText, otTag, Math.max(2, speakers), mainShare, -1);
                maskSpans.add(sp);
            }
            if (cutOut > 0) {
                float[] masked = samples.clone();
                for (int[] sp : maskSpans) mask(masked, sp[0], sp[1]);
                String t2 = recognize(masked);
                if (t2 != null && t2.trim().length() >= 2) clean = t2.trim();
                // 别人的话已经被抠出去单独记了。插话占的比例大时，这段的主讲句里仍可能带着对方半句，
                // 宁可不进要点（标成重叠），也不要污染笔记；占比小就当纯主讲。
                tag = sr.otherRatio >= 0.20f ? SpeakerGate.MIXED : SpeakerGate.MAIN;
            } else {
                // 声纹标出的候选插话内容都不像其他人：这段按主讲处理
                tag = SpeakerGate.MAIN;
            }
        }
        if (!clean.isEmpty()) {
            // 声纹给一个判断，内容（连贯性 + 内容词）再校正一次：
            // 明显在讲课的不算插话，明显在提问的不算主讲，且与上一句连贯的倾向同一人
            String finalTag = fuse(tag, clean, lastCleanText);
            l.onSentenceTagged(clean, finalTag, speakers, mainShare, seq);
            lastCleanText = clean;
        }
    }

    /** 把区间做成两端淡出后置零，ASR 就不会再去认那几句别人的话 */
    private static void mask(float[] a, int from, int to) {
        int fade = 1600;
        for (int i = Math.max(0, from); i < Math.min(a.length, to); i++) {
            float g = 1f;
            if (i - from < fade) g = (i - from) / (float) fade;
            else if (to - i < fade) g = (to - i) / (float) fade;
            a[i] = a[i] * g;
        }
    }

    private static List<int[]> mergeSpans(List<int[]> in, int len) {
        List<int[]> s = new ArrayList<>(in);
        for (int i = 1; i < s.size(); i++) {
            int[] k = s.get(i);
            int j = i - 1;
            while (j >= 0 && s.get(j)[0] > k[0]) {
                s.set(j + 1, s.get(j));
                j--;
            }
            s.set(j + 1, k);
        }
        List<int[]> out = new ArrayList<>();
        for (int[] x : s) {
            int a = Math.max(0, x[0]);
            int b = Math.min(len, x[1]);
            if (b - a < 4000) continue;
            if (!out.isEmpty() && a <= out.get(out.size() - 1)[1]) {
                out.get(out.size() - 1)[1] = Math.max(out.get(out.size() - 1)[1], b);
            } else {
                out.add(new int[]{a, b});
            }
        }
        return out;
    }

    /** 声纹 + 内容 + 连贯性 三路合并：这个录音环境下声纹并不可靠，内容判据主导 */
    static String fuse(String acou, String text, String prevText) {
        float cs = RoleJudge.score(text);
        float cont = RoleJudge.continuityScore(prevText, text);
        if (SpeakerGate.MIXED.equals(acou)) {
            // 重叠段里内容明显是讲课（或与上一句连贯），按主讲处理，别整段丢掉
            if (cs >= 0.75f) return SpeakerGate.MAIN;
            if (cont >= 0.6f && cs > -0.5f) return SpeakerGate.MAIN;
            return acou;
        }
        if (SpeakerGate.OTHER.equals(acou)) {
            // 声纹容易误判：内容不像「其他人」（提问/应答/闲聊）时，按主讲处理
            if (cs > -0.5f) return SpeakerGate.MAIN;
            if (cont >= 0.6f) return SpeakerGate.MAIN;
            return acou;
        }
        // acou == MAIN
        // 内容明显是提问/应答，改为其他人（除非跟上一句高度连贯，可能是自问自答）
        if (cs <= -1.0f && cont < 0.6f) return SpeakerGate.OTHER;
        return acou;
    }

    /** 录音结束时做全局重聚类，返回 段序号 → 最终标签 */
    public java.util.Map<Integer, String> finalizeSpeakers() {
        if (gate == null) return java.util.Collections.emptyMap();
        try {
            return gate.recluster();
        } catch (Throwable t) {
            return java.util.Collections.emptyMap();
        }
    }

    public float finalShare() {
        return gate == null ? mainShare : gate.finalShare();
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
        if (gate != null) { gate.release(); gate = null; }
    }
}
