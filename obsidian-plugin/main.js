'use strict';

const { Plugin, Notice, PluginSettingTab, Setting, normalizePath } = require('obsidian');

const DEFAULTS = {
  folder: '01 知识库',
  openAfterCreate: false
};

function decodeBase64Url(s) {
  if (!s) return '';
  let t = String(s).replace(/-/g, '+').replace(/_/g, '/');
  while (t.length % 4 !== 0) t += '=';
  const bin = atob(t);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) bytes[i] = bin.charCodeAt(i);
  return new TextDecoder('utf-8').decode(bytes);
}

function safeName(raw) {
  const s = String(raw || '')
    .replace(/[\\/:*?"<>|#^\[\]]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  return s.slice(0, 80) || '未命名笔记';
}

function stamp() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + p(d.getMinutes());
}

module.exports = class YinNoteBridge extends Plugin {
  async onload() {
    const saved = await this.loadData();
    this.settings = Object.assign({}, DEFAULTS, saved || {});

    this.registerObsidianProtocolHandler('yinnote', (params) => this.handleImport(params));

    this.addSettingTab(new YinNoteSettingTab(this.app, this));
  }

  async handleImport(params) {
    try {
      const body = decodeBase64Url(params.d);
      if (!body) {
        new Notice('拾音笔记：链接里没有笔记内容');
        return;
      }
      const title = safeName(params.t || ('拾音笔记 ' + stamp()));
      const folder = String(params.f || this.settings.folder || '').replace(/^\/+|\/+$/g, '').trim();
      // 防御路径遍历：禁止 ..、以分隔符/盘符开头，只允许库内相对文件夹
      if (folder.includes('..') || folder.match(/^[/\\:]/) || folder.endsWith('/') || folder.endsWith('\\')) {
        throw new Error('非法的存放文件夹路径');
      }

      if (folder) {
        const exist = this.app.vault.getAbstractFileByPath(folder);
        if (!exist) {
          try {
            await this.app.vault.createFolder(folder);
          } catch (e) {
            // 目录已存在或并发创建，忽略
          }
        }
      }

      const base = folder ? folder + '/' : '';
      let path = normalizePath(base + title + '.md');
      if (this.app.vault.getAbstractFileByPath(path)) {
        let i = 2;
        let candidate = path;
        while (this.app.vault.getAbstractFileByPath(candidate) && i < 500) {
          candidate = normalizePath(base + title + ' ' + i + '.md');
          i += 1;
        }
        path = candidate;
      }

      const file = await this.app.vault.create(path, body);
      new Notice('拾音笔记已存入 ' + path, 5000);

      if (this.settings.openAfterCreate && file) {
        try {
          await this.app.workspace.getLeaf(false).openFile(file);
        } catch (e) {
          // 打开失败不影响已写入
        }
      }
    } catch (e) {
      new Notice('拾音笔记导入失败：' + (e && e.message ? e.message : String(e)), 8000);
    }
  }

  async saveSettings() {
    await this.saveData(this.settings);
  }
};

class YinNoteSettingTab extends PluginSettingTab {
  constructor(app, plugin) {
    super(app, plugin);
    this.plugin = plugin;
  }

  display() {
    const { containerEl } = this;
    containerEl.empty();
    containerEl.createEl('h2', { text: '拾音笔记导入' });

    new Setting(containerEl)
      .setName('存放文件夹')
      .setDesc('笔记写进库里这个文件夹，留空就是根目录')
      .addText((t) =>
        t.setValue(this.plugin.settings.folder).onChange(async (v) => {
          this.plugin.settings.folder = v.trim();
          await this.plugin.saveSettings();
        })
      );

    new Setting(containerEl)
      .setName('存入后自动打开')
      .setDesc('关闭时只在右下角提示已存入哪个文件')
      .addToggle((t) =>
        t.setValue(!!this.plugin.settings.openAfterCreate).onChange(async (v) => {
          this.plugin.settings.openAfterCreate = v;
          await this.plugin.saveSettings();
        })
      );

    containerEl.createEl('p', {
      text: '链接格式：obsidian://yinnote?t=标题&d=base64url 正文&f=可选文件夹'
    });
  }
}
