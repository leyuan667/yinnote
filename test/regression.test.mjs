// 笔记整理逻辑回归测试（纯 Node，无依赖）
// 运行： node test/regression.test.mjs
import fs from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(__dirname, '..');
const appPath = path.join(root, 'public', 'app.js');
const src = fs.readFileSync(appPath, 'utf8');
const lines = src.split(/\r?\n/);
const start = lines.findIndex((l) => l.includes('const LOCAL_STOP'));
const end = lines.findIndex((l) => l.includes('------------------------------- 草稿界面'));
if (start < 0 || end < 0) {
  console.error('无法在 public/app.js 中定位整理函数区段（LOCAL_STOP / 草稿界面 标记）');
  process.exit(1);
}
const segment = lines.slice(start, end).join('\n');
const fmtClock = (ms) => {
  const t = Math.max(0, Math.round(ms / 1000));
  const p = (n) => String(n).padStart(2, '0');
  return p(Math.floor(t / 60)) + ':' + p(t % 60);
};
const api = new Function('fmtClock', segment + '\nreturn { localSummarize, interactionSection, localTitle, localKeywords, splitSentences };')(fmtClock);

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

const notes = JSON.parse(fs.readFileSync(path.join(root, 'test', 'fixtures', 'notes.json'), 'utf8'));
const tests = [];
const test = (name, fn) => tests.push({ name, fn });

for (const fx of notes) {
  test(`fixture ${fx.name}: 标题/摘要/要点匹配基线`, () => {
    const md = api.localSummarize(fx.transcript, 'general');
    const out = parse(md);
    assert.equal(out.title, fx.expectedTitle, '标题不一致');
    assert.equal(out.summary, fx.expectedSummary, '摘要不一致');
    assert.deepEqual(out.points, fx.expectedPoints, '要点不一致');
  });
  test(`fixture ${fx.name}: 摘要与要点非空且无重复/包含关系`, () => {
    const out = parse(api.localSummarize(fx.transcript, 'general'));
    assert.ok(out.summary.length > 0, '摘要为空');
    assert.ok(out.points.length > 0, '要点为空');
    const norm = (s) => s.replace(/[，,。；;！？!?、…\s]/g, '');
    const ns = out.points.map(norm);
    for (let i = 0; i < ns.length; i += 1) {
      for (let j = i + 1; j < ns.length; j += 1) {
        assert.ok(!ns[i].includes(ns[j]) && !ns[j].includes(ns[i]), `要点重复/包含: ${out.points[i]} || ${out.points[j]}`);
      }
    }
  });
  test(`fixture ${fx.name}: 标题不含泛词`, () => {
    const out = parse(api.localSummarize(fx.transcript, 'general'));
    for (const w of ['老师', '同学', '看完', '阶段', '精准', '越来越']) {
      assert.ok(!out.title.includes(w), `标题包含泛词「${w}」: ${out.title}`);
    }
  });
}

test('interaction: 相关的他人发言保留、杂音排除', () => {
  const main = '今天讲嵌入式系统，单片机把CPU、内存和接口集成到一块芯片上，重点是学会中断和GPIO。';
  const note = {
    transcript: main,
    keywords: [],
    lines: [
      { t: 0, tag: 'main', text: main },
      { t: 5, tag: 'other', text: '老师，嵌入式系统需要先学C语言吗？' },
      { t: 8, tag: 'other', text: '我们下课去吃饭吧' },
      { t: 9, tag: 'other', text: '嗯' },
      { t: 12, tag: 'mixed', text: '大家讨论一下这个问题' },
    ],
  };
  const out = api.interactionSection(note);
  assert.ok(out.includes('嵌入式系统需要先学C语言吗'), '相关的他人发言应保留');
  assert.ok(!out.includes('下课去吃饭'), '闲聊应被过滤');
  assert.ok(!out.includes('「嗯」'), '语气词应被过滤');
  assert.ok(out.includes('重叠说话'), '重叠说话小节应存在');
  assert.ok(imageCountOf(out, '已过滤 2 句') === 1, '应计数过滤了 2 句杂音/闲聊');
});

function imageCountOf(text, token) {
  let count = 0;
  let i = 0;
  while ((i = text.indexOf(token, i)) >= 0) { count += 1; i += token.length; }
  return count;
}

let pass = 0;
let fail = 0;
for (const t of tests) {
  try {
    t.fn();
    pass += 1;
    console.log('PASS', t.name);
  } catch (e) {
    fail += 1;
    console.error('FAIL', t.name, '->', e.message);
  }
}
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
