package com.chatdemo.deepseek;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * assets/www 静态站点的公共工具：路径解析、MIME 判定、整块读取。
 *
 * 主路径用 WebView 的 shouldInterceptRequest 直接把资源喂给页面（https origin），
 * 备用路径用 LocalAssetServer 起本机环回 http 服务，两处都复用这里的方法，
 * 避免同一套逻辑写两份、行为不一致。
 */
final class Assets {
    /** assets 下的站点根目录 */
    static final String WEB_ROOT = "www";

    private static final Map<String, String> MIME = new HashMap<>();

    static {
        MIME.put("html", "text/html");
        MIME.put("htm", "text/html");
        MIME.put("js", "application/javascript");
        MIME.put("mjs", "application/javascript");
        MIME.put("css", "text/css");
        MIME.put("json", "application/json");
        MIME.put("map", "application/json");
        MIME.put("txt", "text/plain");
        MIME.put("svg", "image/svg+xml");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("gif", "image/gif");
        MIME.put("webp", "image/webp");
        MIME.put("ico", "image/x-icon");
        MIME.put("woff", "font/woff");
        MIME.put("woff2", "font/woff2");
        MIME.put("ttf", "font/ttf");
        MIME.put("otf", "font/otf");
        MIME.put("wasm", "application/wasm");
        MIME.put("zip", "application/zip");
    }

    private Assets() {
    }

    /** 把 URL path 映射成 assets 里的相对路径（如 www/index.html），非法路径返回 null。 */
    static String resolve(String rawUrl) {
        String path = rawUrl == null ? "/" : rawUrl;
        int cut = path.indexOf('?');
        if (cut >= 0) {
            path = path.substring(0, cut);
        }
        cut = path.indexOf('#');
        if (cut >= 0) {
            path = path.substring(0, cut);
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(path, "UTF-8");
        } catch (Exception e) {
            decoded = path;
        }
        if (decoded.contains("..")) {
            return null;
        }
        if (decoded.isEmpty() || decoded.endsWith("/")) {
            decoded = decoded + "index.html";
        }
        if (!decoded.startsWith("/")) {
            decoded = "/" + decoded;
        }
        return WEB_ROOT + decoded;
    }

    /** 只取 MIME 主体（不带 charset），WebResourceResponse 需要分开设置。 */
    static String mimeType(String assetPath) {
        int dot = assetPath == null ? -1 : assetPath.lastIndexOf('.');
        if (dot >= 0 && dot < assetPath.length() - 1) {
            String ext = assetPath.substring(dot + 1).toLowerCase(Locale.US);
            String mime = MIME.get(ext);
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    /** 文本类资源返回 utf-8，二进制返回 null。 */
    static String charsetFor(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        if (mimeType.startsWith("text/")
                || mimeType.contains("json")
                || mimeType.contains("javascript")
                || mimeType.contains("svg")
                || mimeType.contains("xml")) {
            return "utf-8";
        }
        return null;
    }

    static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = is.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    static byte[] readAsset(AssetManager assets, String assetPath) throws IOException {
        InputStream is = assets.open(assetPath);
        try {
            return readAll(is);
        } finally {
            is.close();
        }
    }
}
