package com.voicenote.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.util.Base64;
import android.view.KeyEvent;
import android.widget.Toast;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ValueCallback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 拾音笔记 v2 主界面：网页 UI + 原生录音前台服务桥接。
 * 录音与端上识别由 RecorderService 负责（可锁屏/切后台），网页只负责展示与整理。
 */
public class MainActivity extends Activity implements RecorderBus.Sink {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/index.html";
    private static final int REQ_MIC = 1001;
    private static final int REQ_FILE = 1002;
    private static final int REQ_TREE = 1003;
    private static final int REQ_ROOT = 1004;
    private static final String PREF_VAULT = "vault_uri";
    private static final String PREF_ROOT = "vault_root_uri";

    private WebView web;
    private PermissionRequest pendingMic;
    private LocalServer server;
    private ValueCallback<Uri[]> filePathCallback;
    private Uri vaultTree;
    private Uri rootTree;
    private String pendingName;
    private String pendingMarkdown;
    private boolean pendingInstall;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        if (requestCode == REQ_TREE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                vaultTree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(vaultTree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                getPreferences(MODE_PRIVATE).edit().putString(PREF_VAULT, vaultTree.toString()).apply();
                callJs("window.__vnOnVault&&window.__vnOnVault(" + JSONObject.quote(vaultLabel()) + ");");
                if (pendingMarkdown != null) {
                    String f = pendingName, m = pendingMarkdown;
                    pendingName = null;
                    pendingMarkdown = null;
                    writeToVault(f, m);
                }
            } else {
                pendingName = null;
                pendingMarkdown = null;
                callJs("window.__vnOnImport&&window.__vnOnImport('cancel','');");
            }
            return;
        }
        if (requestCode == REQ_ROOT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                rootTree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(rootTree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                getPreferences(MODE_PRIVATE).edit().putString(PREF_ROOT, rootTree.toString()).apply();
                if (pendingInstall) {
                    pendingInstall = false;
                    doInstallPlugin(rootTree);
                }
            } else {
                pendingInstall = false;
                callJs("window.__vnOnPlugin&&window.__vnOnPlugin('cancel','');");
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private Uri getVault() {
        if (vaultTree == null) {
            try {
                String s = getPreferences(MODE_PRIVATE).getString(PREF_VAULT, "");
                if (s != null && s.length() > 0) vaultTree = Uri.parse(s);
            } catch (Throwable ignored) {
            }
        }
        return vaultTree;
    }

    private String vaultLabel() {
        Uri u = getVault();
        if (u == null) return "";
        try {
            String id = DocumentsContract.getTreeDocumentId(u);
            int i = id.indexOf(':');
            return i >= 0 ? id.substring(i + 1) : id;
        } catch (Throwable t) {
            return u.toString();
        }
    }

    /* ------------------------- Obsidian 插件一键安装 ------------------------- */

    private Uri getRoot() {
        if (rootTree == null) {
            try {
                String s = getPreferences(MODE_PRIVATE).getString(PREF_ROOT, "");
                if (s != null && s.length() > 0) rootTree = Uri.parse(s);
            } catch (Throwable ignored) {
            }
        }
        return rootTree;
    }

    private Uri suggestRootUri() {
        try {
            Uri v = getVault();
            if (v == null) return null;
            String id = DocumentsContract.getTreeDocumentId(v);
            int s = id.lastIndexOf('/');
            if (s <= 0) return null;
            return DocumentsContract.buildDocumentUri(v.getAuthority(), id.substring(0, s));
        } catch (Throwable t) {
            return null;
        }
    }

    private void pickVaultRoot(boolean forInstall) {
        pendingInstall = forInstall;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        Uri seed = suggestRootUri();
        if (seed != null) i.putExtra("android.provider.extra.INITIAL_URI", seed);
        try {
            startActivityForResult(i, REQ_ROOT);
        } catch (Throwable t) {
            pendingInstall = false;
            final String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            callJs("window.__vnOnPlugin&&window.__vnOnPlugin('error'," + JSONObject.quote(msg) + ");");
        }
    }

    private void installObsidianPlugin() {
        Uri root = getRoot();
        if (root != null) {
            doInstallPlugin(root);
            return;
        }
        callJs("window.__vnOnPlugin&&window.__vnOnPlugin('needroot','');");
        pickVaultRoot(true);
    }

    private boolean docExists(Uri tree, String docId) {
        try {
            Uri u = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            android.database.Cursor c = getContentResolver().query(u,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null);
            if (c != null) {
                boolean ok = c.moveToFirst();
                c.close();
                return ok;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private String ensureDir(Uri tree, String parentId, String name) throws IOException {
        String docId = parentId + "/" + name;
        if (docExists(tree, docId)) return docId;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
        Uri created = DocumentsContract.createDocument(getContentResolver(), parent,
                DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (created == null) throw new IOException("无法创建目录 " + name);
        return DocumentsContract.getDocumentId(created);
    }

    private void putText(Uri tree, String parentId, String name, String mime, String content) throws IOException {
        String docId = parentId + "/" + name;
        Uri target = null;
        if (docExists(tree, docId)) {
            target = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        } else {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
            target = DocumentsContract.createDocument(getContentResolver(), parent, mime, name);
        }
        if (target == null) throw new IOException("无法创建 " + name);
        OutputStream os = getContentResolver().openOutputStream(target, "wt");
        if (os == null) throw new IOException("无法写入 " + name);
        os.write(content.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();
    }

    private String getText(Uri tree, String parentId, String name) {
        String docId = parentId + "/" + name;
        if (!docExists(tree, docId)) return null;
        InputStream is = null;
        try {
            is = getContentResolver().openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, docId));
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (is != null) is.close(); } catch (Throwable ignored) { }
        }
    }

    private String readAsset(String path) throws IOException {
        InputStream is = getAssets().open(path);
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            is.close();
        }
    }

    private void doInstallPlugin(final Uri root) {
        new Thread(() -> {
            try {
                String rootId = DocumentsContract.getTreeDocumentId(root);
                String obsId = rootId + "/.obsidian";
                if (!docExists(root, obsId)) {
                    runOnUiThread(() -> callJs("window.__vnOnPlugin&&window.__vnOnPlugin('notroot','');"));
                    return;
                }
                String pluginsId = ensureDir(root, obsId, "plugins");
                String bridgeId = ensureDir(root, pluginsId, "yinnote-bridge");
                putText(root, bridgeId, "main.js", "application/javascript", readAsset("plugin/main.js"));
                putText(root, bridgeId, "manifest.json", "application/json", readAsset("plugin/manifest.json"));

                String list = getText(root, obsId, "community-plugins.json");
                JSONArray arr;
                if (list == null || list.trim().length() == 0) {
                    arr = new JSONArray();
                } else {
                    try {
                        arr = new JSONArray(list.trim());
                    } catch (Throwable t) {
                        arr = new JSONArray();
                    }
                }
                boolean has = false;
                for (int i = 0; i < arr.length(); i++) {
                    if ("yinnote-bridge".equals(arr.optString(i))) {
                        has = true;
                        break;
                    }
                }
                if (!has) arr.put("yinnote-bridge");
                putText(root, obsId, "community-plugins.json", "application/json", arr.toString(2));

                runOnUiThread(() -> callJs("window.__vnOnPlugin&&window.__vnOnPlugin('ok','yinnote-bridge');"));
            } catch (final Throwable t) {
                final String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                runOnUiThread(() -> callJs("window.__vnOnPlugin&&window.__vnOnPlugin('error',"
                        + JSONObject.quote(msg) + ");"));
            }
        }, "vn-plugin").start();
    }

    private void writeToVault(final String fileName, final String markdown) {
        final Uri tree = getVault();
        if (tree == null) {
            callJs("window.__vnOnImport&&window.__vnOnImport('novault','');");
            return;
        }
        new Thread(() -> {
            try {
                String docId = DocumentsContract.getTreeDocumentId(tree);
                Uri dir = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                String name = uniqueName(tree, docId, fileName);
                Uri created = null;
                try {
                    created = DocumentsContract.createDocument(getContentResolver(), dir, "text/markdown", name);
                } catch (Throwable ignored) {
                }
                if (created == null) {
                    created = DocumentsContract.createDocument(getContentResolver(), dir, "text/plain", name);
                }
                if (created == null) throw new IOException("创建文件失败（目录可能没有写权限）");
                OutputStream os = getContentResolver().openOutputStream(created, "w");
                if (os == null) throw new IOException("无法写入文件");
                os.write(markdown.getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
                final String ok = name;
                runOnUiThread(() -> callJs("window.__vnOnImport&&window.__vnOnImport('ok',"
                        + JSONObject.quote(ok) + ");"));
            } catch (final Throwable t) {
                final String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                runOnUiThread(() -> callJs("window.__vnOnImport&&window.__vnOnImport('error',"
                        + JSONObject.quote(msg) + ");"));
            }
        }, "vn-obsidian").start();
    }

    private String uniqueName(Uri tree, String docId, String base) {
        String name = base == null ? "未命名笔记" : base.trim();
        if (!name.endsWith(".md")) name = name + ".md";
        java.util.HashSet<String> names = new java.util.HashSet<>();
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            android.database.Cursor c = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) names.add(c.getString(0));
                c.close();
            }
        } catch (Throwable ignored) {
        }
        if (!names.contains(name)) return name;
        String stem = name.substring(0, name.length() - 3);
        for (int i = 2; i < 500; i++) {
            String cand = stem + " " + i + ".md";
            if (!names.contains(cand)) return cand;
        }
        return stem + " " + System.currentTimeMillis() + ".md";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " VoiceNoteShell/2.0");
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setBackgroundColor(0xFFF4F5F8);

        web.addJavascriptInterface(new NativeBridge(), "VoiceNoteNative");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onConsoleMessage(String m, int l, String s) {
                android.util.Log.i("VNJS", s + ":" + l + " " + m);
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        boolean wantsAudio = false;
                        for (String r : request.getResources()) {
                            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsAudio = true;
                        }
                        if (!wantsAudio) {
                            request.deny();
                            return;
                        }
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                        } else {
                            pendingMic = request;
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                        }
                    }
                });
            }

            // 网页里的 <input type=file>（选音频文件 / 录音机导入）需要这里才能弹出系统选择器
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                try {
                    Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] accept = params == null ? null : params.getAcceptTypes();
                    boolean audioOnly = false;
                    if (accept != null) {
                        for (String a : accept) {
                            if (a != null && a.contains("audio")) audioOnly = true;
                        }
                    }
                    pick.setType(audioOnly ? "audio/*" : "*/*");
                    startActivityForResult(pick, REQ_FILE);
                    return true;
                } catch (Throwable t) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "打不开文件选择器", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        web.setWebViewClient(new WebViewClient());

        // 用本地 http 服务承载页面：页面是 http 源，请求电脑的 http 接口不会被混合内容拦截
        String url = START_URL;
        try {
            server = new LocalServer(getAssets());
            server.start(51888);
            url = "http://127.0.0.1:" + server.getPort() + "/index.html";
        } catch (IOException e) {
            // 退回到 assets 拦截方式
        }
        web.loadUrl(url);

        // 首启把安装包里的离线模型解出来（约 230MB，一次性），这样第一次点录音就不用等太久
        new Thread(() -> {
            try {
                AsrEngine.ensureModel(MainActivity.this, pct -> RecorderBus.state("准备离线模型 " + pct + "%"));
                RecorderBus.state("离线模型就绪，可以开始录音");
            } catch (Throwable t) {
                RecorderBus.state("模型准备失败：" + t);
                android.util.Log.e("VN", "ensureModel failed", t);
            }
        }, "vn-model").start();
    }

    /* -------------------- 网页 → 原生 -------------------- */

    public class NativeBridge {

        @JavascriptInterface
        public String version() {
            return "2.5";
        }

        @JavascriptInterface
        public boolean isRecording() {
            return RecorderBus.recording;
        }

        /**
         * 导入音频文件走端上模型：网页把文件字节以 base64 交过来，原生解码后
         * 用同一套 SenseVoice + 说话人区分跑一遍，结束再回调 __vnOnDone 生成笔记。
         * 这样没网、没配电脑服务也能导入。
         */
        @JavascriptInterface
        public void asrFile(final String base64, final String name) {
            new Thread(() -> {
                try {
                    if (RecorderBus.recording) {
                        callJs("window.__vnImportFail&&window.__vnImportFail('正在录音，先停下再导入');");
                        return;
                    }
                    byte[] raw = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
                    java.io.File dir = new java.io.File(getCacheDir(), "imported");
                    if (!dir.exists()) dir.mkdirs();
                    String safe = (name == null || name.trim().isEmpty()) ? "import" : name.replaceAll("[^\\w.\\u4e00-\\u9fa5-]", "_");
                    java.io.File src = new java.io.File(dir, "src-" + System.currentTimeMillis() + "-" + safe);
                    java.io.FileOutputStream o = new java.io.FileOutputStream(src);
                    try {
                        o.write(raw);
                    } finally {
                        o.close();
                    }
                    RecorderService.importFile(MainActivity.this, src, () ->
                            callJs("window.__vnImportDone&&window.__vnImportDone();"));
                } catch (Throwable t) {
                    callJs("window.__vnImportFail&&window.__vnImportFail(" + JSONObject.quote("导入失败：" + t) + ");");
                }
            }, "vn-import-bridge").start();
        }

        @JavascriptInterface
        public String currentText() {
            return RecorderBus.fullText;
        }

        /** 其他人/杂音里的语音，单独一条流 */
        @JavascriptInterface
        public String otherText() {
            return RecorderBus.otherText;
        }

        /** 两个人同时在说的句子（重叠），内容和主讲混在一起，只单独提示 */
        @JavascriptInterface
        public String mixedText() {
            return RecorderBus.mixedText;
        }

        /** 句子流水（带时间戳和说话人），前端用来把提问和回应配对做对比 */
        @JavascriptInterface
        public String lines() {
            return RecorderBus.linesJson();
        }

        /** {"speakers":2,"mainShare":0.83} */
        @JavascriptInterface
        public String speakerStats() {
            try {
                JSONObject o = new JSONObject();
                o.put("speakers", RecorderBus.speakers);
                o.put("mainShare", RecorderBus.mainShare);
                return o.toString();
            } catch (Throwable t) {
                return "{\"speakers\":1,\"mainShare\":1}";
            }
        }

        @JavascriptInterface
        public void start() {
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    return;
                }
                doStartService();
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                Intent i = new Intent(MainActivity.this, RecorderService.class).setAction(RecorderService.ACTION_STOP);
                startService(i);
            });
        }

        @JavascriptInterface
        public String lastWavPath() {
            return "";
        }

        /**
         * 把一篇笔记交给系统分享：优先定向给 Obsidian（包名 md.obsidian），
         * 没装或它不接分享时退到通用分享面板，都不行就复制到剪贴板。
         * 结果通过 window.__vnOnShare 回给网页。
         */
        @JavascriptInterface
        public void shareNote(final String fileName, final String markdown) {
            if (markdown == null || markdown.length() == 0) return;
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, markdown);
                send.putExtra(Intent.EXTRA_TITLE, fileName);
                send.putExtra(Intent.EXTRA_SUBJECT, fileName);

                // 1) 定向 Obsidian：装了就一步到位，不弹一堆无关应用
                Intent direct = new Intent(send);
                direct.setPackage("md.obsidian");
                try {
                    startActivity(direct);
                    notifyShare("obsidian");
                    return;
                } catch (Throwable ignored) {
                    // 没装 Obsidian，或它没声明接收 text/plain
                }

                // 2) 通用分享面板，让用户自己选（其他 Markdown 应用也能收）
                try {
                    Intent chooser = Intent.createChooser(send, "导入到 Obsidian");
                    startActivity(chooser);
                    notifyShare("chooser");
                    return;
                } catch (Throwable ignored) {
                    // 系统里没有任何能收文本的应用
                }

                // 3) 兜底：复制全文
                copyMarkdown(fileName, markdown);
                notifyShare("clipboard");
            });
        }

        /* ---------------- 直接写进 Obsidian 文件夹（SAF 授权一次） ---------------- */

        @JavascriptInterface
        public boolean hasVault() {
            return getVault() != null;
        }

        @JavascriptInterface
        public String vaultLabel() {
            return MainActivity.this.vaultLabel();
        }

        @JavascriptInterface
        public void pickVaultFolder() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_TREE);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "打不开文件夹选择器", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void importToVault(final String fileName, final String markdown) {
            if (markdown == null || markdown.length() == 0) return;
            if (getVault() == null) {
                pendingName = fileName;
                pendingMarkdown = markdown;
                pickVaultFolder();
                callJs("window.__vnOnImport&&window.__vnOnImport('needfolder','');");
                return;
            }
            writeToVault(fileName, markdown);
        }

        /**
         * 走 Obsidian 插件：obsidian://yinnote?t=文件名&d=base64url(正文)
         * 插件收到后自己在库里的指定文件夹创建笔记，不需要任何存储权限。
         */
        @JavascriptInterface
        public void importViaPlugin(final String fileName, final String markdown) {
            if (markdown == null || markdown.length() == 0) return;
            runOnUiThread(() -> {
                try {
                    String b64 = Base64.encodeToString(markdown.getBytes(StandardCharsets.UTF_8),
                            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                    Uri u = Uri.parse("obsidian://yinnote").buildUpon()
                            .appendQueryParameter("t", fileName)
                            .appendQueryParameter("d", b64)
                            .build();
                    Intent i = new Intent(Intent.ACTION_VIEW, u);
                    i.setPackage("md.obsidian");
                    startActivity(i);
                    notifyShare("plugin");
                } catch (Throwable t) {
                    // 没装 Obsidian 或它不收这个链接：退回写文件
                    importToVault(fileName, markdown);
                }
            });
        }

        /** 一键把内置的 Obsidian 插件装进库里（只写 .obsidian/plugins 下的官方位置）。 */
        @JavascriptInterface
        public void installObsidianPlugin() {
            runOnUiThread(MainActivity.this::installObsidianPlugin);
        }
    }

    private void notifyShare(String how) {
        callJs("window.__vnOnShare&&window.__vnOnShare(" + JSONObject.quote(how) + ");");
    }

    private void copyMarkdown(String fileName, String markdown) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(fileName, markdown));
            Toast.makeText(this, "没找到能接收笔记的应用，全文已复制", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "分享失败，长按正文手动复制", Toast.LENGTH_LONG).show();
        }
    }

    private void doStartService() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
        Intent i = new Intent(this, RecorderService.class).setAction(RecorderService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    /* -------------------- 原生 → 网页 -------------------- */

    private void callJs(String js) {
        if (web == null) return;
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    @Override
    public void onSentence(String fullText, int count) {
        callJs("window.__vnOnSentence&&window.__vnOnSentence(" + JSONObject.quote(fullText) + "," + count
                + "," + RecorderBus.speakers + "," + String.format(java.util.Locale.US, "%.3f", RecorderBus.mainShare) + ");");
    }

    @Override
    public void onOther(String otherText, int speakers, float mainShare) {
        callJs("window.__vnOnOther&&window.__vnOnOther(" + JSONObject.quote(otherText) + "," + speakers
                + "," + String.format(java.util.Locale.US, "%.3f", mainShare) + ");");
    }

    @Override
    public void onState(String state) {
        callJs("window.__vnOnState&&window.__vnOnState(" + JSONObject.quote(state) + ");");
    }

    @Override
    public void onDone(String fullText, String wavPath, String error) {
        callJs("window.__vnOnDone&&window.__vnOnDone(" + JSONObject.quote(fullText == null ? "" : fullText)
                + "," + JSONObject.quote(wavPath == null ? "" : wavPath)
                + "," + JSONObject.quote(error == null ? "" : error)
                + "," + JSONObject.quote(RecorderBus.otherText == null ? "" : RecorderBus.otherText)
                + "," + RecorderBus.speakers
                + "," + String.format(java.util.Locale.US, "%.3f", RecorderBus.mainShare)
                + "," + JSONObject.quote(RecorderBus.mixedText == null ? "" : RecorderBus.mixedText) + ");");
    }

    @Override
    protected void onStart() {
        super.onStart();
        RecorderBus.sink = this;
        levelTick = new Runnable() {
            @Override
            public void run() {
                if (RecorderBus.recording) {
                    float p = RecorderBus.peak;
                    callJs("window.__vnOnLevel&&window.__vnOnLevel(" + String.format(java.util.Locale.US, "%.4f", p) + ");");
                }
                handler.postDelayed(this, 200);
            }
        };
        handler.post(levelTick);
    }

    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable levelTick;

    @Override
    protected void onStop() {
        super.onStop();
        if (RecorderBus.sink == this) RecorderBus.sink = null;
        if (levelTick != null) handler.removeCallbacks(levelTick);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == REQ_MIC) {
            boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (pendingMic != null) {
                if (ok) pendingMic.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                else pendingMic.deny();
                pendingMic = null;
            }
            if (ok) doStartService();
        }
    }

    private static String mimeOf(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".webmanifest")) return "application/manifest+json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null) {
            web.evaluateJavascript(
                "(function(){var d=document.getElementById('detail');" +
                "if(d&&!d.hidden){d.hidden=true;var m=document.getElementById('detailMenu');if(m)m.hidden=true;return 'handled';}" +
                "return 'exit';})()",
                value -> {
                    if (value != null && value.contains("exit")) finish();
                });
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
