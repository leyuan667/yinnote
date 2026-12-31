package com.voicenote.app;

/**
 * 内容角色判定：不看声音，只看这句话「说的话像谁说的」。
 *
 * 为什么需要它：声纹在真实场景里不够可靠——同一个人不同句子的余弦相似度实测只有
 * 0.5~0.6，而老师讲课时学生插话，那段声纹会被老师的声音盖住（学生音量小）。
 * 但话的内容差别非常明显：
 *  - 主讲人：陈述、下定义、给步骤、布置任务（「我们看」「注意」「最后」「大家课后」）；
 *  - 其他人：问句、称呼开头、短应答、闲聊（「老师…怎么选？」「没太听懂」「嗯」「空调有点冷」）。
 *
 * 打分范围 -1.5 ~ +2.0：正数越像主讲，负数越像其他人，绝对值小于 0.5 表示判不出来。
 */
public class RoleJudge {

    /** 疑问 / 求教 / 称呼：别人在问老师 */
    private static final String[] ASK = {
            "吗", "呢", "怎么", "为什么", "为啥", "什么", "啥", "是不是", "能不能", "可不可以",
            "可以吗", "对不对", "有没有", "多少", "几个", "请问", "请教", "问一下", "不懂",
            "没听懂", "听不懂", "没明白", "再讲", "再说一遍", "再来一遍", "重复一下", "解释一下",
            "老师", "师兄", "师姐", "同学", "学长", "助教"
    };

    /** 短应答 / 语气词：典型听众反应 */
    private static final String[] ACK = {
            "嗯", "哦", "噢", "啊", "对", "是的", "好的", "好", "行", "明白", "懂了", "知道了",
            "收到", "哈哈", "谢谢", "ok", "OK"
    };

    /** 讲授语气：老师在推进内容 */
    private static final String[] TEACH = {
            "我们", "大家", "你们", "注意", "所以", "因此", "也就是说", "换句话说", "这个叫", "叫做",
            "接下来", "下面", "首先", "其次", "然后", "最后", "总结", "举个例子", "举例", "定义",
            "记住", "重点", "考点", "作业", "课后", "公式", "定理", "原理", "步骤", "方法",
            "第一", "第二", "第三", "一方面", "另一方面", "来看", "看一下", "看一下这个",
            "那么", "咱们", "这节课", "本节", "上个", "下个"
    };

    /** 课堂无关闲话：基本是旁边的人在聊 */
    private static final String[] CHAT = {
            "空调", "冷", "热", "吃饭", "饿", "下课", "几点", "回去", "手机", "天气", "困",
            "喝水", "厕所", "外卖", "充电", "声音大", "小声点"
    };

    /** 正数偏主讲，负数偏其他人 */
    public static float score(String text) {
        if (text == null) return 0f;
        String t = text.replace(" ", "").replace("\u3000", "").trim();
        if (t.isEmpty()) return 0f;
        int len = t.length();

        float s = 0f;
        int ask = count(t, ASK);
        int teach = count(t, TEACH);
        int chat = count(t, CHAT);

        // 老师在自问自答（「那么卷积核取多大合适呢？」）——带了讲授语气就不按提问算
        boolean addressing = t.contains("老师") || t.contains("师兄") || t.contains("师姐")
                || t.contains("同学") || t.contains("请问") || t.contains("请教")
                || t.contains("没听懂") || t.contains("再讲") || t.contains("再说一遍");
        boolean teaching = teach > 0 || len >= 20;

        // 问句 / 称呼 / 求教
        if (ask > 0) {
            s -= (teaching && !addressing) ? 0.15f : Math.min(1.4f, 0.55f * ask);
        }
        if (t.endsWith("？") || t.endsWith("?")) {
            s -= (teaching && !addressing) ? 0.1f : 0.8f;
        }
        // 以称呼开头（「老师，…」）——老师不会管自己叫老师
        if (t.length() >= 2 && ("老师".equals(t.substring(0, 2)) || t.startsWith("师兄")
                || t.startsWith("师姐") || t.startsWith("同学") || t.startsWith("助教"))) {
            s -= 0.9f;
        }
        // 讲授语气
        if (teach > 0) s += Math.min(1.4f, 0.45f * teach);
        // 长度：讲授句一般比较长，插话通常短
        if (len >= 22) s += 0.7f;
        else if (len >= 14) s += 0.35f;
        else if (len <= 8 && teach == 0) s -= 0.45f;
        // 纯应答
        if (len <= 4 && count(t, ACK) > 0 && ask == 0) s -= 1.2f;
        // 课堂闲话
        if (chat >= 2) s -= 0.6f;

        return Math.max(-1.5f, Math.min(2.0f, s));
    }

    /** 明确是别人在说话 */
    public static boolean likelyOther(String text) {
        return score(text) <= -0.5f;
    }

    /** 明确是主讲人在说话 */
    public static boolean likelyMain(String text) {
        return score(text) >= 0.5f;
    }

    /** 判不出来的句子（分数在中间），交给声纹决定 */
    public static boolean unsure(String text) {
        float s = score(text);
        return s > -0.5f && s < 0.5f;
    }

    private static int count(String t, String[] words) {
        int n = 0;
        for (String w : words) {
            if (t.contains(w)) n++;
        }
        return n;
    }

    /** 本地自测：java -cp . com.voicenote.app.RoleJudge */
    public static void main(String[] args) {
        String[] samples = {
                "上一节我们讲了卷积层是怎么提取图像局部特征的。",
                "这一节的重点是把卷积、池化、全连接这三层串起来看。",
                "卷积核的大小一般用三乘三，太小看不到结构，太大参数量会涨得很快。",
                "池化层负责降低特征图的尺寸，最常用的是最大池化。",
                "最后全连接层把特征拉平，送进分类器输出每一类的概率。",
                "大家课后要自己复现一个手写数字识别的小网络。",
                "石化全连接这三层串起来看",
                "卷机盒的大小一般用3乘3，太小，看不到结构",
                "能把特征拉平，送进分类器，输出每一类的钙位",
                "老师，卷积核大小一般怎么选，三乘三还是五乘五？",
                "这里没太听懂，能再讲一遍吗？",
                "的教室空调是不是有点冷啊",
                "嗯",
                "好的老师",
                "那么卷积核到底取多大比较合适呢？",
                "这个怎么理解呢？",
                "我们把这个公式再看一遍。",
                "张三你来说一下这一步怎么推"
        };
        for (String s : samples) {
            System.out.printf("%+.2f  %-12s  %s%n", score(s),
                    likelyMain(s) ? "主讲" : (likelyOther(s) ? "其他人" : "不确定"), s);
        }
    }
}
