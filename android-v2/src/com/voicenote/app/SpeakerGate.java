package com.voicenote.app;

import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 说话人闸门：判断每一句是谁在说，并识别「两个人同时在说」的重叠段。
 *
 * 为什么不能只对整个语音段抽一个声纹：老师在讲、学生同时在插话时，VAD 给出的
 * 一段音频里混着两个声音，整段声纹会变成两人的平均向量，既像老师又像学生，
 * 结果就是插话被当作主讲混进笔记。
 *
 * 这里改成「多子窗投票」：
 *  1. 长段切成若干 1.2 秒子窗，每个子窗单独抽声纹，各自投票给最像的簇；
 *  2. 票数分散（同时有主讲簇和其他簇的票）→ 判定为重叠段（overlap），
 *     这种句子不进要点，单独归到「重叠说话」里，避免污染笔记；
 *  3. 只有干净段才更新簇质心，混合段不参与，防止学生把主讲簇一点点带偏。
 *
 * 录音结束再跑一次全局重聚类（recluster），用整段录音的时长分布定主讲，
 * 修正录音刚开始时（可能第一句是学生说的）误判。
 */
public class SpeakerGate {

    public static final String MAIN = "main";
    public static final String OTHER = "other";
    /** 一段里同时有两个人说话 */
    public static final String MIXED = "mixed";

    /** 段级归属阈值：实测同一个人不同句子的余弦相似度只有 0.50~0.85，不同人 0.2~0.4 */
    private static final float SAME_THRESHOLD = 0.45f;
    /** 子窗归属阈值：子窗只有 1 秒，声纹方差更大 */
    private static final float WIN_THRESHOLD = 0.42f;
    /** 最多记几个声音 */
    private static final int MAX_CLUSTERS = 4;
    /** 太短的段不抽声纹，沿用上一句 */
    private static final float MIN_SECONDS = 0.8f;
    /** 子窗长度 / 最多几窗 */
    private static final float WIN_SECONDS = 1.2f;
    private static final int MAX_WINDOWS = 4;
    /** 子窗里出现别的簇的票数占比超过这个值，就判重叠 */
    private static final float OVERLAP_VOTE = 0.34f;
    /** 有子窗与主讲簇的相似度掉到「段相似度」的这个比例以下，说明这段时间换人/插话 */
    private static final float DROP_RATIO = 0.55f;
    /** 低于这个音量的子窗视为静音，不参与声纹判定 */
    private static final float MIN_WIN_RMS = 0.012f;

    public static class Result {
        public String tag = MAIN;
        public boolean isMain = true;
        /** 段落在哪个簇 */
        public int cluster = 0;
        /** 已出现的说话人数 */
        public int speakers = 1;
        /** 与最相似簇的余弦相似度 */
        public float similarity = 0f;
        /** 主讲人累计时长占比 0~1 */
        public float mainShare = 1f;
        /** 段太短，标签沿用上一句 */
        public boolean inherited = false;
        /** 这段里同时有两个人说话 */
        public boolean overlap = false;
        /** 段序号，全局重聚类时对齐用 */
        public int seq = -1;
        /** 段内与主讲明显不像的区间（样本下标），疑为别人插话，需要单独识别 */
        public final java.util.List<int[]> otherSpans = new java.util.ArrayList<>();
        /** 段内被判为别人插话的窗占比 0~1 */
        public float otherRatio = 0f;
    }

    /** 一段录音里的一个语音段，留着结束后重聚类 */
    private static class Seg {
        int seq;
        float[] emb;
        float seconds;
        int cluster;
        boolean overlap;
        int mainVotes;
        int totalVotes;
        String tag = MAIN;
        float content;
    }

    private SpeakerEmbeddingExtractor extractor;
    private final ArrayList<float[]> centroids = new ArrayList<>();
    private final ArrayList<Double> durations = new ArrayList<>();
    private final ArrayList<Seg> segs = new ArrayList<>();
    private int mainCluster = -1;
    private String lastTag = MAIN;
    /** 全局重聚类后的覆盖结果 */
    private Map<Integer, String> finalTags = null;
    /** 重聚类后主讲人的时长占比 */
    private float finalShare = 1f;

