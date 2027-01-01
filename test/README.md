# 测试说明

本目录放回归测试与公开测试音频，**不包含任何手机私人录音/笔记**。

## 1. 整理逻辑回归（纯 Node，无依赖）

```bash
node test/regression.test.mjs
```

- 直接读取 `public/app.js` 中的整理函数（`LOCAL_STOP` 到「草稿界面」之间的区段），无需构建或 mock DOM；
- `test/fixtures/notes.json` 是合成转写样例 + 期望的标题/摘要/要点（金标准）；
- 另外验证：要点非空、不重复/不互相包含、标题不含泛词（老师/同学/看完/阶段/精准/越来越）、
  他人发言按相关性保留、闲聊与语气词被过滤并计数。

修改 `public/app.js` 的整理逻辑后，先跑这个测试，全部通过再打 APK。

## 2. 端到端：公开音频转写 → 笔记

```bash
node test/e2e-note.test.mjs
```

- 读取 `test/fixtures/asr-expected.json`（公开音频的 ASR 转写）；
- 每条转写喂给 `public/app.js` 的 `localSummarize`，校验标题/摘要/要点非空、要点无重复/包含；
- 另把 3 段金融主题公开音频的转写拼成一条长文，校验笔记覆盖主要内容（做介绍 / 全球金融动荡 / 根源）。

## 3. 音频 ASR 冒烟测试（Python + sherpa-onnx）

```bash
pip install sherpa-onnx numpy
python test/asr-smoke.py
```

- `test/audio/*.wav` 共 8 条**网上公开**测试音频：
  - `paraformer-0.wav` … `paraformer-8k.wav`：来自
    `https://hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09`
    仓库的 `test_wavs/`（普通话、中英混合、四川/天津/河南口音、8k 采样各一条）；
  - `zh.wav`：来自
    `https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09`
    仓库的 `test_wavs/zh.wav`。
- `test/fixtures/asr-expected.json`：用手机同款模型（SenseVoice int8 2024-07-17）
  在电脑上跑出的基线转写；
- 测试要求每条音频都能出文字，且与基线转写的相似度 ≥ 0.9（忽略标点/空格差异）。

模型文件需存在 `android/models/sense-voice/`（体积大，不在 git 里，从 Release 的 build-assets.zip 获取）。
