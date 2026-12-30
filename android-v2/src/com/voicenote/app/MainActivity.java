package com.voicenote.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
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

    private WebView web;
    private PermissionRequest pendingMic;
    private LocalServer server;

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
            return "2.0";
        }

        @JavascriptInterface
        public boolean isRecording() {
            return RecorderBus.recording;
        }

        @JavascriptInterface
        public String currentText() {
            return RecorderBus.fullText;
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
        callJs("window.__vnOnSentence&&window.__vnOnSentence(" + JSONObject.quote(fullText) + "," + count + ");");
    }

    @Override
    public void onState(String state) {
        callJs("window.__vnOnState&&window.__vnOnState(" + JSONObject.quote(state) + ");");
    }

    @Override
    public void onDone(String fullText, String wavPath, String error) {
        callJs("window.__vnOnDone&&window.__vnOnDone(" + JSONObject.quote(fullText == null ? "" : fullText)
                + "," + JSONObject.quote(wavPath == null ? "" : wavPath)
                + "," + JSONObject.quote(error == null ? "" : error) + ");");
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
