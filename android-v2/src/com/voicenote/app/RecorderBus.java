package com.voicenote.app;

/**
 * 录音服务与界面之间的极简通信总线（同进程，静态引用）。
 */
public class RecorderBus {

    public interface Sink {
        /** 又识别出一句 */
        void onSentence(String fullText, int count);

        /** 状态变化，如「加载模型…」「录音中」 */
        void onState(String state);

        /** 结束（成功或失败） */
        void onDone(String fullText, String wavPath, String error);
    }

    public static volatile Sink sink;
    public static volatile boolean recording = false;
    public static volatile String fullText = "";
    public static volatile int sentenceCount = 0;
    public static volatile String lastError = "";
    /** 最近一秒的峰值电平（0~1），用于诊断麦克风是否有声 */
    public static volatile float peak = 0f;

    public static void reset() {
        fullText = "";
        sentenceCount = 0;
        lastError = "";
    }

    public static synchronized void append(String text) {
        if (text == null || text.trim().isEmpty()) return;
        fullText = fullText + text.trim() + "\n";
        sentenceCount++;
        Sink s = sink;
        if (s != null) {
            try {
                s.onSentence(fullText, sentenceCount);
            } catch (Throwable ignore) {
            }
        }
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