    public void init(String modelPath) {
        if (extractor != null) return;
        extractor = new SpeakerEmbeddingExtractor(null,
                new SpeakerEmbeddingExtractorConfig(modelPath, 1, false, "cpu"));
    }

    public boolean ready() {
        return extractor != null;
    }

    public Result label(float[] samples) {
        return label(samples, -1, 0f);
    }

    public Result label(float[] samples, int seq) {
        return label(samples, seq, 0f);
    }

    /**
     * @param content 这句话的内容分（RoleJudge），正数像主讲、负数像其他人；结束时用来校正声纹
     */
    public Result label(float[] samples, int seq, float content) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        r.seq = seq;
        float seconds = samples == null ? 0f : samples.length / 16000f;

        if (extractor == null || samples == null || samples.length == 0) {
            r.tag = MAIN;
            r.mainShare = 1f;
            return r;
        }
        if (seconds < MIN_SECONDS) {
            return inherit(r, seq);
        }

        // 1) 子窗投票
        List<float[]> wins = splitWindows(samples);
        int n = wins.size();
        int[] votes = new int[MAX_CLUSTERS];
        List<Float> winSims = new ArrayList<>();
        List<Integer> winAt = new ArrayList<>();
        List<Float> winVal = new ArrayList<>();
        float bestSim = -1f;
        int bestIdx = -1;
        int winLen = wins.isEmpty() ? 0 : wins.get(0).length;
        int span = n > 1 ? (samples.length - winLen) / (n - 1) : 0;
        for (int wi = 0; wi < n; wi++) {
            float[] w = wins.get(wi);
            if (rms(w) < MIN_WIN_RMS) continue;   // 静音窗的声纹没意义，会拉低相似度
            float[] e = embedding(w);
            if (e == null) continue;
            l2normalize(e);
            int bi = -1;
            float bs = -1f;
            for (int i = 0; i < centroids.size(); i++) {
                float s = dot(centroids.get(i), e);
                if (s > bs) {
                    bs = s;
                    bi = i;
                }
            }
            if (bi >= 0) {
                winSims.add(bs);
                winAt.add(wi);
                winVal.add(bs);
            }
            if (bi >= 0 && bs >= WIN_THRESHOLD) {
                votes[bi]++;
                if (bs > bestSim) {
                    bestSim = bs;
                    bestIdx = bi;
                }
            }
        }

        // 一段里有的窗像主讲（0.8~0.9）、有的窗只像 0.4~0.5：那就是有人插话。
        // 用「段内最像主讲的那个窗」当尺子，比固定阈值稳（同一句话不同时候相似度本来就浮动）。
        float maxWinSim = 0f;
        for (float v : winSims) if (v > maxWinSim) maxWinSim = v;
        if (maxWinSim >= 0.70f) {
            float bar = maxWinSim * 0.62f;
            for (int k = 0; k < winVal.size(); k++) {
                if (winVal.get(k) >= bar) continue;
                int wi = winAt.get(k);
                // 前后各多切半个窗：一个人的话通常比一个窗长，切窄了会剩半句混进主讲
                int pad = winLen / 2 + 1600;
                int a = Math.max(0, wi * span - pad);
                int b = Math.min(samples.length, wi * span + winLen + pad);
                r.otherSpans.add(new int[]{a, b});
                r.otherRatio = Math.min(1f, r.otherSpans.size() / (float) Math.max(1, winVal.size()));
            }
        }

        // 2) 整段声纹（决定归属更稳）
        float[] segEmb = embedding(samples);
        if (segEmb != null) {
            l2normalize(segEmb);
        } else if (n > 0) {
            segEmb = averageEmb(wins);
        }
        if (segEmb == null) {
            return inherit(r, seq);
        }

        int idx = -1;
        float segSim = -1f;
        for (int i = 0; i < centroids.size(); i++) {
            float s = dot(centroids.get(i), segEmb);
            if (s > segSim) {
                segSim = s;
                idx = i;
            }
        }

