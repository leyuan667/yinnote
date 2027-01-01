#!/usr/bin/env node
/**
 * 拾音笔记 · 本地服务
 * 零依赖 Node.js 服务：
 *   1) 托管手机端页面（PWA）
 *   2) 保存 AI 配置（密钥只存在本机，不下发到手机）
 *   3) 代理语音转写（/api/transcribe）与 AI 整理（/api/summarize）
 *
 * 启动： node server.js            （默认 http://localhost:3000）
 */
'use strict';

const http = require('http');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const os = require('os');
const { spawn } = require('child_process');

const ROOT = __dirname;
const PUBLIC_DIR = path.join(ROOT, 'public');
const DATA_DIR = path.join(ROOT, 'data');
const CONFIG_FILE = path.join(DATA_DIR, 'config.json');
const TMP_DIR = path.join(DATA_DIR, 'tmp');
const TOOLS_DIR = path.join(ROOT, 'tools');

const PORT = Number(process.env.PORT || 3000);
const HOST = process.env.HOST || '0.0.0.0';

// 单段时长：默认 20 分钟一段（接口上限是 1 小时 / 50MB，留足余量）
const MAX_PART_SEC = Number(process.env.PART_SECONDS || 1200);
const MAX_UPLOAD = 400 * 1024 * 1024;
// 转写超过这个字数（约 30-40 分钟讲话）就先分段提炼再合并
const LONG_TRANSCRIPT = Number(process.env.LONG_TRANSCRIPT || 6000);

const DEFAULTS = {
  baseUrl: 'https://api.siliconflow.cn/v1',
  apiKey: '',
  asrModel: 'FunAudioLLM/SenseVoiceSmall',
  llmModel: 'Qwen/Qwen2.5-7B-Instruct',
  language: 'zh'
};

/* ---------------------------------- 配置 --------------------------------- */

async function readConfig() {
  try {
    const raw = await fsp.readFile(CONFIG_FILE, 'utf8');
    return Object.assign({}, DEFAULTS, JSON.parse(raw));
  } catch {
    return Object.assign({}, DEFAULTS);
  }
}

async function writeConfig(patch) {
  const current = await readConfig();
  const next = Object.assign({}, current, patch);
  await fsp.mkdir(DATA_DIR, { recursive: true });
  await fsp.writeFile(CONFIG_FILE, JSON.stringify(next, null, 2), 'utf8');
  try { await fsp.chmod(CONFIG_FILE, 0o600); } catch { /* 某些文件系统不支持 chmod，忽略 */ }
  return next;
}

function publicConfig(cfg) {
  return {
    baseUrl: cfg.baseUrl,
    asrModel: cfg.asrModel,
    llmModel: cfg.llmModel,
    language: cfg.language,
    hasKey: Boolean(cfg.apiKey)
  };
}

/* --------------------------------- 工具函数 -------------------------------- */

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
  '.md': 'text/markdown; charset=utf-8'
};

// APK 页面和本地浏览器需要跨域访问本机服务，但不应向任意来源开放
const CORS_METHODS = 'GET, POST, OPTIONS';
const CORS_HEADERS = 'Content-Type, Authorization';
const CORS_MAX_AGE = '86400';

function isAllowedOrigin(origin) {
  if (!origin) return true;
  try {
    const u = new URL(origin);
    const host = u.hostname;
    return host === 'localhost' || host === '127.0.0.1' ||
           host === 'appassets.androidplatform.net' ||
           host.startsWith('192.168.') || host.startsWith('10.') || host.startsWith('172.');
  } catch {
    return false;
  }
}

function corsHeaders(req) {
  const origin = req.headers.origin || '';
  if (!isAllowedOrigin(origin)) return {};
  return {
    'Access-Control-Allow-Origin': origin || '*',
    'Access-Control-Allow-Methods': CORS_METHODS,
    'Access-Control-Allow-Headers': CORS_HEADERS,
    'Access-Control-Max-Age': CORS_MAX_AGE
  };
}

function sendJson(res, status, obj, req) {
  const body = JSON.stringify(obj);
  const headers = {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store'
  };
  if (req) Object.assign(headers, corsHeaders(req));
  res.writeHead(status, headers);
  res.end(body);
}

