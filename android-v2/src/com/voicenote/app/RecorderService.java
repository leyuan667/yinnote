package com.voicenote.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * 前台服务：锁屏 / 切后台时继续录音并端上识别（网课挂机场景）。
 */
public class RecorderService extends Service {

    public static final String ACTION_START = "com.voicenote.app.START";
    public static final String ACTION_STOP = "com.voicenote.app.STOP";
    private static final String CHANNEL_ID = "vn-recording";
    private static final int NOTI_ID = 20260101;

    private WavRecorder recorder;
    private AsrEngine engine;
    private Thread worker;
    private final ArrayBlockingQueue<float[]> queue = new ArrayBlockingQueue<>(4000);
    private PowerManager.WakeLock wakeLock;
    private volatile boolean stopping = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording("用户停止");
            return START_NOT_STICKY;
        }
        startRecording();
        return START_NOT_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "录音", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("录音与端上识别进行中");
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, piFlags);

        Intent stop = new Intent(this, RecorderService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop, piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("拾音笔记 · 正在录音")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "停止", stopPi).build())
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTI_ID, buildNotification(text));
    }

    private void startRecording() {
        if (RecorderBus.recording) {
            RecorderBus.state("已在录音中");
            return;
        }
        createChannel();

        Notification n = buildNotification("准备中…");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTI_ID, n);
        } else {
            startForeground(NOTI_ID, n);
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceNote::rec");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(6 * 60 * 60 * 1000L); // 最长 6 小时，防跑飞

        RecorderBus.reset();
        RecorderBus.recording = true;
        stopping = false;

        engine = new AsrEngine(this);

        RecorderBus.state("正在准备离线模型…");
        new Thread(() -> {
            try {
                AsrEngine.ensureModel(RecorderService.this, pct -> {
                    RecorderBus.state("准备离线模型 " + pct + "%");
                    if (pct % 20 == 0) updateNotification("首次启动，准备离线模型 " + pct + "%");
                });
                RecorderBus.state("正在加载模型…");
                long t0 = System.currentTimeMillis();
                engine.init();
                RecorderBus.state("模型就绪 " + (System.currentTimeMillis() - t0) + "ms，开始录音");
            } catch (Throwable t) {
                fail("模型加载失败：" + t);
                return;
            }
            startCapture();
            startWorker();
            updateNotification("录音中 · 已识别 0 句，可锁屏/切后台");
        }, "vn-init").start();
    }

    private void startCapture() {
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(new Date());
        File f = new File(getFilesDir(), "recordings/" + ts + ".wav");
        recorder = new WavRecorder();
        try {
            recorder.start(f, AsrEngine.SAMPLE_RATE, new WavRecorder.FrameListener() {
                @Override
                public void onFrame(float[] samples) {
                    if (!queue.offer(samples)) {
                        queue.poll();
                        queue.offer(samples);
                    }
                }

                @Override
                public void onStart() {
                }
            });
        } catch (Throwable t) {
            fail("录音启动失败：" + t);
        }
    }

    private void startWorker() {
        worker = new Thread(() -> {
            AsrEngine.Listener l = new AsrEngine.Listener() {
                @Override
                public void onSentence(String text) {
                    RecorderBus.append(text);
                }

                @Override
                public void onSentenceTagged(String text, String tag, int speakers, float mainShare, int seq) {
                    RecorderBus.append(text, tag, speakers, mainShare, seq);
                    updateNotification("录音中 · 已识别 " + RecorderBus.sentenceCount + " 句"
                            + (speakers > 1 ? " · " + speakers + " 个说话人" : ""));
                }

                @Override
                public void onError(String message) {
                    RecorderBus.lastError = message;
                    RecorderBus.state(message);
                }
            };
            int frames = 0;
            float peak = 0f;
            long sum = 0;
            while (true) {
                try {
                    float[] frame = queue.take();
                    if (frame.length == 0) break;
                    engine.feed(frame, l);
                    for (float v : frame) {
                        float a = Math.abs(v);
                        if (a > peak) peak = a;
                        sum += (long) (a * 1000);
                    }
                    frames++;
                    if (frames % 32 == 0) { // 每约 1 秒打一次电平
                        android.util.Log.i("VN", "amp peak=" + String.format(Locale.US, "%.4f", peak)
                                + " avg=" + (sum / (32 * frame.length)));
                        RecorderBus.peak = peak;
                        peak = 0f;
                        sum = 0;
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    RecorderBus.lastError = "识别线程异常：" + t;
                }
            }
        }, "vn-asr");
        worker.start();
    }

    private void fail(String msg) {
        RecorderBus.lastError = msg;
        RecorderBus.state(msg);
        RecorderBus.recording = false;
        RecorderBus.done(null, msg);
        stopSelf();
    }

    private synchronized void stopRecording(String reason) {
        if (stopping) return;
        stopping = true;
        RecorderBus.recording = false;
        RecorderBus.state("正在收尾…");
        updateNotification("收尾中…");
        new Thread(() -> {
            if (recorder != null) recorder.stop();
            queue.offer(new float[0]);
            try {
                if (worker != null) worker.join(90000);
            } catch (InterruptedException ignore) {
            }
            if (engine != null) {
                engine.flush(new AsrEngine.Listener() {
                    @Override
                    public void onSentence(String text) {
                        RecorderBus.append(text);
                    }

                    @Override
                    public void onSentenceTagged(String text, String tag, int speakers, float mainShare, int seq) {
                        RecorderBus.append(text, tag, speakers, mainShare, seq);
                    }

                    @Override
                    public void onError(String message) {
                        RecorderBus.lastError = message;
                    }
                });
                // 用整段录音做一次全局重聚类，修正开头把学生当成主讲的误判
                try {
                    java.util.Map<Integer, String> tags = engine.finalizeSpeakers();
                    if (tags != null && !tags.isEmpty()) {
                        RecorderBus.retag(tags, engine.finalShare());
                    }
                } catch (Throwable ignore) {
                }
                engine.release();
            }
            File f = recorder == null ? null : recorder.getFile();
            RecorderBus.done(f == null ? null : f.getAbsolutePath(), RecorderBus.lastError);
            releaseWake();
            stopForeground(true);
            stopSelf();
        }, "vn-stop").start();
    }

    /**
     * 导入已有音频：和录音走同一套端上识别 + 说话人区分，完全不依赖电脑服务。
     * 完成后 RecorderBus.done(...) 会把结果交给网页生成笔记。
     */
    static void importFile(final android.content.Context ctx, final File src, final Runnable onDone) {
        new Thread(() -> {
            try {
                RecorderBus.reset();
                RecorderBus.recording = true;
                RecorderBus.state("正在解码音频…");
                float[] pcm = AudioImport.decode(src);
                int peak = 0;
                for (float v : pcm) {
                    int a = (int) (Math.abs(v) * 1000);
                    if (a > peak) peak = a;
                }
                android.util.Log.i("VNSPK", "导入解码：样本=" + pcm.length + " 峰值千分=" + peak);
                File wav = AudioImport.writeWav(new File(ctx.getCacheDir(), "imported"),
                        "import-" + System.currentTimeMillis() + ".wav", pcm);
                RecorderBus.state("正在准备离线模型…");
                AsrEngine.ensureModel(ctx, pct -> RecorderBus.state("准备离线模型 " + pct + "%"));
                RecorderBus.state("正在加载模型…");
                AsrEngine engine = new AsrEngine(ctx);
                engine.init();
                AsrEngine.Listener l = new AsrEngine.Listener() {
                    @Override
                    public void onSentence(String text) {
                        RecorderBus.append(text);
                    }

                    @Override
                    public void onSentenceTagged(String text, String tag, int speakers, float mainShare, int seq) {
                        RecorderBus.append(text, tag, speakers, mainShare, seq);
                    }

                    @Override
                    public void onError(String message) {
                        RecorderBus.lastError = message;
                    }
                };
                int step = 512;
                for (int i = 0; i + step <= pcm.length; i += step) {
                    float[] f = new float[step];
                    System.arraycopy(pcm, i, f, 0, step);
                    engine.feed(f, l);
                }
                engine.flush(l);
                try {
                    java.util.Map<Integer, String> tags = engine.finalizeSpeakers();
                    if (tags != null && !tags.isEmpty()) {
                        RecorderBus.retag(tags, engine.finalShare());
                    }
                } catch (Throwable ignore) {
                }
                engine.release();
                RecorderBus.recording = false;
                RecorderBus.done(wav.getAbsolutePath(), RecorderBus.lastError);
            } catch (Throwable t) {
                RecorderBus.recording = false;
                RecorderBus.lastError = "导入识别失败：" + t;
                RecorderBus.done(null, RecorderBus.lastError);
            } finally {
                if (onDone != null) onDone.run();
            }
        }, "vn-import").start();
    }

    private void releaseWake() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignore) {
        }
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        if (RecorderBus.recording) RecorderBus.recording = false;
        releaseWake();
        super.onDestroy();
    }
}