        int voted = 0;
        for (int v : votes) voted += v;
        int topVote = 0;
        for (int v : votes) topVote = Math.max(topVote, v);
        // 有相当一部分子窗投给了「不是票王」的簇 → 两个人都在说
        boolean overlap = voted >= 2 && (voted - topVote) >= Math.max(1, (int) Math.ceil(voted * OVERLAP_VOTE));
        // 有 2 个子窗却各投一个簇，也算重叠
        if (!overlap && voted == 2 && topVote == 1) overlap = true;
        // 段内出现「与主讲相似度明显下降」的子窗 → 中间有人插话，即使插话者还没建簇。
        // 只看中间的窗：首尾两窗常带静音/被切断的词，声纹天然偏低，不能当做换人。
        if (!overlap && !r.otherSpans.isEmpty()) overlap = true;
        if (!overlap && segSim > 0.60f && winSims.size() >= 3) {
            int drops = 0;
            int n2 = winSims.size();
            for (int i = 1; i < n2 - 1; i++) {
                if (winSims.get(i) < segSim * DROP_RATIO) drops++;
            }
            if (drops >= 2) overlap = true;
        }

        int cluster;
        int weak = weakCluster();
        if (idx >= 0 && segSim >= SAME_THRESHOLD && clusterTrusted(idx)) {
            cluster = idx;
        } else if (weak >= 0 && seconds >= 2.5f) {
            // 已有的簇是 1~2 秒短段建的、质心不可靠：用这段更长的声音把它的质心换掉
            centroids.set(weak, segEmb.clone());
            durations.set(weak, 0.0);
            cluster = weak;
        } else if (centroids.size() < MAX_CLUSTERS) {
            centroids.add(segEmb.clone());
            durations.add(0.0);
            cluster = centroids.size() - 1;
        } else if (idx >= 0) {
            cluster = idx;
        } else {
            centroids.add(segEmb.clone());
            durations.add(0.0);
            cluster = centroids.size() - 1;
        }

        // 3) 只有干净段更新质心，混合段不参与，避免学生把主讲质心带偏
        if (!overlap) {
            float w = (float) Math.min(0.30, seconds / 15.0);
            float[] c = centroids.get(cluster);
            for (int i = 0; i < c.length; i++) c[i] = c[i] * (1 - w) + segEmb[i] * w;
            l2normalize(c);
            durations.set(cluster, durations.get(cluster) + seconds);
        } else {
            // 重叠段里主讲也在说话，计一半时长，别让插话把主讲占比冲掉
            durations.set(cluster, durations.get(cluster) + seconds * 0.5);
        }

        recalcMain();

