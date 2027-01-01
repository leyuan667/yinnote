// 端到端：公开音频的 ASR 转写 → 整理成笔记 → 校验摘要/要点
// 运行： node test/e2e-note.test.mjs
import fs from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, '..');
const lines = fs.readFileSync(path.join(root, 'public', 'app.js'), 'utf8').split(/\r?\n/);
const start = lines.findIndex((l) => l.includes('const LOCAL_STOP'));
const end = lines.findIndex((l) => l.includes('------------------------------- 草稿界面'));
const segment = lines.slice(start, end).join('\n');
const api = new Function('fmtClock', segment + '\nreturn { localSummarize };')(() => '');

function parse(md) {
  const ls = md.split(/\r?\n/);
  const title = (ls[0] || '').replace(/^#\s*/, '').trim();
  const iS = ls.indexOf('## 摘要');
  const iP = ls.indexOf('## 要点');
  let summary = '';
  if (iS >= 0) {
    const arr = [];
    for (let i = iS + 1; i < ls.length && !/^##\s/.test(ls[i]); i += 1) arr.push(ls[i]);
    summary = arr.join('\n').trim();
  }
  const points = [];
  if (iP >= 0) {
    for (let i = iP + 1; i < ls.length && !/^##\s/.test(ls[i]); i += 1) {
      const m = ls[i].match(/^- (.*)$/);
      if (m) points.push(m[1]);
    }
  }
  return { title, summary, points };
}

const asr = JSON.parse(fs.readFileSync(path.join(root, 'test', 'fixtures', 'asr-expected.json'), 'utf8'));
const tests = [];
const test = (name, fn) => tests.push({ name, fn });

for (const item of asr) {
  test(`e2e ${item.file}: 转写 → 笔记结构完整且要点无重复`, () => {
    const md = api.localSummarize(item.text, 'general');
    const out = parse(md);
    assert.ok(out.title.length > 0, '标题为空');
    assert.ok(out.summary.length > 0, '摘要为空');
    assert.ok(out.points.length > 0, '要点为空');
    const norm = (s) => s.replace(/[，,。；;！？!?、…\s]/g, '');
    const ns = out.points.map(norm);
    for (let i = 0; i < ns.length; i += 1) {
      for (let j = i + 1; j < ns.length; j += 1) {
        assert.ok(!ns[i].includes(ns[j]) && !ns[j].includes(ns[i]), '要点重复/包含');
      }
    }
  });
}

test('e2e 组合公开音频（金融主题，3 段）→ 笔记覆盖主要内容', () => {
  const picks = ['paraformer-0.wav', 'paraformer-1.wav', 'paraformer-8k.wav'];
  const transcript = asr.filter((x) => picks.includes(x.file)).map((x) => x.text).join('');
  const md = api.localSummarize(transcript, 'general');
  const out = parse(md);
  const all = out.summary + '\n' + out.points.join('\n');
  assert.ok(all.includes('做了介绍'), '应覆盖第一段内容');
  assert.ok(all.includes('全球金融动荡'), '应覆盖金融动荡内容');
  assert.ok(all.includes('根源'), '应覆盖第三段的根源内容');
  assert.ok(out.points.length >= 2, '组合长文应有 >=2 条要点');
});

let pass = 0;
let fail = 0;
for (const t of tests) {
  try { t.fn(); pass += 1; console.log('PASS', t.name); }
  catch (e) { fail += 1; console.error('FAIL', t.name, '->', e.message); }
}
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
