package com.voicenote.app;

import android.content.res.AssetManager;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 极简本地 HTTP 服务：把 assets/www 作为 http://127.0.0.1:port 提供出来。
 * 这样页面是 http 源，去请求电脑上的 http://192.168.x.x:3000 不会触发混合内容限制。
 */
public class LocalServer {

    private final AssetManager assets;
    private ServerSocket server;
    private volatile boolean running;
    private int port = 0;

    public LocalServer(AssetManager assets) {
        this.assets = assets;
    }

    public int getPort() {
        return port;
    }

    public void start(int preferredPort) throws IOException {
        try {
            server = new ServerSocket(preferredPort, 16, InetAddress.getByName("127.0.0.1"));
        } catch (IOException busy) {
            // 固定端口被占用时退回随机端口（会导致页面源变化、旧笔记不可见，但至少能用）
            server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        }
        port = server.getLocalPort();
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "vn-http").start();
                } catch (IOException e) {
                    break;
                }
            }
        }, "vn-http-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignore) {
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) return;
            // 读完请求头
            String line;
            int guard = 0;
            while ((line = readLine(in)) != null && !line.isEmpty() && guard++ < 100) {
                // ignore headers
            }
            String path = "/";
            String[] parts = requestLine.split(" ");
            if (parts.length >= 2) path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            if (path.equals("/") || path.isEmpty()) path = "/index.html";

            byte[] body = null;
            try {
                InputStream af = assets.open("www" + path);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = af.read(buf)) > 0) bos.write(buf, 0, n);
                af.close();
                body = bos.toByteArray();
            } catch (IOException missing) {
                body = null;
            }

            OutputStream out = sock.getOutputStream();
            PrintStream ps = new PrintStream(out);
            if (body == null) {
                ps.print("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                ps.flush();
                return;
            }
            ps.print("HTTP/1.1 200 OK\r\n");
            ps.print("Content-Type: " + mimeOf(path) + "\r\n");
            ps.print("Content-Length: " + body.length + "\r\n");
            ps.print("Cache-Control: no-store\r\n");
            ps.print("Access-Control-Allow-Origin: *\r\n");
            ps.print("Connection: close\r\n\r\n");
            ps.flush();
            out.write(body);
            out.flush();
        } catch (IOException ignore) {
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    public static String mimeOf(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".webmanifest")) return "application/manifest+json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }
}
