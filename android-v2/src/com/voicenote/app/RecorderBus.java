package com.voicenote.app;

import java.util.Map;

/**
 * 录音服务与界面之间的极简通信总线（同进程，静态引用）。
 *
 * 转写分三条流：
 *  - fullText：主讲人说的话，进笔记正文与要点；
 *  - otherText：其他人说的话（学生提问、旁边的人），单独存放，不污染要点；
 *  - mixedText：两个人同时在说（重叠）的句子，内容和主讲混在一起，只单独提示。
 */
public class RecorderBus {

    public interface Sink {
        /** 又识别出一句（主讲人） */
        void onSentence(String fullText, int count);

        /** 其他人说话了（otherText 是全量，speakers 是识别到的人数，mainShare 是主讲时长占比） */
        default void onOther(String otherText, int speakers, float mainShare) {
        }

        /** 状态变化，如「加载模型…」「录音中」 */
        void onState(String state);

        /** 结束（成功或失败） */
        void onDone(String fullText, String wavPath, String error);
    }

    public static volatile Sink sink;
    public static volatile boolean recording = false;
    /** 主讲人转写 */
    public static volatile String fullText = "";
    /** 其他人/杂音里的语音 */
    public static volatile String otherText = "";
    /** 重叠说话（两个人同时说）的句子 */
    public static volatile String mixedText = "";
    public static volatile int sentenceCount = 0;
    public static volatile int speakers = 1;
    public static volatile float mainShare = 1f;
    public static volatile String lastError = "";
    /** 录音起点，句子时间戳相对它算 */
    public static volatile long startedAt = 0L;
    /** 最近一秒的峰值电平（0~1），用于诊断麦克风是否有声 */
    public static volatile float peak = 0f;

    /** 一句话：谁说、第几秒、说了什么。前端用它把提问和回应配对做对比。 */
    public static class Line {
        public String tag;
        public int ms;
        public String text;
        /** 对应识别段的序号，结束重聚类时用来改标签 */
        public int seq = -1;
    }

    private static final java.util.ArrayList<Line> lines = new java.util.ArrayList<>();

    public static void reset() {
        fullText = "";
        otherText = "";
        mixedText = "";
        sentenceCount = 0;
        speakers = 1;
        mainShare = 1f;
        lastError = "";
        startedAt = System.currentTimeMillis();
        synchronized (lines) {
            lines.clear();
        }
    }

    public static synchronized void append(String text) {
        append(text, SpeakerGate.MAIN, 1, 1f, -1);
    }

    public static synchronized void append(String text, String tag, int spk, float share) {
        append(text, tag, spk, share, -1);
    }

    public static synchronized void append(String text, String tag, int spk, float share, int seq) {
        if (text == null || text.trim().isEmpty()) return;
        speakers = Math.max(1, spk);
        mainShare = share;
        String clean = text.trim();
        String t = tag == null ? SpeakerGate.MAIN : tag;
        if (SpeakerGate.OTHER.equals(t)) {
            otherText = otherText + clean + "\n";
        } else if (SpeakerGate.MIXED.equals(t)) {
            mixedText = mixedText + clean + "\n";
        } else {
            t = SpeakerGate.MAIN;
            fullText = fullText + clean + "\n";
        }
        if (startedAt <= 0) startedAt = System.currentTimeMillis();
        Line ln = new Line();
        ln.tag = t;
        ln.ms = (int) (System.currentTimeMillis() - startedAt);
        ln.text = clean;
        ln.seq = seq;
        synchronized (lines) {
            if (lines.size() < 4000) lines.add(ln);
        }
        if (SpeakerGate.MAIN.equals(t)) sentenceCount++;
        Sink s = sink;
        if (s != null) {
            try {
                if (SpeakerGate.OTHER.equals(t)) s.onOther(otherText, speakers, mainShare);
                else if (!SpeakerGate.MIXED.equals(t)) s.onSentence(fullText, sentenceCount);
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 录音结束时用全局重聚类的结果改写所有句子标签，重拼三条流。
     * 这一段是为了修正「开头几句把学生当成主讲」这类早期误判。
     */
    public static synchronized void retag(Map<Integer, String> tags) {
        retag(tags, -1f);
    }

    public static synchronized void retag(Map<Integer, String> tags, float share) {
        if (tags == null || tags.isEmpty()) return;
        StringBuilder main = new StringBuilder();
        StringBuilder other = new StringBuilder();
        StringBuilder mixed = new StringBuilder();
        int mainCount = 0;
        boolean hasOther = false;
        synchronized (lines) {
            for (Line ln : lines) {
                if (ln.seq >= 0) {
                    String t = tags.get(ln.seq);
                    // 标成「重叠」的句子有段内窗相似度分裂的硬证据（两人同时在说），
                    // 这类证据跟全局聚类无关，不能被重聚类一句话改回主讲，否则混句又回笔记里了
                    if (t != null && !SpeakerGate.MIXED.equals(ln.tag)) ln.tag = t;
                }
                if (SpeakerGate.MIXED.equals(ln.tag)) {
                    mixed.append(ln.text).append('\n');
                } else if (SpeakerGate.OTHER.equals(ln.tag)) {
                    other.append(ln.text).append('\n');
                    hasOther = true;
                } else {
                    main.append(ln.text).append('\n');
                    mainCount++;
                }
            }
        }
        fullText = main.toString();
        otherText = other.toString();
        mixedText = mixed.toString();
        sentenceCount = mainCount;
        int spk = 1;
        if (hasOther) spk++;
        if (mixed.length() > 0) spk++;
        speakers = Math.min(spk, 4);
        if (share > 0f) {
            mainShare = share;
        } else if (fullText.length() > 0) {
            mainShare = Math.max(0.05f, (float) mainCount / Math.max(1, mainCount + (hasOther ? 1 : 0) + (mixed.length() > 0 ? 1 : 0)));
        }
    }

    /** 句子流水，JSON 数组：[{"t":秒,"tag":"main|other|mixed","text":"…"}] */
    public static String linesJson() {
        org.json.JSONArray arr = new org.json.JSONArray();
        synchronized (lines) {
            for (Line ln : lines) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("t", ln.ms / 1000.0);
                    o.put("tag", ln.tag);
                    o.put("text", ln.text);
                    o.put("ov", SpeakerGate.MIXED.equals(ln.tag));
                    arr.put(o);
                } catch (Throwable ignore) {
                }
            }
        }
        return arr.toString();
    }

    public static void state(String s) {
        Sink sk = sink;
        if (sk != null) {
            try {
                sk.onState(s);
            } catch (Throwable ignore) {
            }
        }
    }

    public static void done(String wavPath, String err) {
        Sink sk = sink;
        if (sk != null) {
            try {
                sk.onDone(fullText, wavPath, err);
            } catch (Throwable ignore) {
            }
        }
    }
}
