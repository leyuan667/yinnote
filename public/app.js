/* 拾音笔记 · 前端逻辑 */
(() => {
  'use strict';

  const $ = (s, r = document) => r.querySelector(s);
  const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
  const esc = (s) => String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');

  const TPL_LABEL = { general: '通用笔记', meeting: '会议纪要', study: '课堂学习', idea: '灵感速记' };

  /* APK 壳里的页面跑在 appassets.androidplatform.net，接口地址要指向电脑 */
  const IS_SHELL = /VoiceNoteShell/.test(navigator.userAgent) ||
    location.hostname === 'appassets.androidplatform.net';
  // localStorage 只持久化非敏感配置（服务地址、模板、草稿 ID）；
  // API 密钥不存前端，仅在电脑 server.js 的 data/config.json（已 0o600 权限）。
  let API_BASE = (localStorage.getItem('vn_api_base') || '').replace(/\/+$/, '');
  const api = (p) => API_BASE + p;

  let toastTimer = null;
  function toast(msg, ms = 2200) {
    const el = $('#toast');
    el.textContent = msg;
    el.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.remove('show'), ms);
  }

  const pad = (n) => String(n).padStart(2, '0');
  const fmtClock = (ms) => {
    const t = Math.max(0, Math.round(ms / 1000));
    return pad(Math.floor(t / 60)) + ':' + pad(t % 60);
  };
  function fmtWhen(ts) {
    const d = new Date(ts), now = new Date();
    const same = d.toDateString() === now.toDateString();
    const hm = pad(d.getHours()) + ':' + pad(d.getMinutes());
    if (same) return '今天 ' + hm;
    const y = new Date(now.getTime() - 864e5);
    if (d.toDateString() === y.toDateString()) return '昨天 ' + hm;
    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hm;
  }
  function fmtSize(b) {
    if (!b) return '';
    return b > 1048576 ? (b / 1048576).toFixed(1) + 'MB' : Math.round(b / 1024) + 'KB';
  }

  /* --------------------- 分享到 Obsidian（单篇 Markdown） -------------------- */

  const ymd = (ts) => {
    const d = new Date(ts || Date.now());
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate());
  };
  // 文件名里不能出现的字符一律替换掉，避免 Obsidian 落盘失败或覆盖同名文件
  const safeName = (s) => String(s || '')
    .replace(/[\\/:*?"<>|#^\[\]]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 60);

  function suggestFileName(note) {
    const t = safeName(note.title) || safeName((note.transcript || '').slice(0, 20)) || '未命名笔记';
    return ymd(note.createdAt) + ' ' + t;
  }

  // 单篇笔记 → 带 YAML frontmatter 的 Markdown；Obsidian 收到后直接变成属性 + 正文
  function buildNoteMarkdown(note) {
    const tags = (note.keywords || [])
      .map((k) => safeName(k).replace(/\s+/g, '-'))
      .filter(Boolean)
      .slice(0, 8);
    const created = new Date(note.createdAt || Date.now());
    const stamp = ymd(created) + ' ' + pad(created.getHours()) + ':' + pad(created.getMinutes());

    const lines = ['---',
      'title: ' + (safeName(note.title) || '未命名笔记'),
      'created: ' + stamp,
      'source: 拾音笔记',
      'template: ' + (TPL_LABEL[note.template] || '通用笔记')];
    if (note.durationMs) lines.push('duration: ' + fmtClock(note.durationMs));
    if (note.speakers > 1) {
      lines.push('speakers: ' + note.speakers);
      lines.push('main_share: ' + Math.round((note.mainShare || 1) * 100) + '%');
    }
    if (tags.length) lines.push('tags: [' + tags.join(', ') + ']');
    lines.push('---', '');

    const body = (note.markdown || '').trim();
    const transcript = (note.transcript || '').trim();
    let out = lines.join('\n') + (body || '> 还没有整理，下面只有转写原文。');
    if (transcript) {
      out += '\n\n> [!note]- 主讲人原始转写\n' + transcript.split('\n').map((l) => '> ' + l).join('\n');
    }
    const others = (note.otherText || '').trim();
    if (others) {
      out += '\n\n> [!quote]- 其他人 / 环境声里的语音（未计入要点）\n'
        + others.split('\n').map((l) => '> ' + l).join('\n');
    }
    const mixed = (note.mixedText || '').trim();
    if (mixed) {
      out += '\n\n> [!warning]- 重叠说话：两人同时开口（内容混杂，未计入要点）\n'
        + mixed.split('\n').map((l) => '> ' + l).join('\n');
    }
    return out + '\n';
  }

  // 直接写进 Obsidian：优先走插件（不用任何存储权限），也可强制走文件夹写入
  async function importToObsidian(note, mode) {
    if (!note) return;
    const md = buildNoteMarkdown(note);
    const name = suggestFileName(note);
    const N = window.VoiceNoteNative;
    if (NATIVE && N) {
      try {
        if (mode === 'file' && N.importToVault) { N.importToVault(name, md); return; }
        if (N.importViaPlugin) { N.importViaPlugin(name, md); return; }
        if (N.importToVault) { N.importToVault(name, md); return; }
      } catch (e) {
        // 继续下面的兜底
      }
    }
    // 浏览器/电脑上看页面时没有文件夹权限，退回复制
    try {
      await navigator.clipboard.writeText(md);
      toast('浏览器里没法直接写文件，已复制整篇笔记', 3200);
    } catch {
      toast('复制失败，长按正文手动选中');
    }
  }

  window.__vnOnImport = function (how, payload) {
    if (how === 'ok') toast('已写入 Obsidian：' + payload, 3600);
    else if (how === 'needfolder') toast('选一个 Obsidian 笔记文件夹，选一次以后就不用再选', 4000);
    else if (how === 'cancel') toast('没有选择文件夹，导入已取消', 3000);
    else if (how === 'novault') toast('还没设置 Obsidian 文件夹，去右上角菜单里选一下', 3600);
    else toast('写入失败：' + (payload || '未知原因'), 4000);
  };

  window.__vnOnVault = function (label) {
    toast('Obsidian 文件夹已设为：' + label, 3600);
    refreshObsState();
  };

  async function shareNote(note) {
    if (!note) return;
    const md = buildNoteMarkdown(note);
    const name = suggestFileName(note);

    // APK 里：交给原生发 Android 分享，优先定向 Obsidian
    if (NATIVE && window.VoiceNoteNative && window.VoiceNoteNative.shareNote) {
      try {
        window.VoiceNoteNative.shareNote(name, md);
        return;
      } catch (e) {
        // 老版本壳没有这个接口，继续往下走
      }
    }

    // 浏览器里：系统分享面板或剪贴板
    if (navigator.share) {
      try {
        await navigator.share({ title: name, text: md });
        return;
      } catch (e) {
        if (e && e.name === 'AbortError') return;
      }
    }
    try {
      await navigator.clipboard.writeText(md);
      toast('已复制整篇笔记，去 Obsidian 新建笔记粘贴即可', 3200);
    } catch {
      toast('复制失败，长按正文手动选中');
    }
  }

  window.__vnOnShare = function (how) {
    if (how === 'plugin') toast('已交给 Obsidian 插件，稍等就会出现在笔记里', 3600);
    else if (how === 'obsidian') toast('已交给 Obsidian，选个位置保存就好', 3000);
    else if (how === 'chooser') toast('在分享面板里选 Obsidian（或其他 Markdown 应用）', 3200);
    else toast('没找到能接收笔记的应用，全文已复制', 3200);
  };

  /* ------------------------------- 本地存储 ------------------------------- */

  const DB_NAME = 'voicenote';
  let dbp = null;
  function db() {
    if (!dbp) {
      dbp = new Promise((resolve, reject) => {
        const req = indexedDB.open(DB_NAME, 1);
        req.onupgradeneeded = () => {
          const d = req.result;
          if (!d.objectStoreNames.contains('notes')) d.createObjectStore('notes', { keyPath: 'id' });
          if (!d.objectStoreNames.contains('audio')) d.createObjectStore('audio');
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => reject(req.error);
      });
    }
    return dbp;
  }

  async function idbPut(store, value, key) {
    const d = await db();
    return new Promise((resolve, reject) => {
      const tx = d.transaction(store, 'readwrite');
      const r = key === undefined ? tx.objectStore(store).put(value) : tx.objectStore(store).put(value, key);
      r.onsuccess = () => resolve();
      r.onerror = () => reject(r.error);
    });
  }
  async function idbGet(store, key) {
    const d = await db();
    return new Promise((resolve, reject) => {
      const r = d.transaction(store, 'readonly').objectStore(store).get(key);
      r.onsuccess = () => resolve(r.result);
      r.onerror = () => reject(r.error);
    });
  }
  async function idbDel(store, key) {
    const d = await db();
    return new Promise((resolve, reject) => {
      const r = d.transaction(store, 'readwrite').objectStore(store).delete(key);
      r.onsuccess = () => resolve();
      r.onerror = () => reject(r.error);
    });
  }
  async function allNotes() {
    const d = await db();
    return new Promise((resolve, reject) => {
      const r = d.transaction('notes', 'readonly').objectStore('notes').getAll();
      r.onsuccess = () => resolve(r.result || []);
      r.onerror = () => reject(r.error);
    });
  }

  const uid = () => {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
    return Date.now().toString(36) + Math.random().toString(36).slice(2, 7);
  };
  const STATE = { draftId: localStorage.getItem('vn_draft') || null, notes: [], cfg: {}, detailId: null };

  /* -------------------------------- 渲染工具 ------------------------------- */

  function inlineMd(s) {
    return esc(s)
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
  }

  function mdToHtml(md) {
    const lines = String(md || '').split(/\r?\n/);
    let html = '', inUl = false;
    const closeUl = () => { if (inUl) { html += '</ul>'; inUl = false; } };
    for (const raw of lines) {
      const line = raw.trim();
      if (!line) { closeUl(); continue; }
      if (/^#{3,6}\s/.test(line)) { closeUl(); html += `<h2>${inlineMd(line.replace(/^#+\s*/, ''))}</h2>`; continue; }
      if (/^##\s/.test(line)) { closeUl(); html += `<h2>${inlineMd(line.replace(/^##\s*/, ''))}</h2>`; continue; }
      if (/^#\s/.test(line)) { closeUl(); html += `<h1>${inlineMd(line.replace(/^#\s*/, ''))}</h1>`; continue; }
      if (/^(关键词|关键字)\s*[:：]/.test(line)) {
        closeUl();
        const kw = line.replace(/^(关键词|关键字)\s*[:：]/, '').split(/[,，、;；]\s*/).filter(Boolean).slice(0, 6);
        html += `<div class="kw">${kw.map((k) => `<span>${esc(k)}</span>`).join('')}</div>`;
        continue;
      }
      if (/^[-*]\s*\[[ xX]\]/.test(line)) {
        if (!inUl) { html += '<ul>'; inUl = true; }
        const done = /\[[xX]\]/.test(line);
        html += `<li class="task"><span class="box${done ? ' on' : ''}"></span>${inlineMd(line.replace(/^[-*]\s*\[[ xX]\]\s*/, ''))}</li>`;
        continue;
      }
      if (/^[-*]\s+/.test(line)) {
        if (!inUl) { html += '<ul>'; inUl = true; }
        html += `<li>${inlineMd(line.replace(/^[-*]\s+/, ''))}</li>`;
        continue;
      }
      if (/^---+$/.test(line)) { closeUl(); html += '<hr>'; continue; }
      closeUl();
      html += `<p>${inlineMd(line)}</p>`;
    }
    closeUl();
    return html || '<p style="color:var(--ink-3)">（还没有内容）</p>';
  }

  function parseKeywords(md) {
    const m = String(md || '').match(/^(?:关键词|关键字)\s*[:：]\s*(.+)$/m);
    if (!m) return [];
    return m[1].split(/[,，、;；]\s*/).map((s) => s.trim()).filter(Boolean).slice(0, 6);
  }
  function stripKeywords(md) {
    return String(md || '').replace(/^(?:关键词|关键字)\s*[:：].*$/m, '').replace(/\n{3,}/g, '\n\n').trim();
  }
  function deriveTitle(md, fallbackText) {
    const m = String(md || '').match(/^#\s+(.+)$/m);
    if (m) return m[1].trim();
    const t = String(fallbackText || '').replace(/\s+/g, ' ').trim();
    return t ? t.slice(0, 16) : '未命名笔记';
  }
  function deriveSummary(md) {
    const body = stripKeywords(String(md || '').replace(/^#.*$/m, ''));
    const sec = body.match(/##\s*摘要\s*\n([\s\S]*?)(?=\n##|$)/);
    const src = sec ? sec[1] : body;
    const txt = src.split(/\n/).map((s) => s.replace(/^[-*]\s*/, '').trim())
      .filter((s) => s && !/^#{1,6}/.test(s)).join(' ');
    return txt.slice(0, 90);
  }

  /* --------------------------------- 视图切换 -------------------------------- */

  function switchView(name) {
    $$('.view').forEach((v) => v.classList.toggle('is-active', v.id === 'view-' + name));
    $$('.tab').forEach((t) => t.classList.toggle('is-active', t.dataset.view === name));
    if (name === 'notes') renderList();
    if (name === 'settings' && typeof refreshObsState === 'function') refreshObsState();
  }
  $('#tabbar').addEventListener('click', (e) => {
    const b = e.target.closest('.tab');
    if (b) switchView(b.dataset.view);
  });

  /* --------------------------------- 配置 --------------------------------- */

  async function loadStatus() {
    try {
      const r = await fetch(api('/api/status'));
      STATE.cfg = await r.json();
    } catch {
      STATE.cfg = { hasKey: false };
    }
    $('#baseUrl').value = STATE.cfg.baseUrl || '';
    $('#apiBase').value = API_BASE;
    $('#asrModel').value = STATE.cfg.asrModel || '';
    $('#llmModel').value = STATE.cfg.llmModel || '';
    $('#apiKey').placeholder = STATE.cfg.hasKey ? '已保存（想换就直接覆盖）' : 'sk-...';
    $('#keyState').textContent = STATE.cfg.hasKey ? '已配置，保存在本机' : '未配置';
    $('#keyState').style.color = STATE.cfg.hasKey ? 'var(--ok)' : 'var(--warn)';
  }

  let tplChoice = localStorage.getItem('vn_template') || 'general';
  function paintTplChips() {
    $$('#templateChips .chip').forEach((c) => c.classList.toggle('on', c.dataset.tpl === tplChoice));
  }
  $('#templateChips').addEventListener('click', (e) => {
    const b = e.target.closest('.chip');
    if (!b) return;
    tplChoice = b.dataset.tpl;
    localStorage.setItem('vn_template', tplChoice);
    paintTplChips();
  });

  /* 地址栏输入后自动记住并重载页面（少点一次保存，手机上更好操作） */
  let autoSaveCfg = null;
  $('#apiBase').addEventListener('input', () => {
    clearTimeout(autoSaveCfg);
    autoSaveCfg = setTimeout(() => {
      const raw = $('#apiBase').value.trim();
      if (!raw) return;
      let base = raw.replace(/\/+$/, '');
      if (!/^https?:\/\//i.test(base)) base = 'http://' + base;
      localStorage.setItem('vn_api_base', base);
      API_BASE = base;
      toast('服务地址已记住，正在应用…');
      setTimeout(() => location.reload(), 700);
    }, 1200);
  });

  $('#saveCfg').addEventListener('click', async () => {
    const rawBase = $('#apiBase').value.trim();
    API_BASE = rawBase ? rawBase.replace(/\/+$/, '') : '';
    if (rawBase) {
      if (!/^https?:\/\//i.test(API_BASE)) API_BASE = 'http://' + API_BASE;
      localStorage.setItem('vn_api_base', API_BASE);
    } else {
      localStorage.removeItem('vn_api_base');
    }
    const body = {
      baseUrl: $('#baseUrl').value.trim() || 'https://api.siliconflow.cn/v1',
      asrModel: $('#asrModel').value.trim() || 'FunAudioLLM/SenseVoiceSmall',
      llmModel: $('#llmModel').value.trim() || 'Qwen/Qwen2.5-7B-Instruct',
      apiKey: $('#apiKey').value.trim()
    };
    if (!body.apiKey) delete body.apiKey;
    try {
      const r = await fetch(api('/api/config'), {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
      });
      if (!r.ok) throw new Error('HTTP ' + r.status);
      STATE.cfg = await r.json();
      $('#apiKey').value = '';
      await loadStatus();
      toast('设置已保存');
    } catch (e) {
      await loadStatus();
      toast('服务地址已记下，但连不上电脑上的服务，检查地址和 Wi-Fi', 4600);
    }
  });

  $('#testCfg').addEventListener('click', async () => {
    const btn = $('#testCfg');
    btn.disabled = true; btn.textContent = '测试中…';
    try {
      const r = await fetch(api('/api/config/test'), {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          baseUrl: $('#baseUrl').value.trim() || STATE.cfg.baseUrl,
          llmModel: $('#llmModel').value.trim() || STATE.cfg.llmModel,
          apiKey: $('#apiKey').value.trim() || undefined
        })
      });
      const j = await r.json();
      toast(j.ok ? '✅ ' + j.message : '❌ ' + j.message, j.ok ? 2600 : 5200);
    } catch (e) {
      toast('测试失败：' + e.message, 4000);
    } finally {
      btn.disabled = false; btn.textContent = '测试连接';
    }
  });

  /* --------------------------- Obsidian 插件安装 --------------------------- */

  function refreshObsState() {
    const el = $('#obsState');
    if (!el) return;
    const N = window.VoiceNoteNative;
    let label = '';
    try { label = N && N.vaultLabel ? (N.vaultLabel() || '') : ''; } catch (e) { label = ''; }
    if (!N || !N.installObsidianPlugin) {
      el.textContent = '浏览器里没有插件安装能力，请在手机 App 里操作';
    } else if (label) {
      el.textContent = '笔记文件夹：' + label + '；已装插件可直接“存入 Obsidian”';
    } else {
      el.textContent = '插件没装：现在只能“写入文件夹”方式存笔记';
    }
  }

  const installBtn = $('#installPlugin');
  if (installBtn) {
    installBtn.addEventListener('click', () => {
      const N = window.VoiceNoteNative;
      if (N && N.installObsidianPlugin) {
        N.installObsidianPlugin();
      } else {
        toast('只有手机 App 里能装插件');
      }
    });
  }

  const pickVaultBtn = $('#pickVault');
  if (pickVaultBtn) {
    pickVaultBtn.addEventListener('click', () => {
      const N = window.VoiceNoteNative;
      if (N && N.pickVaultFolder) N.pickVaultFolder();
      else toast('只有手机 App 里能选择文件夹');
    });
  }

  window.__vnOnPlugin = function (how, payload) {
    if (how === 'ok') {
      toast('插件已装进库里，去 Obsidian 设置里启用「拾音笔记导入」', 6000);
    } else if (how === 'needroot') {
      toast('选 Obsidian 库的根目录（就是有 01 知识库 的那一层）', 5000);
    } else if (how === 'notroot') {
      toast('这个目录不是库根：请选 /sdcard/Obsidian 本身', 5200);
    } else if (how === 'cancel') {
      toast('没选目录，安装已取消', 2600);
    } else {
      toast('插件安装失败：' + (payload || '未知原因'), 5200);
    }
    refreshObsState();
  };

  refreshObsState();

  /* -------------------------------- 录音控制 ------------------------------- */

  const rec = {
    mediaRecorder: null, stream: null, chunks: [], startedAt: 0,
    elapsed: 0, timer: null, audioCtx: null, analyser: null, raf: null, paused: false,
    native: false
  };

  /* 原生录音通道（APK 里才有）：前台服务 + 端上识别，可锁屏/切后台 */
  const NATIVE = !!(window.VoiceNoteNative && window.VoiceNoteNative.start);

  window.__vnOnSentence = function (fullText, count, speakers, mainShare) {
    const el = $('#recHint');
    if (el) {
      const spk = speakers > 1
        ? ` · ${speakers} 个说话人，主讲占 ${Math.round((mainShare || 1) * 100)}%`
        : '';
      el.textContent = `端上识别中 · 主讲人已得 ${count} 句${spk}（可锁屏）`;
    }
  };

  // 其他人/杂音里的语音：只提示数量，不混进主讲人的转写
  window.__vnOnOther = function (otherText, speakers, mainShare) {
    const el = $('#otherHint');
    if (!el) return;
    const n = (otherText || '').split('\n').filter((x) => x.trim()).length;
    if (!n) { el.hidden = true; return; }
    el.hidden = false;
    el.textContent = `已忽略 ${n} 句其他人/杂音（识别到 ${speakers} 个声音，主讲占 ${Math.round((mainShare || 1) * 100)}%）`;
  };

  window.__vnOnState = function (state) {
    const el = $('#recHint');
    if (!el || !state) return;
    // 模型准备阶段的提示在待机时也要显示，否则第一次点录音会像卡住
    if (rec.native || state.indexOf('模型') >= 0) el.textContent = state;
  };

  window.__vnOnDone = async function (text, wavPath, error, otherText, speakers, mainShare, mixedText) {
    try {
      rec.native = false;
      cleanupRec();
      if (error) { toast(error, 4200); return; }
      let lines = [];
      try {
        if (window.VoiceNoteNative && window.VoiceNoteNative.lines) {
          lines = JSON.parse(window.VoiceNoteNative.lines() || '[]');
        }
      } catch (e) { lines = []; }
      let clean = (text || '').trim();
      if (clean.length < 2 && lines.length) {
        // 极端情况：全被判成重叠/他人，别把整段录音丢掉，退化成全部文本
        clean = lines.map((l) => l.text || '').join('\n').trim();
      }
      console.log('__vnOnDone len=', clean.length, 'other=', (otherText || '').length, 'mixed=', (mixedText || '').length, 'err=', error || '-');
      if (clean.length < 2) { toast('没有识别到内容，再说一次试试', 3600); return; }
      const dur = rec.elapsed || 0;
      const note = {
        id: uid(),
        createdAt: Date.now(),
        durationMs: dur,
        template: tplChoice,
        title: '新的录音',
        summary: '',
        keywords: [],
        transcript: clean,
        otherText: (otherText || '').trim(),
        mixedText: (mixedText || '').trim(),
        lines,
        speakers: speakers || 1,
        mainShare: mainShare || 1,
        markdown: '',
        status: 'transcribed',
        mime: 'audio/wav',
        wavPath: wavPath || '',
        native: true
      };
      await saveNote(note);
      STATE.draftId = note.id;
      localStorage.setItem('vn_draft', note.id);
      switchView('record');
      await renderDraft();
      toast('端上识别完成，正在整理成笔记');
      organize(note.id);
    } catch (e) {
      console.log('__vnOnDone failed:', e && e.message ? e.message : String(e));
      toast('收尾出错：' + (e && e.message ? e.message : e), 4200);
    }
  };

  async function startNativeRec() {
    rec.native = true;
    rec.startedAt = Date.now(); rec.elapsed = 0; rec.paused = false;
    window.VoiceNoteNative.start();
    $('#timer').textContent = '00:00';
    $('#recCard').classList.add('recording');
    $('#recSide').hidden = false;
    $('#recHint').textContent = '启动中…';
    clearInterval(rec.timer);
    rec.timer = setInterval(tick, 200);
    fakeWave();
  }

  function fakeWave() {
    const bars = wave.children;
    let t = 0;
    let quiet = 0;
    const loop = () => {
      if (!rec.native) { for (let i = 0; i < bars.length; i++) bars[i].style.height = '4px'; return; }
      t += 0.35;
      const lv = rec.level || 0; // 原生推送的真实电平 0~1
      for (let i = 0; i < bars.length; i++) {
        const wav = Math.sin(t + i * 0.7) * 0.5 + 0.5;
        bars[i].style.height = (4 + lv * (0.45 + wav * 0.55) * 30).toFixed(1) + 'px';
      }
      // 连续约 1.6 秒几乎没有电平，提示用户声音太小
      if (lv < 0.012) {
        quiet++;
        if (quiet > 95 && $('#recHint').textContent.indexOf('声音太小') < 0) {
          $('#recHint').textContent = '声音太小，几乎听不到 · 加大音量或靠近声源';
        }
      } else if (quiet) {
        quiet = 0;
        if ($('#recHint').textContent.indexOf('声音太小') >= 0) $('#recHint').textContent = '正在听，可以放后台';
      }
      rec.raf = requestAnimationFrame(loop);
    };
    loop();
  }

  window.__vnOnLevel = function (v) {
    const n = Number(v);
    if (!isFinite(n)) return;
    rec.level = Math.max(0, Math.min(1, n * 2.2)); // 说话峰值一般在 0.1~0.4，放大到可视范围
  };
  const wave = $('#wave');
  for (let i = 0; i < 28; i++) wave.appendChild(document.createElement('i'));

  function tick() {
    const now = Date.now();
    rec.elapsed = now - rec.startedAt;
    $('#timer').textContent = fmtClock(rec.elapsed);
  }

  function drawWave() {
    if (!rec.analyser) return;
    const data = new Uint8Array(rec.analyser.frequencyBinCount);
    rec.analyser.getByteFrequencyData(data);
    const bars = wave.children;
    const step = Math.floor(data.length / bars.length) || 1;
    for (let i = 0; i < bars.length; i++) {
      let sum = 0;
      for (let j = 0; j < step; j++) sum += data[i * step + j] || 0;
      const v = sum / step / 255;
      const h = Math.max(4, Math.min(32, 4 + v * 44));
      bars[i].style.height = h.toFixed(1) + 'px';
    }
    rec.raf = requestAnimationFrame(drawWave);
  }

  function pickMime() {
    const list = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/ogg;codecs=opus'];
    for (const m of list) {
      if (window.MediaRecorder && MediaRecorder.isTypeSupported(m)) return m;
    }
    return '';
  }

  async function startRec() {
    if (NATIVE) { startNativeRec(); return; }
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      toast('这个环境不能直接录音，请用「手机录音机导入」', 4000);
      return;
    }
    try {
      rec.stream = await navigator.mediaDevices.getUserMedia({
        audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true }
      });
    } catch (e) {
      const msg = e && e.name === 'NotAllowedError'
        ? '麦克风权限被拒绝，请在浏览器设置里允许'
        : '打不开麦克风：' + (e && e.message ? e.message : e);
      toast(msg, 4200);
      return;
    }
    const mime = pickMime();
    rec.chunks = [];
    try {
      rec.mediaRecorder = mime ? new MediaRecorder(rec.stream, { mimeType: mime }) : new MediaRecorder(rec.stream);
    } catch {
      rec.mediaRecorder = new MediaRecorder(rec.stream);
    }
    rec.mediaRecorder.ondataavailable = (e) => { if (e.data && e.data.size) rec.chunks.push(e.data); };
    rec.mediaRecorder.onstop = () => finishRec();
    rec.mediaRecorder.start(800);

    rec.audioCtx = new (window.AudioContext || window.webkitAudioContext)();
    const src = rec.audioCtx.createMediaStreamSource(rec.stream);
    rec.analyser = rec.audioCtx.createAnalyser();
    rec.analyser.fftSize = 256;
    rec.analyser.smoothingTimeConstant = .8;
    src.connect(rec.analyser);

    rec.startedAt = Date.now(); rec.elapsed = 0; rec.paused = false;
    $('#timer').textContent = '00:00';
    $('#recCard').classList.add('recording');
    $('#recSide').hidden = false;
    $('#recHint').textContent = '正在录音，再点一下结束';
    clearInterval(rec.timer);
    rec.timer = setInterval(tick, 200);
    drawWave();
  }

  function stopRec() {
    if (rec.native) {
      $('#recHint').textContent = '正在收尾识别…';
      $('#recCard').classList.remove('recording');
      window.VoiceNoteNative.stop();
      return;
    }
    if (rec.mediaRecorder && rec.mediaRecorder.state !== 'inactive') {
      try { rec.mediaRecorder.stop(); } catch { /* noop */ }
    }
    cleanupRec();
  }

  function cleanupRec() {
    clearInterval(rec.timer); rec.timer = null;
    cancelAnimationFrame(rec.raf); rec.raf = null;
    if (rec.stream) rec.stream.getTracks().forEach((t) => t.stop());
    rec.stream = null;
    if (rec.audioCtx) { rec.audioCtx.close().catch(() => {}); rec.audioCtx = null; }
    rec.analyser = null;
    $('#recCard').classList.remove('recording');
    $('#recSide').hidden = true;
    $('#recHint').textContent = '点一下，开始说话';
    const oh = $('#otherHint');
    if (oh) { oh.hidden = true; oh.textContent = ''; }
    $$('#wave i').forEach((b) => (b.style.height = '4px'));
  }

  async function finishRec() {
    if (!rec.chunks.length) { toast('没有录到声音'); return; }
    const blob = new Blob(rec.chunks, { type: rec.chunks[0].type || 'audio/webm' });
    rec.chunks = [];
    await createDraft(blob, rec.elapsed);
  }

  $('#recBtn').addEventListener('click', () => {
    if (rec.native) { stopRec(); return; }
    if (rec.mediaRecorder && rec.mediaRecorder.state !== 'inactive') { stopRec(); return; }
    if (rec.mediaRecorder && rec.mediaRecorder.state === 'paused') { stopRec(); return; }
    startRec();
  });

  $('#pauseBtn').addEventListener('click', () => {
    if (rec.native) { toast('端上录音不支持暂停，网课可以直接把 App 放后台', 3200); return; }
    if (!rec.mediaRecorder) return;
    if (rec.mediaRecorder.state === 'recording') {
      rec.mediaRecorder.pause();
      rec.paused = true;
      clearInterval(rec.timer);
      rec.pauseAt = Date.now();
      $('#pauseBtn').textContent = '继续';
      $('#recHint').textContent = '已暂停';
      $('#recSide').classList.add('paused');
    } else if (rec.mediaRecorder.state === 'paused') {
      rec.mediaRecorder.resume();
      rec.paused = false;
      rec.startedAt += Date.now() - rec.pauseAt;
      rec.timer = setInterval(tick, 200);
      $('#pauseBtn').textContent = '暂停';
      $('#recHint').textContent = '正在录音，再点一下结束';
    }
  });

  /* ------------------------------ 导入音频文件 ----------------------------- */

  $('#micImport').addEventListener('click', () => $('#micInput').click());
  $('#fileImport').addEventListener('click', () => $('#fileInput').click());

  function readBase64(file) {
    return new Promise((resolve, reject) => {
      const r = new FileReader();
      r.onload = () => {
        const s = String(r.result || '');
        const i = s.indexOf(',');
        if (i < 0) { reject(new Error('读取文件失败')); return; }
        resolve(s.slice(i + 1));
      };
      r.onerror = () => reject(new Error('读取文件失败'));
      r.readAsDataURL(file);
    });
  }

  async function onFilePicked(e) {
    const file = e.target.files && e.target.files[0];
    e.target.value = '';
    if (!file) return;
    const nativeImport = !!(window.VoiceNoteNative && window.VoiceNoteNative.asrFile);
    if (nativeImport) {
      // 端上模型直接识别，不连电脑、不走服务器
      if (file.size > 200 * 1024 * 1024) { toast('文件超过 200MB，请先裁剪一段再导入', 3600); return; }
      const dur = await probeDuration(file);
      rec.elapsed = dur || 0;
      toast(`正在用手机本地模型识别 ${(file.size / 1048576).toFixed(1)}MB 音频`, 3000);
      try {
        const b64 = await readBase64(file);
        await new Promise((resolve, reject) => {
          window.__vnImportDone = () => { window.__vnImportDone = null; window.__vnImportFail = null; resolve(); };
          window.__vnImportFail = (m) => { window.__vnImportDone = null; window.__vnImportFail = null; reject(new Error(m)); };
          window.VoiceNoteNative.asrFile(b64, file.name);
        });
      } catch (err) {
        toast(String((err && err.message) || err), 4200);
      }
      return;
    }
    if (file.size > 400 * 1024 * 1024) { toast('文件超过 400MB，请先裁剪一段再导入', 3600); return; }
    const mb = (file.size / 1048576).toFixed(1);
    if (file.size > 60 * 1024 * 1024) toast(`这是 ${mb}MB 的长录音，上传和切段会慢一些`, 3000);
    const dur2 = await probeDuration(file);
    const note = await createDraft(file, dur2);
    note.sizeBytes = file.size;
    await saveNote(note);
    toast('已导入，正在整理');
    organize(note.id);
  }
  $('#micInput').addEventListener('change', onFilePicked);
  $('#fileInput').addEventListener('change', onFilePicked);

  function probeDuration(file) {
    return new Promise((resolve) => {
      const url = URL.createObjectURL(file);
      const a = new Audio();
      let done = false;
      const fin = (v) => { if (done) return; done = true; URL.revokeObjectURL(url); resolve(v || 0); };
      a.preload = 'metadata';
      a.onloadedmetadata = () => fin(Math.round((a.duration || 0) * 1000));
      a.onerror = () => fin(0);
      a.src = url;
      setTimeout(() => fin(0), 4000);
    });
  }

  /* -------------------------------- 笔记数据 ------------------------------- */

  async function saveNote(note) {
    note.updatedAt = Date.now();
    await idbPut('notes', note);
    const i = STATE.notes.findIndex((n) => n.id === note.id);
    if (i >= 0) STATE.notes[i] = note; else STATE.notes.push(note);
    STATE.notes.sort((a, b) => b.createdAt - a.createdAt);
  }

  async function createDraft(blob, durationMs) {
    const note = {
      id: uid(),
      createdAt: Date.now(),
      durationMs: durationMs || 0,
      template: tplChoice,
      title: '新的录音',
      summary: '',
      keywords: [],
      transcript: '',
      markdown: '',
      status: 'recorded',
      mime: blob.type || 'audio/webm'
    };
    await idbPut('audio', blob, note.id);
    await saveNote(note);
    STATE.draftId = note.id;
    localStorage.setItem('vn_draft', note.id);
    switchView('record');
    await renderDraft();
    return note;
  }

  async function audioUrl(id) {
    const blob = await idbGet('audio', id);
    return blob ? URL.createObjectURL(blob) : '';
  }

  /* --------------------------------- 流水线 -------------------------------- */

  let running = false;

  async function organize(noteId) {
    if (running) { toast('正在处理上一条，稍等'); return; }
    const note = STATE.notes.find((n) => n.id === noteId);
    if (!note) return;
    running = true;
    note.status = 'transcribing';
    note.error = '';
    await saveNote(note);
    renderDraft();

    try {
      // 1) 转写（长录音服务端会自动切段，这里只负责显示进度）
      if (!note.transcript) {
        const blob = await idbGet('audio', noteId);
        if (!blob) throw new Error('找不到这段录音了');
        note.progress = { stage: 'upload', text: '正在上传' };
        renderDraft();
        const res = await transcribeStream(blob, (ev) => {
          note.progress = ev;
          renderDraft();
        });
        note.transcript = res.text;
        note.parts = res.parts;
        if (res.durationSec) note.durationMs = Math.round(res.durationSec * 1000);
        note.progress = null;
        note.status = 'transcribed';
        await saveNote(note);
        renderDraft();
      }

      // 2) 整理
      note.status = 'organizing';
      await saveNote(note);
      renderDraft();

      // 只有"有电脑服务地址 + 电脑端配了 Key + 不是演示模式"才走云端大模型，其余一律本地整理
      const localOnly = !API_BASE || !(STATE.cfg && STATE.cfg.hasKey);
      if (localOnly) {
        note.progress = { stage: 'organize', text: '本地整理中' };
        renderDraft();
        const md2 = localSummarize(note.transcript, note.template);
        note.markdown = md2;
        paintStreaming(md2);
        note.progress = null;
        note.markdown = (md2.trim() + interactionSection(note)).trim();
        note.title = deriveTitle(md2, note.transcript);
        note.summary = deriveSummary(md2);
        note.keywords = parseKeywords(md2);
        note.status = 'done';
        note.engine = 'local';
        await saveNote(note);
        renderDraft();
        return;
      }

      const md = await streamSummarize(note.transcript, note.template, (partial) => {
        note.markdown = partial;
        paintStreaming(partial);
      }, (st) => {
        note.progress = st;
        renderDraft();
      });
      note.progress = null;

      note.markdown = (md.trim() + interactionSection(note)).trim();
      note.title = deriveTitle(md, note.transcript);
      note.summary = deriveSummary(md);
      note.keywords = parseKeywords(md);
      note.status = 'done';
      await saveNote(note);
      renderDraft();
      toast('笔记已生成');
    } catch (e) {
      note.status = 'error';
      note.error = e && e.message ? e.message : String(e);
      await saveNote(note);
      renderDraft();
    } finally {
      running = false;
    }
  }

  function progressLabel(p) {
    if (!p) return '';
    let s = '处理中…';
    if (p.stage === 'upload') s = '正在上传';
    else if (p.stage === 'probe') s = '正在读取时长';
    else if (p.stage === 'split') s = '录音较长，正在切段';
    else if (p.stage === 'asr') s = p.total > 1 ? `识别中 · 第 ${p.part}/${p.total} 段` : '识别中';
    else if (p.stage === 'map') s = `分段提炼 · 第 ${p.part}/${p.total} 段`;
    else if (p.stage === 'merge') s = '合并成一份笔记';
    else if (p.stage === 'organize') s = '正在生成笔记';
    if (p.chars) s += ` · 已得 ${p.chars} 字`;
    return s;
  }

  async function transcribeStream(blob, onEvent) {
    const r = await fetch(api('/api/transcribe'), {
      method: 'POST',
      headers: { 'Content-Type': blob.type || 'audio/webm' },
      body: blob
    });
    if (!r.ok || !r.body) {
      const j = await r.json().catch(() => ({}));
      throw new Error(j.message || ('转写失败 HTTP ' + r.status));
    }
    const reader = r.body.getReader();
    const decoder = new TextDecoder('utf-8');
    let buf = '', result = null, errMsg = '';
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const parts = buf.split('\n\n');
      buf = parts.pop() || '';
      for (const part of parts) {
        const line = part.split('\n').find((l) => l.startsWith('data:'));
        if (!line) continue;
        let j;
        try { j = JSON.parse(line.slice(5).trim()); } catch { continue; }
        if (j.type === 'error') errMsg = j.message || '转写失败';
        else if (j.type === 'done') result = j;
        else if (j.type === 'progress') onEvent({ stage: 'asr', part: j.part, total: j.total, chars: j.chars });
        else if (j.type === 'stage') onEvent(j);
      }
    }
    if (!result) throw new Error(errMsg || '转写没有返回结果');
    return { text: result.text || '', parts: result.parts || 1, durationSec: result.durationSec || 0 };
  }

  async function streamSummarize(transcript, template, onDelta, onStage) {
    const r = await fetch(api('/api/summarize'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ transcript, template })
    });
    if (!r.ok) {
      const j = await r.json().catch(() => ({}));
      throw new Error(j.message || ('AI 整理失败 HTTP ' + r.status));
    }
    const reader = r.body.getReader();
    const decoder = new TextDecoder('utf-8');
    let buf = '', full = '', errMsg = '';
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const parts = buf.split('\n\n');
      buf = parts.pop() || '';
      for (const part of parts) {
        const line = part.split('\n').find((l) => l.startsWith('data:'));
        if (!line) continue;
        const data = line.slice(5).trim();
        if (data === '[DONE]') continue;
        try {
          const j = JSON.parse(data);
          if (j.vn_error) { errMsg = j.vn_error; continue; }
          if (j.vn_stage && onStage) { onStage({ stage: j.vn_stage, part: j.part, total: j.total }); continue; }
          const d = j.choices && j.choices[0] && j.choices[0].delta;
          const t = (d && (d.content || d.reasoning_content)) || '';
          if (t) { full += t; onDelta(full); }
        } catch { /* 忽略心跳 */ }
      }
    }
    if (!full.trim() && errMsg) throw new Error(errMsg);
    return full;
  }

  /* --------------------------------- 离线整理 --------------------------------
     不依赖电脑服务、不花 API 费，纯按转写内容抽取结构。
     质量不如大模型，但每一篇都跟着录音变，适合先跑通体验。
  --------------------------------------------------------------------------- */


  const LOCAL_STOP = new Set([    '我们', '你们', '他们', '这个', '那个', '这些', '那些', '然后', '就是', '可以', '一下', '时候',
    '因为', '所以', '现在', '什么', '这样', '那么', '还是', '已经', '如果', '没有', '知道', '大家',
    '其实', '这种', '那种', '一个', '不是', '可能', '应该', '比较', '一直', '出来', '进去', '东西',
    '这里', '那边', '首先', '另外', '而且', '但是', '不过', '的话', '有点', '一点', '是不是', '对吧',
    '这块', '这边', '一起', '差不多', '大概', '应该', '一下', '一个', '之前', '以后', '老师', '同学', '看完'
  ]);

  function cleanSentence(s) {
    let t = String(s || '').trim();
    for (let i = 0; i < 3; i++) {
      const before = t;
      t = t.replace(/^[\s，,、。！？!?；;：:]+/, '')
        .replace(/^(嗯|呃|哎|诶|对|好)/, '')
        .replace(/^(个?那个|这个|然后|就是|首先|另外|还有|最后|所以|但是|不过|而且|再一个|一个点|一上|接着)/, '')
        .replace(/^[\s，,、。！？!?；;：:]+/, '');
      if (t === before) break;
    }
    return t.replace(/[\s，,、。]+$/, '').trim();
  }

  function splitSentences(text) {
    const raw = String(text || '').split(/[。！？!?；;\n\r]+/);
    const out = [];
    const seen = new Set();
    raw.forEach((s) => {
      const t = cleanSentence(s);
      if (t.length < 5) return;
      const key = t.slice(0, 12);
      if (seen.has(key)) return;
      seen.add(key);
      out.push(t);
    });
    return out;
  }

  const LOCAL_WEAK_CH = new Set(['的', '了', '是', '个', '们', '和', '与', '就', '都', '也', '很', '再', '又',
    '在', '有', '把', '被', '给', '对', '从', '到', '这', '那', '我', '你', '他', '她', '它', '上', '下',
    '里', '中', '着', '过', '吗', '呢', '吧', '啊', '什', '么', '还', '要', '会', '能', '说', '不', '没', '越']);

  function localKeywords(text, sents) {
    const cnt = new Map();
    const bump = (w) => cnt.set(w, (cnt.get(w) || 0) + 1);
    const special = [];
    (String(text).match(/[A-Za-z][A-Za-z0-9+#.]{1,12}/g) || []).forEach((w) => {
      bump(w);
      if (!special.includes(w)) special.push(w);
    });
    (String(text).match(/\d+(?:\.\d+)?%/g) || []).forEach((w) => {
      bump(w);
      if (!special.includes(w)) special.push(w);
    });
    special.sort((a, b) => (cnt.get(b) || 0) - (cnt.get(a) || 0));

    const zh = String(text).replace(/[^\u4e00-\u9fa5]+/g, ' ');
    zh.split(/\s+/).forEach((seg) => {
      for (let i = 0; i + 2 <= seg.length; i++) {
        const w = seg.slice(i, i + 2);
        if (!LOCAL_STOP.has(w)) bump(w);
      }
    });

    const zhSorted = [...cnt.entries()]
      .filter(([w, c]) => c >= 3 && w.length === 2 && !LOCAL_STOP.has(w) && !/[A-Za-z0-9%]/.test(w)
        && !LOCAL_WEAK_CH.has(w[0]) && !LOCAL_WEAK_CH.has(w[1]))
      .sort((a, b) => b[1] - a[1]);
    const picked = special.slice(0, 2);
    for (const [w] of zhSorted) {
      if (picked.some((p) => p.indexOf(w) >= 0 || [...p].some((ch) => w.indexOf(ch) >= 0))) continue;
      picked.push(w);
      if (picked.length >= 3) break;
    }
    return picked.slice(0, 3);
  }

  function scoreSentence(s, kws) {
    let score = 0;
    kws.forEach((k) => { if (s.indexOf(k) >= 0) score += 2; });
    if (/\d/.test(s)) score += 1;
    if (/[A-Za-z]{2,}/.test(s)) score += 1;
    if (/要|需要|得|必须|负责|安排|结论|决定|重点|目标|原则|注意/.test(s)) score += 2;
    if (s.length >= 12 && s.length <= 45) score += 1;
    return score;
  }

  const TODO_ACTION = /(负责|安排|跟进|完成|交付|交一版|交个|确认|测算|算一下|做一下|给个|给一版|上线|跑通|对齐|验收|排期|发我|发一版|准备|整理|评审|复盘|测试|测一下|写一版|给我|重做|改成)/;
  const TODO_TIME = /(下?周[一二三四五六日天]|下周|本周|这周|月底|月初|年底|今天|明天|后天|\d{1,2}\s*[号日]|之前|以前|下班前)/;
  const NAME_BLOCK = /^(一|上|下|来|去|面|边|会|个|点|些|起|次|直|定|时|段|方|部)/;

  function localTodo(s) {
    if (!TODO_ACTION.test(s)) return null;
    let who = '';
    const m1 = s.match(/([\u4e00-\u9fa5]{2,3}?)(?=你|负责|这边|那边)/);
    if (m1 && !NAME_BLOCK.test(m1[1])) who = m1[1];
    if (!who) {
      const m2 = s.match(/([小老][\u4e00-\u9fa5])/);
      if (m2 && !NAME_BLOCK.test(m2[1].slice(1))) who = m2[1];
    }
    const when = (s.match(/(下?周[一二三四五六日天]|下周|本周|这周|月底之前|月底前|月底|月初|今天|明天|后天|年底|\d{1,2}\s*[号日])/) || [])[1] || '';
    // 既没负责人又没时间点的，多半是叙述而不是待办
    if (!who && !when) return null;
    const text = s.replace(/(我|你|他|她)$/, '').slice(0, 42).replace(/[\s，,、。]+$/, '');
    return { text, who, when };
  }

  /* --------------------- 其他人说了什么：对比与总结 --------------------- */

  const ASK_PAT = /(吗|呢|是不是|为什么|怎么|啥|什么|能不能|可不可以|可以吗|对吧|请问|问一下|不懂|没听懂|有问题|不懂|讲一遍|再说|？)/;
  const CHAT_PAT = /(空调|吃饭|饿|下课|几点|回去|手机|天气|困|喝水|厕所|外卖|充电|声音大|小声点|逛街|游戏)/;

  /** 从主讲全文提取主题词（2~4 字词 + 英文术语），用于判断其他人的话是否与课堂内容相关 */
  function otherTopicTerms(transcript, keywords) {
    const text = String(transcript || '');
    const cnt = new Map();
    const bump = (w) => cnt.set(w, (cnt.get(w) || 0) + 1);
    (text.match(/[A-Za-z][A-Za-z0-9+#.]{1,12}/g) || []).forEach((w) => bump(w));
    const zh = text.replace(/[^\u4e00-\u9fa5]+/g, ' ');
    zh.split(/\s+/).forEach((seg) => {
      for (let n = 2; n <= 4; n += 1) {
        for (let i = 0; i + n <= seg.length; i += 1) {
          const w = seg.slice(i, i + n);
          if (LOCAL_STOP.has(w)) continue;
          if ([...w].some((ch) => LOCAL_WEAK_CH.has(ch))) continue;
          if (w.length <= 2 && /^[一二三四五六七八九十百千万两几半第每各某该本此项些]/.test(w)) continue;
          bump(w);
        }
      }
    });
    const sorted = [...cnt.entries()]
      .filter(([w, c]) => c >= 2)
      .sort((a, b) => b[1] - a[1] || b[0].length - a[0].length);
    const picked = [];
    for (const [w] of sorted) {
      if (picked.some((p) => p.includes(w) || w.includes(p))) continue;
      picked.push(w);
      if (picked.length >= 8) break;
    }
    (keywords || []).forEach((k) => { if (k && !picked.includes(k)) picked.push(k); });
    return picked.slice(0, 12);
  }

  /** 判断一句「其他人的话」是需要记入笔记的内容，还是该排除的杂音/闲聊 */
  function otherSpeechRelevant(text, terms, mainText) {
    const t = String(text || '').trim();
    if (t.length < 4) return false;
    // 纯语气词 / 应答
    if (/^(嗯+|哦+|啊+|噢+|对+|是的|好的?|行|明白|懂了|知道了|收到|谢谢|哈哈+|ok)[。.!！?？\s]*$/i.test(t)) return false;
    const topicHits = terms.filter((k) => k && t.indexOf(k) >= 0).length;
    if (topicHits > 0) return true;
    // 含闲聊词且没碰到主题词 → 排除
    if (CHAT_PAT.test(t)) return false;
    // 与主讲内容共享至少一个非虚词双字词 → 相关
    const main = String(mainText || '');
    for (let i = 0; i + 1 < t.length; i += 1) {
      const bg = t.slice(i, i + 2);
      if (!/^[\u4e00-\u9fa5]{2}$/.test(bg)) continue;
      if (LOCAL_WEAK_CH.has(bg[0]) || LOCAL_WEAK_CH.has(bg[1])) continue;
      if (main.indexOf(bg) >= 0) return true;
    }
    // 课堂上的提问 / 追问
    if (ASK_PAT.test(t) && t.length >= 6) return true;
    return false;
  }

  // 其他人的发言按内容相关性筛选：相关的记入笔记，纯杂音/闲聊排除。
  function interactionSection(note) {
    const lines = Array.isArray(note && note.lines) ? note.lines : [];
    if (!lines.length) return '';
    // mixed 是「主讲和另一个人同时说话」的段，内容混在一起，既不算主讲也不算他人
    const mainLines = lines.filter((l) => l && l.tag === 'main' && l.text);
    const otherLines = lines.filter((l) => l && l.tag === 'other' && l.text);
    const mixedLines = lines.filter((l) => l && l.tag === 'mixed' && l.text);
    if (!otherLines.length && !mixedLines.length) return '';

    const mainText = mainLines.map((l) => l.text).join('\n') || (note.transcript || '');
    const kws = (note.keywords && note.keywords.length)
      ? note.keywords
      : localKeywords(mainText, splitSentences(mainText));
    const terms = otherTopicTerms(mainText, kws);
    const clip = (s, n) => (s.length > n ? s.slice(0, n) + '…' : s);
    const out = [];

    // 只把与课堂内容相关的「其他人的话」记入笔记；纯杂音/闲聊排除
    const relevant = [];
    let noise = 0;
    otherLines.forEach((o) => {
      const t = String(o.text || '').trim();
      const sec = Number(o.t) || 0;
      if (!otherSpeechRelevant(t, terms, mainText)) { noise += 1; return; }
      relevant.push({ sec, text: t });
    });

    if (relevant.length) {
      out.push('', '## 其他人发言（相关）');
      relevant.slice(0, 12).forEach((it) => {
        out.push(`- \`${fmtClock(Math.round(it.sec * 1000))}\` 「${clip(it.text, 80)}」`);
      });
      if (relevant.length > 12) out.push(`- …还有 ${relevant.length - 12} 句`);
    }

    // 相关提问 → 主讲回应 的配对
    const items = [];
    relevant.forEach((o) => {
      if (!ASK_PAT.test(o.text)) return;
      const sec = o.sec;
      const after = mainLines.find((m) => Number(m.t) >= sec && Number(m.t) - sec <= 15);
      const before = mainLines.slice().reverse().find((m) => Number(m.t) <= sec && sec - Number(m.t) <= 12);
      const resp = after || before || null;
      items.push({ sec, ask: true, who: o.text, resp: resp ? String(resp.text || '') : '' });
    });
    if (items.length) {
      out.push('', '### 互动与对比');
      items.slice(0, 8).forEach((it) => {
        const stamp = fmtClock(Math.round(it.sec * 1000));
        const q = clip(it.who, 58);
        const r = it.resp ? clip(it.resp, 58) : '（主讲没有直接回应）';
        out.push(`- \`${stamp}\` 其他人：「${q}」 → 主讲：「${r}」`);
      });
      const unanswered = items.filter((it) => it.ask && !it.resp).length;
      if (unanswered) out.push('', `> 其中 ${unanswered} 个提问没有听到主讲人的回应，可能需要补讲。`);
    }

    if (mixedLines.length) {
      out.push('', '### 重叠说话（两人同时开口）');
      out.push(`- 有 ${mixedLines.length} 句是主讲和另一个人同时说话，声音叠在一起、内容和主讲混杂，已从要点里剔除，需要的话回听这一段确认：`);
      mixedLines.slice(0, 5).forEach((m) => {
        out.push(`- \`${fmtClock(Math.round((Number(m.t) || 0) * 1000))}\` 「${clip(String(m.text || ''), 58)}」`);
      });
      if (mixedLines.length > 5) out.push(`- …还有 ${mixedLines.length - 5} 句`);
    }
    if (!relevant.length && !mixedLines.length) return '';
    if (noise > 0) out.push('', `> 已过滤 ${noise} 句杂音 / 与内容无关的闲聊。`);
    return out.join('\n');
  }

  /**
   * 生成总结性的笔记标题：从全文提取高频主题词（中文 2~4 字词 + 英文术语），
   * 组合成「主题词A与主题词B」的标题，不再截取原文单句片段。
   */
  function localTitle(transcript, kws) {
    const text = String(transcript || '');
    const cnt = new Map();
    const bump = (w) => cnt.set(w, (cnt.get(w) || 0) + 1);
    // 英文/数字术语
    (text.match(/[A-Za-z][A-Za-z0-9+#.]{1,12}/g) || []).forEach((w) => bump(w));
    // 中文 2~5 字 n-gram 统计（含 5 字短语，避免「嵌入式产品」被拆成「入式产品」这类碎片）
    const zh = text.replace(/[^\u4e00-\u9fa5]+/g, ' ');
    zh.split(/\s+/).forEach((seg) => {
      for (let n = 2; n <= 5; n += 1) {
        for (let i = 0; i + n <= seg.length; i += 1) {
          const w = seg.slice(i, i + n);
          if (LOCAL_STOP.has(w)) continue;
          if ([...w].some((ch) => LOCAL_WEAK_CH.has(ch))) continue;
          // 过滤「一块 / 一个 / 一种」这类数量词噪声
          if (w.length <= 2 && /^[一二三四五六七八九十百千万两几半第每各某该本此项些]/.test(w)) continue;
          bump(w);
        }
      }
    });
    // localKeywords 提取出的关键词也补充为候选
    kws.forEach((k) => { if (k && !cnt.has(k)) cnt.set(k, 1); });

    const scored = [...cnt.entries()]
      .filter(([w, c]) => c >= 3 || kws.includes(w))
      .filter(([w]) => w.length >= 2 && w.length <= 8)
      .map(([w, c]) => {
        const pos = text.indexOf(w);
        const early = pos >= 0 && pos < text.length * 0.4 ? 0.5 : 0; // 靠前出现的主题词略加分
        return { w, score: c * Math.min(w.length, 4) + early };
      })
      .sort((a, b) => b.score - a.score || b.w.length - a.w.length);

    // 互相包含或共享双字词（如「嵌入式」与「入式产品」）的词只留一个，最多取两个不同主题词；
    // 若某词被更高频/更长的候选短语完整包含（如「嵌入式」⊂「嵌入式产品」），优先取更完整的短语
    const picked = [];
    for (const item of scored) {
      if (picked.length >= 2) break;
      const w = item.w;
      const longerExists = scored.some((o) => o.w !== w && o.w.length > w.length && o.w.includes(w)
        && (cnt.get(o.w) || 0) >= 2);
      if (longerExists) continue;
      const overlaps = picked.some((p) => {
        if (p.w.includes(w) || w.includes(p.w)) return true;
        for (let i = 0; i + 1 < w.length; i += 1) {
          if (p.w.includes(w.slice(i, i + 2))) return true;
        }
        return false;
      });
      if (overlaps) continue;
      picked.push(item);
    }
    if (picked.length >= 2) {
      const title = picked[0].w + '与' + picked[1].w;
      if (title.length <= 16) return title;
    }
    if (picked.length === 1) {
      return picked[0].w;
    }
    return '拾音笔记';
  }

  function localSummarize(transcript, template) {
    const sents = splitSentences(transcript);
    if (!sents.length) return '';
    const kws = localKeywords(transcript, sents);
    const ranked = sents.map((s, i) => ({ s, i, score: scoreSentence(s, kws) }))
      .sort((a, b) => b.score - a.score || a.i - b.i);

    // 标题：从全文主题词生成总结性标题（主题词组合），不再截取原文片段
    const titleBase = localTitle(transcript, kws);

    // 摘要：取最高分的 1 个句子（过长时按逗号截到约 90 字）
    // 摘要：按分句拼到约 80 字；第一个分句太短时把下一整句分句补上，避免只剩半句
    const topClauses = String(ranked[0].s || '').split(/[，,、；;]/).map((x) => x.trim()).filter(Boolean);
    let summary = '';
    let summaryTruncated = false;
    for (const c of topClauses) {
      const next = summary ? summary + '，' + c : c;
      if (next.length <= 80) { summary = next; continue; }
      summaryTruncated = true;
      if (!summary) {
        summary = c.slice(0, 80);
      } else if (summary.length < 24 && next.length <= 140) {
        summary = next; // 第一个分句太短，补上完整下一分句
      }
      break;
    }
    if (!summary) { summary = ranked[0].s.slice(0, 80); summaryTruncated = true; }
    if (summaryTruncated) summary += '…';

    // 要点：整句优先；过长句子/摘要句未被摘要覆盖的分句按 ≤55 字分组；
    // 子串去重避免重复，摘要里已包含的分句不再重复
    const summaryKey = ranked[0].s.slice(0, 12);
    const normKey = (s) => String(s || '').replace(/[，,。；;！？!?、…\s]/g, '');
    const summaryNorm = normKey(summary);
    const points = [];
    const pointNorms = [];
    const addPoint = (raw) => {
      if (points.length >= 6) return;
      let t = String(raw || '').trim().replace(/[\s，,、。；;！？!?]+$/, '');
      if (t.length < 8) return;
      if (t.slice(0, 8) === titleBase.slice(0, 8)) return;
      const norm = normKey(t);
      if (!norm) return;
      if (pointNorms.some((p) => p.includes(norm) || norm.includes(p))) return;
      pointNorms.push(norm);
      points.push(t);
    };
    const clausesOf = (s) => String(s || '').split(/[，,、；;]/).map((x) => x.trim()).filter(Boolean);
    const groupsOf = (clauses) => {
      const out = [];
      let buf = '';
      for (const c of clauses) {
        const next = buf ? buf + '，' + c : c;
        if (buf && next.length > 55) { out.push(buf); buf = c; }
        else buf = next;
      }
      if (buf) out.push(buf);
      return out;
    };

    for (const item of ranked) {
      if (points.length >= 6) break;
      const s = String(item.s || '').trim();
      if (!s) continue;
      const isSummarySentence = item.s.slice(0, 12) === summaryKey;
      if (!isSummarySentence && s.length <= 60) {
        addPoint(s);
        continue;
      }
      let clauses = clausesOf(s);
      if (isSummarySentence) {
        // 摘要已包含的分句跳过，剩余分句进入要点，避免整段长句被摘要吞掉后丢失
        clauses = clauses.filter((c) => {
          const norm = normKey(c);
          return norm.length >= 4 && !summaryNorm.includes(norm);
        });
      }
      for (const g of groupsOf(clauses)) addPoint(g);
    }

    // 要点少于 3 条时，从全部分句按得分补充（摘要已包含的内容跳过，子串去重）
    if (points.length < 3) {
      const pool = [];
      ranked.forEach((item) => {
        clausesOf(item.s).forEach((c) => {
          if (c.length >= 8) pool.push({ c, score: scoreSentence(c, kws) });
        });
      });
      pool.sort((a, b) => b.score - a.score);
      for (const item of pool) {
        if (points.length >= 6) break;
        const norm = normKey(item.c);
        if (!norm || summaryNorm.includes(norm)) continue;
        addPoint(item.c);
      }
    }
    // 最后兜底：保证要点不为空
    if (!points.length) {
      const t = ranked[0].s.slice(0, 46).replace(/[\s，,、。；;]+$/, '');
      if (t.length >= 6) points.push(t + '…');
    }

    const todos = [];
    sents.forEach((s) => {
      const t = localTodo(s);
      if (!t) return;
      if (todos.some((x) => x.text.slice(0, 10) === t.text.slice(0, 10))) return;
      todos.push(t);
    });
    todos.sort((a, b) => (b.when ? 1 : 0) - (a.when ? 1 : 0));

    const tpl = template || 'general';
    const lines = ['# ' + reportTitle(titleBase, kws)];

    if (tpl === 'study') {
      lines.push('', '## 知识点');
      points.forEach((p) => lines.push('- ' + p));
      if (todos.length) {
        lines.push('', '## 复习清单');
        todos.slice(0, 4).forEach((t) => lines.push('- [ ] ' + t.text));
      }
    } else if (tpl === 'idea') {
      lines.push('', '## 核心想法', summary);
      if (points.length) {
        lines.push('', '## 可以延伸');
        points.slice(0, 3).forEach((p) => lines.push('- ' + p));
      }
      if (todos.length) {
        lines.push('', '## 下一步');
        todos.slice(0, 3).forEach((t) => lines.push('- [ ] ' + t.text));
      }
    } else if (tpl === 'meeting') {
      lines.push('', '## 摘要', summary);
      lines.push('', '## 讨论要点');
      points.forEach((p) => lines.push('- ' + p));
      if (todos.length) {
        lines.push('', '## 待办');
        todos.forEach((t) => lines.push('- [ ] ' + t.text + ' · ' + (t.who || '待确认') + ' · ' + (t.when || '待确认')));
      }
    } else {
      lines.push('', '## 摘要', summary);
      lines.push('', '## 要点');
      points.forEach((p) => lines.push('- ' + p));
      if (todos.length) {
        lines.push('', '## 待办');
        todos.forEach((t) => lines.push('- [ ] ' + t.text + ' · ' + (t.who || '待确认') + ' · ' + (t.when || '待确认')));
      }
    }
    if (kws.length) lines.push('', '关键词：' + kws.slice(0, 5).join(', '));
    return lines.join('\n');
  }

  function reportTitle(base, kws) {
    let t = (base || '').trim();
    if (t.length < 4) t = kws.slice(0, 3).join('');
    return t || '拾音笔记';
  }


  /* -------------------------------- 草稿界面 ------------------------------- */

  function stepRow(label, state) {
    return `<div class="step ${state}"><span class="dot2"></span>${esc(label)}</div>`;
  }

  async function renderDraft() {
    const area = $('#draft');
    if (STATE.draftId === null) {
      const n = STATE.notes.find((x) => x.status === 'recorded' || x.status === 'error' || x.status === 'done');
      STATE.draftId = n ? n.id : null;
    }
    const note = STATE.notes.find((n) => n.id === STATE.draftId);
    if (!note) { area.innerHTML = ''; return; }

    const url = await audioUrl(note.id);
    const tplName = TPL_LABEL[note.template] || '通用笔记';

    if (note.status === 'recorded' || note.status === 'error') {
      area.innerHTML = `
        <div class="card">
          <div class="card-head">
            <h3>${note.status === 'error' ? '整理中断了' : '录音准备好了'}</h3>
            <span class="meta">${fmtClock(note.durationMs)}${note.sizeBytes ? ' · ' + fmtSize(note.sizeBytes) : ''} · ${esc(fmtWhen(note.createdAt))}</span>
          </div>
          <div class="mini-rec">
            ${url ? `<audio controls preload="metadata" src="${url}"></audio>` : ''}
          </div>
          ${note.status === 'error' ? `<p class="hint" style="color:var(--rec);padding:10px 0 0">${esc(note.error || '')}</p>` : ''}
          <div class="btn-row">
            <button class="pill primary wide" data-act="go">${note.status === 'error' ? '重试整理' : 'AI 整理成笔记'}</button>
            <button class="pill" data-act="discard">丢弃</button>
          </div>
          <p class="fh">用「${esc(tplName)}」模板 · 可到设置里换</p>
        </div>`;
      area.querySelector('[data-act="go"]').onclick = () => organize(note.id);
      area.querySelector('[data-act="discard"]').onclick = () => discardDraft(note.id);
      return;
    }

    if (note.status === 'transcribing' || note.status === 'organizing') {
      area.innerHTML = `
        <div class="card">
          <div class="card-head"><h3>正在整理</h3><span class="meta">${fmtClock(note.durationMs)}</span></div>
          <div class="steps">
            ${stepRow(note.transcript ? '语音转写完成' : (note.progress && note.progress.stage !== 'map' && note.progress.stage !== 'merge' ? progressLabel(note.progress) : '语音转写中…'), note.transcript ? 'done' : note.status === 'transcribing' ? 'doing' : 'done')}
            ${stepRow(note.status === 'organizing' ? (note.progress ? progressLabel(note.progress) : 'AI 正在提炼要点…') : 'AI 整理', note.status === 'organizing' ? 'doing' : '')}
          </div>
          <div class="md" id="streamBox" style="margin-top:14px">${note.markdown ? mdToHtml(note.markdown) : ''}</div>
          ${note.transcript && !note.markdown ? `<p class="hint">已识别 ${note.transcript.length} 字，正在等 AI 输出…</p>` : ''}
        </div>`;
      return;
    }

    area.innerHTML = `
      <div class="card">
        <div class="card-head">
          <h3>最新笔记</h3>
          <span class="meta">${fmtClock(note.durationMs)} · ${esc(tplName)}</span>
        </div>
        <div class="md">${mdToHtml(note.markdown)}</div>
        <div class="btn-row">
          <button class="pill primary wide" data-act="open">打开</button>
          <button class="pill" data-act="again">再来一条</button>
        </div>
      </div>`;
    area.querySelector('[data-act="open"]').onclick = () => openDetail(note.id);
    area.querySelector('[data-act="again"]').onclick = () => {
      STATE.draftId = ''; localStorage.removeItem('vn_draft');
      renderDraft(); switchView('record');
    };
  }

  function paintStreaming(md) {
    const box = $('#streamBox');
    if (box) box.innerHTML = mdToHtml(md);
  }

  async function discardDraft(id) {
    await idbDel('notes', id);
    await idbDel('audio', id);
    STATE.notes = STATE.notes.filter((n) => n.id !== id);
    if (STATE.draftId === id) { STATE.draftId = null; localStorage.removeItem('vn_draft'); }
    renderDraft();
    toast('已丢弃');
  }

  /* --------------------------------- 列表 -------------------------------- */

  function renderList() {
    const list = $('#notesList');
    const q = ($('#search').value || '').trim().toLowerCase();
    let notes = STATE.notes.slice();
    if (q) {
      notes = notes.filter((n) => (n.title + ' ' + (n.summary || '') + ' ' + (n.markdown || '') + ' ' + (n.transcript || '') + ' ' + (n.keywords || []).join(' ')).toLowerCase().includes(q));
    }
    $('#noteCount').textContent = STATE.notes.length + ' 条';
    if (!notes.length) {
      list.innerHTML = `<div class="empty">
        <svg viewBox="0 0 24 24"><path d="M12 15a3 3 0 0 0 3-3V6a3 3 0 1 0-6 0v6a3 3 0 0 0 3 3Z"/><path d="M5 11a7 7 0 0 0 14 0"/></svg>
        <div>${q ? '没有匹配的笔记' : '还没有笔记，去录一段吧'}</div></div>`;
      return;
    }
    list.innerHTML = notes.map((n) => {
      const pending = n.status !== 'done';
      const desc = n.summary || (n.transcript ? n.transcript.slice(0, 80) : '等待整理');
      return `<div class="note-item${pending ? ' pending' : ''}" data-id="${n.id}">
        <span class="stripe"></span>
        <div class="note-body">
          <h4>${esc(n.title || '未命名笔记')}</h4>
          <p>${esc(desc)}</p>
          <div class="note-foot">
            <span>${esc(fmtWhen(n.createdAt))}</span>
            ${n.durationMs ? `<span>· ${fmtClock(n.durationMs)}</span>` : ''}
            ${pending ? '<span class="tag warn">待整理</span>' : ''}
            ${(n.keywords || []).slice(0, 2).map((k) => `<span class="tag">${esc(k)}</span>`).join('')}
          </div>
        </div>
      </div>`;
    }).join('');
  }

  $('#notesList').addEventListener('click', (e) => {
    const item = e.target.closest('.note-item');
    if (item) openDetail(item.dataset.id);
  });
  $('#search').addEventListener('input', renderList);

  /* --------------------------------- 详情页 ------------------------------- */

  async function openDetail(id) {
    const note = STATE.notes.find((n) => n.id === id);
    if (!note) return;
    STATE.detailId = id;
    const sheet = $('#detail');
    sheet.hidden = false;
    $('#detailMenu').hidden = true;
    $('#detailTitle').textContent = note.title || '笔记';

    const url = await audioUrl(id);
    const md = note.markdown || (note.transcript ? '> 还没有整理，下面只有转写原文。\n\n' + note.transcript : '');
    const spkMeta = note.speakers > 1
      ? ` · ${note.speakers} 个说话人，主讲占 ${Math.round((note.mainShare || 1) * 100)}%`
      : '';
    $('#detailBody').innerHTML = `
      <div class="meta" style="margin-bottom:14px">
        ${esc(fmtWhen(note.createdAt))} · ${fmtClock(note.durationMs || 0)} · ${esc(TPL_LABEL[note.template] || '通用笔记')}${esc(spkMeta)}
      </div>
      ${url ? `<div class="mini-rec" style="margin:0 0 16px"><audio controls preload="metadata" src="${url}"></audio></div>` : ''}
      <div class="md" id="detailMd">${mdToHtml(md)}</div>
      ${note.transcript ? `
        <div class="panel" style="margin-top:18px">
          <h3 style="cursor:pointer" id="tglTranscript">主讲人转写 ▾</h3>
          <div id="transcriptBox" hidden style="font-size:13.5px;color:var(--ink-2);line-height:1.75;margin-top:8px">${esc(note.transcript)}</div>
        </div>` : ''}
      ${note.otherText ? `
        <div class="panel" style="margin-top:12px">
          <h3 style="cursor:pointer" id="tglOther">其他人 / 杂音 ▾</h3>
          <div id="otherBox" hidden style="font-size:13.5px;color:var(--ink-2);line-height:1.75;margin-top:8px">${esc(note.otherText)}</div>
        </div>` : ''}
      ${note.mixedText ? `
        <div class="panel" style="margin-top:12px">
          <h3 style="cursor:pointer" id="tglMixed">重叠说话（两人同时开口）▾</h3>
          <div style="font-size:12.5px;color:var(--ink-3);margin-top:4px">这些句子是主讲和别人同时在说，声音叠在一起，已从要点里剔除</div>
          <div id="mixedBox" hidden style="font-size:13.5px;color:var(--ink-2);line-height:1.75;margin-top:8px">${esc(note.mixedText)}</div>
        </div>` : ''}
      <div class="btn-row" style="margin-bottom:10px">
        <button class="pill wide" id="editNote">编辑</button>
        <button class="pill wide" id="copyNote">复制</button>
      </div>
      <div class="btn-row" style="margin-top:0">
        <button class="pill primary wide" id="shareNote">存入 Obsidian</button>
      </div>`;

    const tgl = $('#tglTranscript');
    if (tgl) tgl.onclick = () => { const b = $('#transcriptBox'); b.hidden = !b.hidden; };
    const tgl2 = $('#tglOther');
    if (tgl2) tgl2.onclick = () => { const b = $('#otherBox'); b.hidden = !b.hidden; };
    const tgl3 = $('#tglMixed');
    if (tgl3) tgl3.onclick = () => { const b = $('#mixedBox'); b.hidden = !b.hidden; };

    $('#copyNote').onclick = async () => {
      const text = note.markdown || note.transcript || '';
      try { await navigator.clipboard.writeText(text); toast('已复制'); }
      catch { toast('复制失败，长按选中手动复制'); }
    };

    const shareBtn = $('#shareNote');
    if (shareBtn) shareBtn.onclick = () => importToObsidian(note);

    $('#editNote').onclick = () => {
      const box = $('#detailMd');
      if (!box) return;
      if (box.dataset.editing === '1') {
        note.markdown = box.querySelector('textarea').value;
        note.title = deriveTitle(note.markdown, note.transcript);
        note.summary = deriveSummary(note.markdown);
        note.keywords = parseKeywords(note.markdown);
        saveNote(note).then(() => { openDetail(id); renderList(); toast('已保存'); });
        return;
      }
      box.dataset.editing = '1';
      box.innerHTML = `<textarea class="edit">${esc(note.markdown || note.transcript || '')}</textarea>`;
      $('#editNote').textContent = '保存修改';
      box.querySelector('textarea').focus();
    };
  }

  $('#detailBack').addEventListener('click', () => {
    $('#detail').hidden = true;
    $('#detailMenu').hidden = true;
    renderDraft();
    renderList();
  });

  $('#detailMore').addEventListener('click', () => {
    $('#detailMenu').hidden = !$('#detailMenu').hidden;
  });

  $('#detailMenu').addEventListener('click', async (e) => {
    const b = e.target.closest('button');
    if (!b) return;
    const note = STATE.notes.find((n) => n.id === STATE.detailId);
    if (!note) return;
    $('#detailMenu').hidden = true;
    const act = b.dataset.act;

    if (act === 'copy') {
      try { await navigator.clipboard.writeText(note.markdown || note.transcript || ''); toast('已复制'); }
      catch { toast('复制失败'); }
    }
    if (act === 'export') {
      downloadFile((note.title || '笔记') + '.md', note.markdown || note.transcript || '');
      toast('已导出');
    }
    if (act === 'import') {
      importToObsidian(note);
    }
    if (act === 'importfile') {
      importToObsidian(note, 'file');
    }
    if (act === 'share') {
      shareNote(note);
    }
    if (act === 'vault') {
      if (NATIVE && window.VoiceNoteNative && window.VoiceNoteNative.pickVaultFolder) {
        window.VoiceNoteNative.pickVaultFolder();
      } else {
        toast('只有手机 App 里能选择文件夹');
      }
    }
    if (act === 'reorganize') {
      const order = ['general', 'meeting', 'study', 'idea'];
      const next = order[(order.indexOf(note.template) + 1) % order.length];
      note.template = next;
      note.markdown = '';
      note.status = note.transcript ? 'transcribed' : 'recorded';
      await saveNote(note);
      $('#detail').hidden = true;
      STATE.draftId = note.id;
      localStorage.setItem('vn_draft', note.id);
      switchView('record');
      toast('改用「' + TPL_LABEL[next] + '」重整');
      organize(note.id);
    }
    if (act === 'delete') {
      await idbDel('notes', note.id);
      await idbDel('audio', note.id);
      STATE.notes = STATE.notes.filter((n) => n.id !== note.id);
      if (STATE.draftId === note.id) { STATE.draftId = null; localStorage.removeItem('vn_draft'); }
      $('#detail').hidden = true;
      renderList(); renderDraft();
      toast('已删除');
    }
  });

  function downloadFile(name, text) {
    if (IS_SHELL) {
      navigator.clipboard.writeText(text)
        .then(() => toast('已复制全文，粘贴到笔记或聊天里就能保存', 3200))
        .catch(() => toast('复制失败，长按正文手动选'));
      return;
    }
    const blob = new Blob([text], { type: 'text/markdown;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = name.replace(/[\\/:*?"<>|]/g, '_');
    document.body.appendChild(a);
    a.click();
    setTimeout(() => { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
  }

  $('#exportAll').addEventListener('click', () => {
    if (!STATE.notes.length) { toast('还没有笔记'); return; }
    const txt = STATE.notes.slice().reverse().map((n) => {
      const head = `<!-- ${fmtWhen(n.createdAt)} · ${fmtClock(n.durationMs || 0)} -->\n`;
      return head + (n.markdown || n.transcript || '') + '\n\n---\n';
    }).join('\n');
    downloadFile('拾音笔记合集.md', txt);
    toast('已导出 ' + STATE.notes.length + ' 条');
  });

  /* -------------------------------- 环境提示 ------------------------------- */

  if (!window.isSecureContext) {
    const tip = $('#secureTip');
    tip.hidden = false;
    tip.textContent = '当前是 http 地址，浏览器不允许网页直接调麦克风。用「手机录音机导入」录完再选进来，效果一样。';
  }

  document.addEventListener('visibilitychange', () => {
    if (document.hidden && rec.mediaRecorder && rec.mediaRecorder.state === 'recording') {
      toast('切到后台可能中断录音，建议保持屏幕常亮', 3600);
    }
  });

  /* --------------------------------- 启动 -------------------------------- */

  async function boot() {
    paintTplChips();
    await loadStatus();
    STATE.notes = await allNotes();
    STATE.notes.sort((a, b) => b.createdAt - a.createdAt);
    if (STATE.draftId && !STATE.notes.some((n) => n.id === STATE.draftId)) {
      STATE.draftId = null; localStorage.removeItem('vn_draft');
    }
    if (!STATE.draftId) {
      const pending = STATE.notes.find((n) => n.status === 'recorded' || n.status === 'error');
      if (pending) { STATE.draftId = pending.id; localStorage.setItem('vn_draft', pending.id); }
    }
    await renderDraft();
    renderList();
    if (NATIVE && window.VoiceNoteNative.isRecording()) {
      rec.native = true;
      rec.startedAt = Date.now();
      $('#recCard').classList.add('recording');
      $('#recSide').hidden = false;
      $('#recHint').textContent = '端上识别中（可锁屏 / 切后台）';
      clearInterval(rec.timer);
      rec.timer = setInterval(tick, 200);
      fakeWave();
    }
    if (!IS_SHELL && 'serviceWorker' in navigator) {
      navigator.serviceWorker.register('/sw.js').catch(() => {});
    }
  }

  boot();
})();