        r.cluster = cluster;
        r.overlap = overlap;
        r.isMain = cluster == mainCluster;
        r.tag = overlap ? MIXED : (r.isMain ? MAIN : OTHER);
        r.similarity = segSim;
        r.speakers = centroids.size();
        r.mainShare = share();
        lastTag = r.tag;
        remember(seq, segEmb, seconds, cluster, overlap, voted, content);
        android.util.Log.i("VNSPK", String.format(java.util.Locale.US,
                "seq=%d %.1fs 窗=%d 票=%s 窗相似=%s 段相似=%.3f 归属=%d 重叠=%b 簇=%d 主讲占比=%.2f 耗时=%dms",
                seq, seconds, n, java.util.Arrays.toString(java.util.Arrays.copyOf(votes, Math.max(1, centroids.size()))),
                winSims.toString(), segSim, cluster, overlap, centroids.size(), r.mainShare, System.currentTimeMillis() - t0));
        return r;
    }

    private Result inherit(Result r, int seq) {
        r.inherited = true;
        r.tag = MIXED.equals(lastTag) ? MAIN : lastTag;
        r.isMain = MAIN.equals(r.tag);
        r.cluster = mainCluster < 0 ? 0 : mainCluster;
        r.speakers = Math.max(1, centroids.size());
        r.mainShare = share();
        r.seq = seq;
        return r;
    }

    private void remember(int seq, float[] emb, float seconds, int cluster, boolean overlap, int voted, float content) {
        if (seq < 0) return;
        Seg s = new Seg();
        s.seq = seq;
        s.emb = emb;
        s.seconds = seconds;
        s.cluster = cluster;
        s.overlap = overlap;
        s.totalVotes = voted;
        s.content = content;
        s.tag = overlap ? MIXED : (cluster == mainCluster ? MAIN : OTHER);
        segs.add(s);
    }

    /** 只由短段建起来的簇（总时长不足 2.5 秒）不可靠，质心允许被更长的段替换 */
    private int weakCluster() {
        int w = -1;
        double min = Double.MAX_VALUE;
        for (int i = 0; i < durations.size(); i++) {
            double d = durations.get(i);
            if (d < 2.5 && d < min) {
                min = d;
                w = i;
            }
        }
        return w;
    }

    private boolean clusterTrusted(int i) {
        return i >= 0 && i < durations.size() && durations.get(i) >= 2.5;
    }
    private void recalcMain() {
        int top = -1;
        double topDur = -1;
        for (int i = 0; i < durations.size(); i++) {
            if (durations.get(i) > topDur) {
                topDur = durations.get(i);
                top = i;
            }
        }
        mainCluster = top;
    }

    private float share() {
        if (mainCluster < 0 || mainCluster >= durations.size()) return 1f;
        double total = 0;
        for (double d : durations) total += d;
        if (total <= 0) return 1f;
        return (float) Math.min(1.0, durations.get(mainCluster) / total);
    }

    /**
     * 录音结束后的全局重聚类：用整段录音的时长分布重新定主讲，返回 段序号 → 标签。
     * 修正录音刚开始时把学生当成主讲、或某个声音只说过一两句话的误判。
     */
    private static class ClusterRes {
        List<float[]> cs = new ArrayList<>();
        List<Double> ds = new ArrayList<>();
        int[] assign;
        float th;
    }

    private ClusterRes clusterOnce(List<Seg> pure, float th) {
        ClusterRes r = new ClusterRes();
        r.th = th;
        r.assign = new int[pure.size()];
        java.util.Arrays.fill(r.assign, -1);
        Integer[] order = new Integer[pure.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        // 说得多的声音先占簇，不容易被短句带跑
        java.util.Arrays.sort(order, (a, b) -> Float.compare(pure.get(b).seconds, pure.get(a).seconds));
        for (int oi : order) {
            Seg s = pure.get(oi);
            int bi = -1;
            float bs = -1f;
            for (int i = 0; i < r.cs.size(); i++) {
                float sim = dot(r.cs.get(i), s.emb);
                if (sim > bs) {
                    bs = sim;
                    bi = i;
                }
            }
            if (bi >= 0 && bs >= th) {
                r.assign[oi] = bi;
                float w = (float) Math.min(0.5, s.seconds / 10.0);
                float[] c = r.cs.get(bi);
                for (int i = 0; i < c.length; i++) c[i] = c[i] * (1 - w) + s.emb[i] * w;
                l2normalize(c);
                r.ds.set(bi, r.ds.get(bi) + s.seconds);
            } else if (r.cs.size() < MAX_CLUSTERS) {
                r.cs.add(s.emb.clone());
                r.ds.add((double) s.seconds);
                r.assign[oi] = r.cs.size() - 1;
            } else if (bi >= 0) {
                r.assign[oi] = bi;
                r.ds.set(bi, r.ds.get(bi) + s.seconds);
            }
        }
        return r;
    }

    /** 簇间最大相似度：同一个人被拆成两簇时这个值仍然偏高，用来挡住误拆 */
    private static float maxPairSim(List<float[]> cs) {
        float mx = 0f;
        for (int i = 0; i < cs.size(); i++) {
            for (int j = i + 1; j < cs.size(); j++) {
                mx = Math.max(mx, dot(cs.get(i), cs.get(j)));
            }
        }
        return mx;
    }

    public Map<Integer, String> recluster() {
        Map<Integer, String> out = new HashMap<>();
        if (segs.isEmpty()) {
            finalTags = out;
            return out;
        }
        // 只用干净段做聚类：重叠段的声纹本身是混的，会毁掉簇结构
        List<Seg> pure = new ArrayList<>();
        for (Seg s : segs) if (!s.overlap && s.emb != null) pure.add(s);
        if (pure.size() < 2) {
            for (Seg s : segs) out.put(s.seq, s.tag);
            finalTags = out;
            return out;
        }

        // 阈值从严格到宽松试：同一个人在实测里 0.5~0.85，不同人 0.2~0.4
        float[] ths = {0.62f, 0.58f, 0.54f, 0.50f, 0.46f, 0.42f};
        ClusterRes chosen = null;
        ClusterRes loose = null;
        boolean merged = false;
        for (float th : ths) {
            ClusterRes r = clusterOnce(pure, th);
            loose = r;
            if (r.cs.size() < 2) {
                // 这个阈值下只认出一个声音，直接按单人处理
                if (th == ths[ths.length - 1]) merged = true;
                continue;
            }
            float pair = maxPairSim(r.cs);
            double minDur = Double.MAX_VALUE;
            for (double d : r.ds) minDur = Math.min(minDur, d);
            // 守门：两簇确实不像同一个人，且都说了够久，才承认是两个人
            if (minDur >= 2.5 && pair <= 0.55f) {
                chosen = r;
                break;
            }
        }
        if (chosen == null && !merged && loose != null && loose.cs.size() >= 2) {
            float pair = maxPairSim(loose.cs);
            double minDur = Double.MAX_VALUE;
            for (double d : loose.ds) minDur = Math.min(minDur, d);
            // 退一步的宽松条件：宁可只分出「明显不同」的那一个，也不要拆错
            if (minDur >= 2.0 && pair <= 0.50f) chosen = loose;
        }
        if (chosen == null) {
            // 整段录音就是一个人在说（或分不清），全部归主讲
            finalShare = 1f;
            for (Seg s : segs) {
                s.tag = MAIN;
                out.put(s.seq, MAIN);
            }
            finalTags = out;
            android.util.Log.i("VNSPK", "重聚类：判定为单人录音，全部归主讲");
            return out;
        }

        ClusterRes r = chosen;
        int mainC = 0;
        double best = -1;
        for (int i = 0; i < r.ds.size(); i++) {
            if (r.ds.get(i) > best) {
                best = r.ds.get(i);
                mainC = i;
            }
        }
        double total = 0;
        for (double d : r.ds) total += d;
        finalShare = total > 0 ? (float) Math.min(1.0, best / total) : 1f;

        // 先按声纹分簇，再用内容校正：内容明确是提问/应答的，即使声纹归了主讲也移出去；
        // 内容明确在讲课的，即使声纹像是别人也拉回主讲。
        // 但翻转量超过全部时长的 35% 就认为内容判据失真，整体回退成纯声纹结果。
        double totalPure = 0;
        for (Seg s : pure) totalPure += s.seconds;
        double flipDur = 0;
        for (int i = 0; i < pure.size(); i++) {
            Seg s = pure.get(i);
            s.tag = (r.assign[i] == mainC) ? MAIN : OTHER;
            if (MAIN.equals(s.tag) && s.content <= -1.0f) flipDur += s.seconds;
        }
        boolean allowFlip = totalPure <= 0 || flipDur <= totalPure * 0.35;
        for (int i = 0; i < pure.size(); i++) {
            Seg s = pure.get(i);
            if (MAIN.equals(s.tag) && s.content <= -1.0f && allowFlip) {
                s.tag = OTHER;
            } else if (OTHER.equals(s.tag) && s.content >= 1.2f) {
                s.tag = MAIN;
            }
            out.put(s.seq, s.tag);
        }
        // 重叠段：标签仍记 mixed，但要按最终簇判断它主要属于谁，用于统计
        for (Seg s : segs) {
            if (!s.overlap) continue;
            // 重叠段如果内容明确是提问/应答，直接算其他人；否则保留 mixed 让用户知道这段是两人叠着的
            s.tag = s.content <= -1.0f ? OTHER : MIXED;
            out.put(s.seq, s.tag);
        }
        finalTags = out;
        android.util.Log.i("VNSPK", String.format(java.util.Locale.US,
                "重聚类：段=%d 纯段=%d 阈值=%.2f 簇数=%d 各簇时长=%s 簇间最大相似=%.3f 主讲时长占比=%.2f",
                segs.size(), pure.size(), r.th, r.cs.size(), r.ds.toString(), maxPairSim(r.cs), finalShare));
        return out;
    }
    public Map<Integer, String> finalTags() {
        return finalTags;
    }

    public float finalShare() {
        return finalShare;
    }


    /**
     * 在一段语音里找「换人」的位置（样本索引），找不到返回 -1。
     *
     * 老师讲课中间学生插话时，VAD 会把两句话并成一段，识别出来就是两人内容的混合
     * （实测会出现「小一般用3乘3太小，看不到实用」这种半句糊在一起的文本），
     * 这种句子无论怎么判标签都救不回来。所以在声纹相似度最低的谷底把音频切开，
     * 让两句话各自识别，各自判说话人。
     */
    public int findChangePoint(float[] samples) {
        if (extractor == null || centroids.isEmpty()) return -1;
        int win = 19200;   // 1.2 秒窗
        int step = 16000;  // 1 秒步长（手机上每次声纹推理约 0.3 秒，采样要稀）
        if (samples.length < win + step * 3) return -1;
        float[] main = centroids.get(mainCluster < 0 || mainCluster >= centroids.size() ? 0 : mainCluster);
        int n = (samples.length - win) / step + 1;
        float[] sims = new float[n];
        float sum = 0f;
        int cnt = 0;
        for (int i = 0; i < n; i++) {
            float[] w = new float[win];
            System.arraycopy(samples, i * step, w, 0, win);
            if (rms(w) < MIN_WIN_RMS) {
                sims[i] = -1f;
                continue;
            }
            float[] e = embedding(w);
            if (e == null) {
                sims[i] = -1f;
                continue;
            }
            l2normalize(e);
            sims[i] = dot(main, e);
            sum += sims[i];
            cnt++;
        }
        if (cnt < 3) return -1;
        float ref = sum / cnt;
        int bestI = -1;
        float bestV = 1f;
        for (int i = 1; i < n - 1; i++) {
            if (sims[i] < 0) continue;
            if (sims[i] < bestV) {
                bestV = sims[i];
                bestI = i;
            }
        }
        // 谷必须够深，否则只是同一个人语气变化
        if (bestI < 0 || bestV > 0.55f || bestV > ref * 0.78f) return -1;
        int cut = bestI * step + win / 2;
        if (cut < 2 * 16000 || samples.length - cut < 2 * 16000) return -1;
        return cut;
    }
    // ---------- 声纹工具 ----------

    private List<float[]> splitWindows(float[] samples) {
        List<float[]> out = new ArrayList<>();
        int win = (int) (WIN_SECONDS * 16000);
        if (samples.length <= win) {
            out.add(samples);
            return out;
        }
        // 均匀铺满整段：段越长窗越多，保证段中间「学生插话的那几秒」也被扫到
        int n = Math.min(MAX_WINDOWS, Math.max(2, (int) Math.ceil(samples.length / (double) win)));
        float span = (samples.length - win) / (float) (n - 1);
        for (int i = 0; i < n; i++) {
            int start = Math.round(i * span);
            if (start + win > samples.length) start = samples.length - win;
            float[] w = new float[win];
            System.arraycopy(samples, start, w, 0, win);
            out.add(w);
        }
        return out;
    }

    private float[] averageEmb(List<float[]> wins) {
        float[] acc = null;
        int cnt = 0;
        for (float[] w : wins) {
            float[] e = embedding(w);
            if (e == null) continue;
            l2normalize(e);
            if (acc == null) acc = new float[e.length];
            for (int i = 0; i < e.length && i < acc.length; i++) acc[i] += e[i];
            cnt++;
        }
        if (acc == null || cnt == 0) return null;
        l2normalize(acc);
        return acc;
    }

    private float[] embedding(float[] samples) {
        OnlineStream stream = null;
        try {
            stream = extractor.createStream();
            stream.acceptWaveform(samples, 16000);
            stream.inputFinished();
            if (!extractor.isReady(stream)) return null;
            return extractor.compute(stream);
        } catch (Throwable t) {
            return null;
        } finally {
            if (stream != null) {
                try {
                    stream.release();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static float rms(float[] v) {
        double s = 0;
        for (float x : v) s += (double) x * x;
        return (float) Math.sqrt(s / Math.max(1, v.length));
    }

    private static void l2normalize(float[] v) {
        double s = 0;
        for (float x : v) s += (double) x * x;
        s = Math.sqrt(s);
        if (s <= 1e-8) return;
        float inv = (float) (1.0 / s);
        for (int i = 0; i < v.length; i++) v[i] *= inv;
    }

    private static float dot(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double s = 0;
        for (int i = 0; i < n; i++) s += (double) a[i] * b[i];
        return (float) s;
    }

    public void release() {
        if (extractor != null) {
            try {
                extractor.release();
            } catch (Throwable ignore) {
            }
            extractor = null;
        }
        centroids.clear();
        durations.clear();
        segs.clear();
        mainCluster = -1;
        lastTag = MAIN;
        finalTags = null;
    }
}