// readBody 用于 JSON 类接口（配置、测试、整理），上限 64MB 足够；
// handleSummarize 单独传 2MB，转写文本文本不应过大；
// saveStreamToFile 用于音频上传，上限 400MB（见 MAX_UPLOAD）。
function readBody(req, limit = 64 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) {
        reject(new Error('请求体过大（上限 64MB）'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function lanAddresses() {
  const out = [];
  const nets = os.networkInterfaces();
  for (const name of Object.keys(nets)) {
    for (const ni of nets[name] || []) {
      if (ni.family === 'IPv4' && !ni.internal) out.push(ni.address);
    }
  }
  return out;
}

function extFromMime(mime) {
  if (!mime) return '.webm';
  if (mime.includes('webm')) return '.webm';
  if (mime.includes('ogg')) return '.ogg';
  if (mime.includes('mp4') || mime.includes('m4a') || mime.includes('aac')) return '.m4a';
  if (mime.includes('mpeg') || mime.includes('mp3')) return '.mp3';
  if (mime.includes('wav')) return '.wav';
  if (mime.includes('amr')) return '.amr';
  return '.webm';
}

function buildMultipart(fields, file) {
  const boundary = '----voicenote' + Math.random().toString(16).slice(2);
  const parts = [];
  for (const [name, value] of Object.entries(fields)) {
    parts.push(Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="${name}"\r\n\r\n${value}\r\n`
    ));
  }
  parts.push(Buffer.from(
    `--${boundary}\r\nContent-Disposition: form-data; name="file"; filename="${file.filename}"\r\n` +
    `Content-Type: ${file.contentType}\r\n\r\n`
  ));
  parts.push(file.buffer);
  parts.push(Buffer.from(`\r\n--${boundary}--\r\n`));
  return { body: Buffer.concat(parts), contentType: `multipart/form-data; boundary=${boundary}` };
}

/* ------------------------------ 长音频切分相关 ----------------------------- */

function findFfmpeg() {
  const cands = [
    process.env.FFMPEG,
    path.join(TOOLS_DIR, 'ffmpeg.exe'),
    path.join(TOOLS_DIR, 'ffmpeg')
  ];
  for (const c of cands) {
    if (c && fs.existsSync(c)) return c;
  }
  return 'ffmpeg'; // 退回系统 PATH
}

const FFMPEG = findFfmpeg();

function runTool(cmd, args, timeoutMs = 600000) {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn(cmd, args, { windowsHide: true });
    } catch (e) {
      return reject(e);
    }
    let out = '', err = '';
    const timer = setTimeout(() => {
      try { child.kill('SIGKILL'); } catch { /* noop */ }
      reject(new Error('外部命令超时'));
    }, timeoutMs);
    child.stdout.on('data', (d) => (out += d.toString()));
    child.stderr.on('data', (d) => (err += d.toString()));
    child.on('error', (e) => { clearTimeout(timer); reject(e); });
    child.on('close', (code) => { clearTimeout(timer); resolve({ code, out, err }); });
  });
}

async function probeDuration(file) {
  const r = await runTool(FFMPEG, ['-hide_banner', '-i', file], 60000);
  const m = (r.err || '').match(/Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)/);
  if (!m) return 0;
  return Number(m[1]) * 3600 + Number(m[2]) * 60 + parseFloat(m[3]);
}

async function splitAudio(file, workDir, seconds) {
  const pattern = path.join(workDir, 'part%03d.mp3');
  const r = await runTool(FFMPEG, [
    '-hide_banner', '-loglevel', 'error', '-y',
    '-i', file,
    '-f', 'segment', '-segment_time', String(seconds),
    '-c:a', 'libmp3lame', '-ar', '16000', '-ac', '1', '-b:a', '32k',
    pattern
  ]);
  if (r.code !== 0) throw new Error('切分音频失败：' + (r.err || '').trim().slice(-200));
  const files = (await fsp.readdir(workDir)).filter((f) => /^part\d+\.mp3$/.test(f)).sort();
  return files.map((f) => path.join(workDir, f));
}

function mimeOfAudio(file) {
  const map = {
    '.mp3': 'audio/mpeg',
    '.wav': 'audio/wav',
    '.m4a': 'audio/mp4',
    '.mp4': 'audio/mp4',
    '.aac': 'audio/aac',
    '.webm': 'audio/webm',
    '.ogg': 'audio/ogg',
    '.opus': 'audio/ogg',
    '.amr': 'audio/amr',
    '.flac': 'audio/flac'
  };
  return map[path.extname(file).toLowerCase()] || 'audio/mpeg';
}

function saveStreamToFile(req, filePath, limit) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const out = fs.createWriteStream(filePath);
    let done = false;
    const fail = (e) => {
      if (done) return;
      done = true;
      try { out.destroy(); } catch { /* noop */ }
      reject(e);
    };
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > limit) { req.destroy(); fail(new Error('文件超过 400MB，请先裁剪或分段')); }
    });
    req.on('error', fail);
    out.on('error', fail);
    out.on('finish', () => { if (!done) { done = true; resolve(size); } });
    req.pipe(out);
  });
}

function chunkText(text, size) {
  const paras = text.split(/\n+/);
  const out = [];
  let cur = '';
  for (const p of paras) {
    if ((cur + p).length > size && cur) { out.push(cur); cur = p; }
    else cur += (cur ? '\n' : '') + p;
    while (cur.length > size) { out.push(cur.slice(0, size)); cur = cur.slice(size); }
  }
  if (cur) out.push(cur);
  return out;
}

async function chatOnce(cfg, messages, maxTokens) {
  const r = await fetch(cfg.baseUrl.replace(/\/$/, '') + '/chat/completions', {
    method: 'POST',
    headers: { Authorization: 'Bearer ' + cfg.apiKey, 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: cfg.llmModel, messages, temperature: 0.3, max_tokens: maxTokens }),
    signal: AbortSignal.timeout(180000)
  });
  const t = await r.text();
  if (!r.ok) throw new Error('分段提炼失败（HTTP ' + r.status + '）：' + t.slice(0, 200));
  try {
    const j = JSON.parse(t);
    return ((j.choices && j.choices[0] && j.choices[0].message && j.choices[0].message.content) || '').trim();
  } catch {
    return '';
  }
}

async function asrFile(cfg, filePath, sleepMs = 0) {
  const buf = await fsp.readFile(filePath);
  const filename = path.basename(filePath);
  const { body, contentType } = buildMultipart(
    { model: cfg.asrModel },
    { buffer: buf, filename, contentType: mimeOfAudio(filePath) }
  );
  const r = await fetch(cfg.baseUrl.replace(/\/$/, '') + '/audio/transcriptions', {
    method: 'POST',
    headers: { Authorization: 'Bearer ' + cfg.apiKey },
    body,
    signal: AbortSignal.timeout(240000)
  });
  const text = await r.text();
  if (!r.ok) throw new Error('语音识别失败（HTTP ' + r.status + '）：' + text.slice(0, 200));
  let data;
  try { data = JSON.parse(text); } catch { throw new Error('语音识别返回了无法解析的内容'); }
  return String(data.text || '').trim();
}

/* -------------------------------- 提示词模板 ------------------------------- */

const TEMPLATES = {
  general: {
    label: '通用笔记',
    prompt: [
      '请把下面的语音转写内容整理成一份干净、可直接阅读的中文笔记，用 Markdown 输出：',
      '1. 第一行用 `# ` 写一个不超过 14 个字的标题',
      '2. `## 摘要`：2-3 句话讲清楚这段话说的是什么',
      '3. `## 要点`：条目化罗列关键信息，合并重复、去掉语气词和口误，保留人名、数字、结论',
      '4. `## 待办`：只有原文确实提到要做的事才写，每条以 `- [ ] ` 开头，能看出负责人/时间就写上',
      '5. 最后单独一行写 `关键词：词1, 词2, 词3`（3-5 个）',
      '要求：只依据转写内容，不要编造；不要输出以上结构以外的解释或客套话。'
    ].join('\n')
  },
  meeting: {
    label: '会议纪要',
    prompt: [
      '你是资深会议记录员。把下面的语音转写整理成会议纪要，用 Markdown 输出：',
      '1. 第一行 `# ` 标题（会议主题，14 字以内）',
      '2. `## 结论`：本次会议达成的结论与共识',
      '3. `## 讨论要点`：按议题分组，每条写清谁说了什么、依据是什么',
      '4. `## 待办`：`- [ ] 事项 · 负责人 · 时间`，信息缺失就写「待确认」',
      '5. `## 待确认`：遗留问题、需要再问的事',
      '6. 最后单独一行写 `关键词：词1, 词2, 词3`',
      '要求：只依据转写内容，不要编造发言人姓名；不要输出结构以外的内容。'
    ].join('\n')
  },
  study: {
    label: '课堂学习',
    prompt: [
      '你是学习笔记助手。把下面的语音转写整理成复习用笔记，用 Markdown 输出：',
      '1. 第一行 `# ` 标题（知识点主题，14 字以内）',
      '2. `## 知识点`：条目化，概念先给定义再给说明，保留公式、数字、例子',
      '3. `## 易错点`：容易混淆或讲错的地方，没有就不写这一节',
      '4. `## 疑问`：原文里没讲透、需要再查的问题',
      '5. `## 复习清单`：`- [ ] ` 开头的自测题或要背的内容，3-5 条',
      '6. 最后单独一行写 `关键词：词1, 词2, 词3`',
      '要求：只依据转写内容，不要补充原文没有的知识点。'
    ].join('\n')
  },
  idea: {
    label: '灵感速记',
    prompt: [
      '你是创意搭档。把下面的语音转写整理成灵感卡片，用 Markdown 输出：',
      '1. 第一行 `# ` 标题（一句话点题，14 字以内）',
      '2. `## 核心想法`：3 句话以内讲清这个想法',
      '3. `## 为什么有价值`：列出 2-3 条理由',
      '4. `## 下一步`：`- [ ] ` 开头，可立刻执行的最小动作',
      '5. `## 可以延伸`：相关联想或变体，2-3 条',
      '6. 最后单独一行写 `关键词：词1, 词2, 词3`',
      '要求：顺着说话人的原意展开，不要另起话题。'
    ].join('\n')
  }
};

/* --------------------------------- 路由 ---------------------------------- */

/**
 * 转写：SSE 流式返回进度
 * 事件： {type:'stage'|'progress'|'done'|'error', ...}
 * 音频先落盘 → ffmpeg 探时长 → 超过 20 分钟就切段 → 逐段识别 → 拼接
 */
async function handleTranscribe(req, res) {
  res.writeHead(200, Object.assign({
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no'
  }, corsHeaders(req)));

  const send = (obj) => res.write('data: ' + JSON.stringify(obj) + '\n\n');
  const workDir = path.join(TMP_DIR, 'job-' + Date.now() + '-' + Math.random().toString(36).slice(2, 7));
  await fsp.mkdir(workDir, { recursive: true }).catch(() => {});

  const inputFile = path.join(workDir, 'input' + extFromMime(req.headers['content-type'] || 'audio/webm'));

  try {
    const cfg = await readConfig();
    if (!cfg.apiKey) throw new Error('还没有填 API Key。请到「设置」里填入密钥后重试。');

    send({ type: 'stage', stage: 'upload', message: '正在接收音频' });
    const size = await saveStreamToFile(req, inputFile, MAX_UPLOAD);
    if (!size) throw new Error('没有收到音频数据');
    send({ type: 'stage', stage: 'probe', message: '正在读取时长' });

    let durationSec = 0;
    try { durationSec = await probeDuration(inputFile); } catch { durationSec = 0; }

    let parts = [inputFile];
    const needSplit = durationSec > MAX_PART_SEC + 5;
    if (needSplit) {
      send({ type: 'stage', stage: 'split', message: '音频较长，正在切段', durationSec });
      try {
        parts = await splitAudio(inputFile, workDir, MAX_PART_SEC);
      } catch (e) {
        parts = [inputFile]; // 切不了就整段硬上，失败再报错
        send({ type: 'stage', stage: 'split', message: '切段失败，改为整段识别' });
      }
    }

    const total = parts.length;
    let merged = '';
    for (let i = 0; i < total; i++) {
      send({ type: 'stage', stage: 'asr', part: i + 1, total, message: total > 1 ? `第 ${i + 1}/${total} 段识别中` : '识别中' });
      const text = await asrFile(cfg, parts[i]);
      if (text) merged += (merged ? '\n' : '') + text;
      send({ type: 'progress', part: i + 1, total, chars: merged.length });
    }

    if (!merged.trim()) throw new Error('没有识别出文字，可能是录音太短或没人声');
    send({ type: 'done', text: merged, parts: total, durationSec });
  } catch (e) {
    send({ type: 'error', message: e && e.message ? e.message : String(e) });
  } finally {
    res.end();
    fsp.rm(workDir, { recursive: true, force: true }).catch(() => {});
  }
}


async function handleSummarize(req, res) {
  let payload;
  try {
    payload = JSON.parse((await readBody(req, 2 * 1024 * 1024)).toString('utf8'));
  } catch {
    return sendJson(res, 400, { error: 'BAD_JSON', message: '请求格式不正确' }, req);
  }
  const transcript = String(payload.transcript || '').trim();
  if (!transcript) return sendJson(res, 400, { error: 'EMPTY', message: '转写内容为空' }, req);

  const tpl = TEMPLATES[payload.template] ? payload.template : 'general';
  const system = TEMPLATES[tpl].prompt;

  const cfg = await readConfig();
  if (!cfg.apiKey) {
    return sendJson(res, 400, { error: 'NO_KEY', message: '还没有填 API Key，请到「设置」里配置。' }, req);
  }

  const SSE_HEAD = Object.assign({
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no'
  }, corsHeaders(req));

  let messages = [
    { role: 'system', content: system },
    { role: 'user', content: '转写文本如下：\n\n' + transcript }
  ];

  // 长录音（如整节网课）：先分段提炼，再合并成一份完整笔记
  let mapInfo = null;
  if (transcript.length > LONG_TRANSCRIPT) {
    res.writeHead(200, SSE_HEAD);
    const blocks = chunkText(transcript, 4500);
    const notes = [];
    try {
      for (let i = 0; i < blocks.length; i++) {
        res.write('data: ' + JSON.stringify({ vn_stage: 'map', part: i + 1, total: blocks.length }) + '\n\n');
        const piece = await chatOnce(cfg, [
          {
            role: 'system',
            content: '你是速记员。把这段录音转写提炼成中文要点条目，保留数字、结论、例子、任务分工；不要编造，不要写客套话。'
          },
          { role: 'user', content: blocks[i] }
        ], 700);
        if (piece) notes.push(piece);
      }
    } catch (e) {
      return res.end(); // 头部已发，只能中断
    }
    mapInfo = { parts: blocks.length };
    messages = [
      { role: 'system', content: system },
      {
        role: 'user',
        content:
          `下面是一段约 ${Math.round(transcript.length / 300)} 分钟录音分 ${blocks.length} 段提炼出的提纲。` +
          '请把它们合并成一份完整、不重复的笔记，严格按前面的格式输出。\n\n' +
          notes.join('\n\n---\n\n')
      }
    ];
    res.write('data: ' + JSON.stringify({ vn_stage: 'merge' }) + '\n\n');
  } else {
    res.writeHead(200, SSE_HEAD);
  }

  let upstream;
  try {
    upstream = await fetch(cfg.baseUrl.replace(/\/$/, '') + '/chat/completions', {
      method: 'POST',
      headers: {
        Authorization: 'Bearer ' + cfg.apiKey,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        model: cfg.llmModel,
        messages,
        stream: true,
        temperature: 0.3,
        max_tokens: 2000
      }),
      signal: AbortSignal.timeout(180000)
    });
  } catch (e) {
    res.write('data: ' + JSON.stringify({ vn_error: '连不上大模型服务：' + e.message }) + '\n\n');
    return res.end();
  }

  if (!upstream.ok) {
    const t = await upstream.text();
    res.write('data: ' + JSON.stringify({ vn_error: 'AI 整理失败（HTTP ' + upstream.status + '）：' + t.slice(0, 200) }) + '\n\n');
    return res.end();
  }

  const reader = upstream.body.getReader();
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      res.write(Buffer.from(value));
    }
  } catch {
    /* 客户端断开或上游中断 */
  }
  res.end();
}

