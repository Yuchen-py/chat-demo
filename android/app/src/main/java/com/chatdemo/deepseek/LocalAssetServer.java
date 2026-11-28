package com.chatdemo.deepseek;

import android.content.res.AssetManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 备用加载路径：把 assets/www 里的静态站点通过 http://127.0.0.1:<随机端口>/ 提供出来。
 *
 * 正常情况下页面走 MainActivity 的 shouldInterceptRequest（https origin，不需要明文许可），
 * 只有在拦截方式失败时才会回退到这里，所以它必须保持简单、独立、不依赖 WebView。
 *
 * 只监听 127.0.0.1，端口交给系统随机分配，外部不可见。
 */
final class LocalAssetServer {
    private static final String TAG = "DeepSeekAsset";

    private final AssetManager assets;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running = true;

    LocalAssetServer(AssetManager assets) {
        this.assets = assets;
    }

    /** 启动服务并返回首页地址。 */
    String start() throws IOException {
        serverSocket = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        // 用无界线程池：WebView 会同时打开多条连接，池子太小容易互相排队。
        pool = Executors.newCachedThreadPool();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "asset-http");
        t.setDaemon(true);
        t.start();
        return "http://127.0.0.1:" + serverSocket.getLocalPort() + "/index.html";
    }

    int port() {
        return serverSocket == null ? -1 : serverSocket.getLocalPort();
    }

    void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket socket = serverSocket.accept();
                socket.setSoTimeout(5000);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        serve(socket);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept failed", e);
                }
            } catch (RuntimeException e) {
                if (running) {
                    Log.w(TAG, "accept rejected", e);
                }
            }
        }
    }

    private void serve(Socket socket) {
        try {
            Socket s = socket;
            try {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                String requestLine = reader.readLine();
                if (requestLine == null) {
                    return;
                }
                String header;
                while ((header = reader.readLine()) != null && !header.isEmpty()) {
                    // 请求头不需要，读到空行为止
                }
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) {
                    write(out, 400, "Bad Request", "text/plain; charset=utf-8",
                            "bad request".getBytes("UTF-8"), false);
                    return;
                }
                boolean head = "HEAD".equalsIgnoreCase(parts[0]);
                String assetPath = Assets.resolve(parts[1]);
                if (assetPath == null) {
                    write(out, 403, "Forbidden", "text/plain; charset=utf-8",
                            "forbidden".getBytes("UTF-8"), head);
                    return;
                }
                byte[] body;
                try {
                    body = Assets.readAsset(assets, assetPath);
                } catch (IOException e) {
                    Log.w(TAG, "missing asset " + assetPath);
                    byte[] notFound = ("not found: " + parts[1]).getBytes("UTF-8");
                    write(out, 404, "Not Found", "text/plain; charset=utf-8", notFound, head);
                    return;
                }
                String type = Assets.mimeType(assetPath);
                String charset = Assets.charsetFor(type);
                write(out, 200, "OK", charset == null ? type : type + "; charset=" + charset, body, head);
            } finally {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "serve failed", e);
        }
    }

    private void write(OutputStream out, int code, String reason, String type, byte[] body, boolean head)
            throws IOException {
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        // 资源都是本地读取，统一走协商缓存，避免升级 APK 后仍用旧文件
        sb.append("Cache-Control: no-cache\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        if (!head) {
            out.write(body);
        }
        out.flush();
    }
}
