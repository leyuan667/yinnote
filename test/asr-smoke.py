#!/usr/bin/env python3
"""ASR 冒烟测试：用 test/audio 中的公开测试音频跑 SenseVoice，对比基线转写。

依赖：
    pip install sherpa-onnx numpy
模型文件需存在于 android/models/sense-voice/（从 Release 的 build-assets.zip 获取）：
    model.int8.onnx, tokens.txt

运行：
    python test/asr-smoke.py
"""
import json
import re
import sys
import wave
from difflib import SequenceMatcher
from pathlib import Path

try:
    import numpy as np
    import sherpa_onnx
except ImportError as e:  # pragma: no cover
    print("缺少依赖:", e)
    print("请先执行: pip install sherpa-onnx numpy")
    sys.exit(2)

ROOT = Path(__file__).resolve().parent.parent
AUDIO_DIR = ROOT / "test" / "audio"
EXPECTED_PATH = ROOT / "test" / "fixtures" / "asr-expected.json"
MODEL_DIR = ROOT / "android" / "models" / "sense-voice"

model = MODEL_DIR / "model.int8.onnx"
tokens = MODEL_DIR / "tokens.txt"
if not model.exists() or not tokens.exists():
    print(f"缺少模型文件：{MODEL_DIR}（从 Release 的 build-assets.zip 获取）")
    sys.exit(2)


def load_wav(path):
    wf = wave.open(str(path), "rb")
    sr = wf.getframerate()
    ch = wf.getnchannels()
    sw = wf.getsampwidth()
    raw = wf.readframes(wf.getnframes())
    wf.close()
    if sw == 2:
        samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    else:
        samples = np.frombuffer(raw, dtype=np.uint8).astype(np.float32) / 128.0 - 1.0
    if ch > 1:
        samples = samples.reshape(-1, ch).mean(axis=1)
    return sr, samples


def norm(s):
    return re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]", "", s).lower()


def main():
    rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(model), tokens=str(tokens), num_threads=2,
        use_itn=True, language="zh", debug=False,
    )
    expected = {item["file"]: item for item in json.loads(EXPECTED_PATH.read_text(encoding="utf-8"))}
    files = sorted(AUDIO_DIR.glob("*.wav"))
    if not files:
        print("test/audio 下没有 wav 文件")
        return 2

    passed = 0
    failed = 0
    for wav in files:
        sr, samples = load_wav(wav)
        stream = rec.create_stream()
        stream.accept_waveform(sr, samples)
        rec.decode_stream(stream)
        actual = stream.result.text.strip()
        exp = expected.get(wav.name, {}).get("text", "")
        ratio = SequenceMatcher(None, norm(actual), norm(exp)).ratio() if exp else 0.0
        ok = bool(actual) and (ratio >= 0.9 if exp else True)
        if ok:
            passed += 1
            print(f"PASS {wav.name:24s} ratio={ratio:.2f}")
        else:
            failed += 1
            print(f"FAIL {wav.name:24s} ratio={ratio:.2f}")
            print("  expected:", exp)
            print("  actual:  ", actual)
    print(f"\n{passed} passed, {failed} failed (共 {len(files)} 条公开测试音频)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