async function handleTestConfig(req, res) {
  const body = JSON.parse((await readBody(req, 64 * 1024)).toString('utf8') || '{}');
  const current = await readConfig();
  const cfg = Object.assign({}, current, body);
  if (!cfg.apiKey) return sendJson(res, 400, { ok: false, message: 'API Key 是空的' }, req);

  const started = Date.now();
  try {
    const r = await fetch(cfg.baseUrl.replace(/\/$/, '') + '/chat/completions', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + cfg.apiKey, 'Content-Type': 'application/json' },
      body: JSON.stringify({
        model: cfg.llmModel,
        messages: [{ role: 'user', content: '只回复两个字：可用' }],
        max_tokens: 8
      }),
      signal: AbortSignal.timeout(30000)
    });
    const t = await r.text();
    if (!r.ok) return sendJson(res, 200, { ok: false, message: 'HTTP ' + r.status + '：' + t.slice(0, 200) }, req);
    return sendJson(res, 200, { ok: true, message: '对话模型连接正常（' + (Date.now() - started) + 'ms）' }, req);
  } catch (e) {
    return sendJson(res, 200, { ok: false, message: '连接失败：' + e.message }, req);
  }
}

function serveStatic(req, res, pathname) {
  let rel = decodeURIComponent(pathname);
  if (rel === '/' || rel === '') rel = '/index.html';
  const filePath = path.normalize(path.join(PUBLIC_DIR, rel));
  if (!filePath.startsWith(PUBLIC_DIR)) {
    res.writeHead(403);
    return res.end('Forbidden');
  }
  fs.stat(filePath, (err, st) => {
    if (err || !st.isFile()) {
      if (path.extname(filePath) === '' ) {
        // 单页应用回退
        return serveStatic(req, res, '/index.html');
      }
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      return res.end('Not found');
    }
    const ext = path.extname(filePath).toLowerCase();
    const immutable = ext === '.png' || ext === '.svg' || ext === '.ico';
    res.writeHead(200, {
      'Content-Type': MIME[ext] || 'application/octet-stream',
      'Content-Length': st.size,
      'Cache-Control': immutable ? 'public, max-age=86400' : 'no-cache'
    });
    fs.createReadStream(filePath).pipe(res);
  });
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://' + (req.headers.host || 'localhost'));
  const p = url.pathname;
  try {
    if (req.method === 'OPTIONS') {
      res.writeHead(204, corsHeaders(req));
      return res.end();
    }
    if (p === '/api/status' && req.method === 'GET') {
      const cfg = await readConfig();
      return sendJson(res, 200, Object.assign(publicConfig(cfg), { lanIps: lanAddresses(), port: PORT }), req);
    }
    if (p === '/api/config' && req.method === 'POST') {
      const body = JSON.parse((await readBody(req, 64 * 1024)).toString('utf8') || '{}');
      const patch = {};
      for (const k of ['baseUrl', 'apiKey', 'asrModel', 'llmModel', 'language']) {
        if (typeof body[k] === 'string') patch[k] = body[k].trim();
      }
      const cfg = await writeConfig(patch);
      return sendJson(res, 200, publicConfig(cfg), req);
    }
    if (p === '/api/config/test' && req.method === 'POST') return handleTestConfig(req, res);
    if (p === '/api/transcribe' && req.method === 'POST') return handleTranscribe(req, res);
    if (p === '/api/summarize' && req.method === 'POST') return handleSummarize(req, res);
    if (p.startsWith('/api/')) return sendJson(res, 404, { error: 'NOT_FOUND', message: '接口不存在' }, req);
    return serveStatic(req, res, p);
  } catch (e) {
    if (!res.headersSent) sendJson(res, 500, { error: 'SERVER', message: e.message }, req);
    else res.end();
  }
});

server.listen(PORT, HOST, () => {
  const ips = lanAddresses();
  console.log('');
  console.log('  拾音笔记 已启动');
  console.log('  本机浏览器：  http://localhost:' + PORT);
  for (const ip of ips) console.log('  手机（同一 Wi-Fi）：http://' + ip + ':' + PORT);
  console.log('  配置文件： ' + CONFIG_FILE);
  console.log('');
});
