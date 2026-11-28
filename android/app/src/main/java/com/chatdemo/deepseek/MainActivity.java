package com.chatdemo.deepseek;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * DeepSeek 网页版的安卓外壳。
 *
 * 页面资源全部在 assets/www 里。主加载路径不经过网络：WebView 里把
 * https://appassets.androidplatform.net/... 的请求用 shouldInterceptRequest
 * 直接喂 assets，因此既不需要明文 HTTP 许可，也不依赖任何服务进程；
 * 万一拦截失效，还有 LocalAssetServer（127.0.0.1 环回 http）作为备用路径。
 *
 * 另外内置了一套启动诊断页：页面加载失败、拦截异常、渲染进程崩溃时会把
 * 失败原因和网页控制台日志直接画在屏幕上，便于定位问题。
 */
public class MainActivity extends Activity {
    private static final String TAG = "DeepSeekApp";
    private static final String TAG_CONSOLE = "DeepSeekConsole";
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_MIC = 1002;
    private static final String RES_AUDIO = "android.webkit.resource.AUDIO_CAPTURE";

    /** 拦截式加载使用的虚拟域名（Google 官方示例里就是这个） */
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    /** 页面加载超时，超时后切到诊断页 */
    private static final long LOAD_TIMEOUT_MS = 12000L;

    private WebView webView;
    private TextView splashLabel;
    private LocalAssetServer server;
    private String serverUrl;
    private ValueCallback<Uri[]> pendingFileCallback;
    private PermissionRequest pendingPermission;
    private boolean barDark;

    /** 当前页面是否已经真正加载完成 */
    private boolean pageReady;
    /** 是否已经切到 127.0.0.1 备用路径 */
    private boolean fallbackMode;
    /** 诊断页是否已经显示（避免重复触发） */
    private boolean diagnosticsShown;
    /** 最近一次失败原因，空串表示没失败 */
    private String lastError = "";
    /** 网页控制台日志（最多保留 60 条） */
    private final List<String> console = new ArrayList<>();

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final android.os.Handler barHandler = new android.os.Handler(Looper.getMainLooper());
    private final Runnable loadWatchdog = new Runnable() {
        @Override
        public void run() {
            if (pageReady) {
                return;
            }
            if (!fallbackMode) {
                // 主路径没在规定时间内就绪，自动切备用路径再试一次
                Log.w(TAG, "primary load timed out, trying fallback");
                loadFallback();
            } else {
                showDiagnostics("页面在 " + (LOAD_TIMEOUT_MS / 1000) + " 秒内没有加载完成"
                        + "（主路径与备用路径都已尝试）");
            }
        }
    };
    private final Runnable barSync = new Runnable() {
        @Override
        public void run() {
            syncSystemBarsWithPage();
            barHandler.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        boolean night = isNightMode();
        int bg = night ? Color.BLACK : Color.WHITE;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        webView = new WebView(this);
        webView.setBackgroundColor(bg);
        configureWebView();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 一层极简的"正在载入"文字：页面画出来之前用户看到的不是一片纯白，
        // 出问题时也能立刻区分"Activity 没起来"和"页面没渲染"。
        splashLabel = new TextView(this);
        splashLabel.setText("正在载入…");
        splashLabel.setTextSize(14);
        splashLabel.setGravity(Gravity.CENTER);
        splashLabel.setTextColor(night ? Color.WHITE : Color.BLACK);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(splashLabel, lp);
        setContentView(root);

        // 主题切换走 Activity 重建（uiMode 未拦截），这里统一把系统栏颜色对齐页面背景
        applyBarColors(night);

        // 先确认打包进 APK 的页面读得出来，这一步失败就没必要麻烦 WebView 了
        try {
            int size = Assets.readAsset(getAssets(), "www/index.html").length;
            if (size < 100) {
                throw new IOException("index.html 只有 " + size + " 字节");
            }
        } catch (Throwable t) {
            lastError = "内置页面读取失败：" + describe(t);
            showDiagnostics(lastError);
            return;
        }

        loadPrimary();
    }

    private void loadPrimary() {
        fallbackMode = false;
        pageReady = false;
        diagnosticsShown = false;
        lastError = "";
        uiHandler.removeCallbacks(renderProbe);
        showSplash();
        webView.loadUrl(APP_URL);
        startWatchdog();
    }

    /** 备用路径：本机环回 http 服务。 */
    private void loadFallback() {
        cancelWatchdog();
        pageReady = false;
        diagnosticsShown = false;
        lastError = "";
        uiHandler.removeCallbacks(renderProbe);
        showSplash();
        try {
            if (serverUrl == null) {
                server = new LocalAssetServer(getAssets());
                serverUrl = server.start();
            }
            fallbackMode = true;
            webView.loadUrl(serverUrl);
            startWatchdog();
        } catch (Throwable t) {
            lastError = "备用加载方式启动失败：" + describe(t);
            showDiagnostics(lastError);
        }
    }

    private void showSplash() {
        if (splashLabel != null) {
            splashLabel.setVisibility(View.VISIBLE);
        }
    }

    private void hideSplash() {
        if (splashLabel != null) {
            splashLabel.setVisibility(View.GONE);
        }
    }

    /**
     * 页面加载完成后再等几秒，确认 React 真的把内容渲染进了 #root。
     * 有些故障表现为"页面白屏但没有任何错误回调"，只能靠这一手发现。
     */
    private final Runnable renderProbe = new Runnable() {
        @Override
        public void run() {
            if (webView == null || diagnosticsShown || !pageReady) {
                return;
            }
            webView.evaluateJavascript(
                    "(function(){try{var r=document.getElementById('root');"
                            + "return r?String(r.childElementCount):'-1'}catch(e){return '-2'}})()",
                    new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            if (diagnosticsShown) {
                                return;
                            }
                            String v = value == null ? "" : value.replace("\"", "").trim();
                            if ("0".equals(v)) {
                                showDiagnostics("页面已经加载，但脚本没有渲染出任何内容"
                                        + "（多半是 JS 报错，详见下方控制台）");
                            } else if ("-2".equals(v)) {
                                showDiagnostics("页面脚本异常，读不到 #root 节点");
                            }
                        }
                    });
        }
    };

    private void startWatchdog() {
        uiHandler.removeCallbacks(loadWatchdog);
        uiHandler.postDelayed(loadWatchdog, LOAD_TIMEOUT_MS);
    }

    private void cancelWatchdog() {
        uiHandler.removeCallbacks(loadWatchdog);
    }

    private boolean isNightMode() {
        int mode = getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    /** 状态栏/导航栏跟着页面当前的明暗走（网页里可以单独切主题，和系统不必一致）。 */
    @SuppressWarnings("deprecation")
    private void applyBarColors(boolean dark) {
        int color = dark ? Color.BLACK : Color.WHITE;
        getWindow().setStatusBarColor(color);
        getWindow().setNavigationBarColor(color);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            flags = dark ? (flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                    : (flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = dark ? (flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
                        : (flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
            decor.setSystemUiVisibility(flags);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().setNavigationBarDividerColor(color);
        }
        barDark = dark;
    }

    /**
     * 读一次页面当前是深色还是浅色（页面上 body 带 light/dark class），
     * 用来把系统栏对齐。只做视觉同步，不碰页面任何逻辑。
     */
    private void syncSystemBarsWithPage() {
        if (webView == null) {
            return;
        }
        webView.evaluateJavascript(
                "(function(){try{var b=document.body;"
                        + "var d=b&&b.classList.contains('dark');"
                        + "if(!d){var bg=getComputedStyle(document.documentElement).backgroundColor||'';"
                        + "var m=bg.match(/\\d+/g);if(m&&m.length>=3){d=(+m[0]+ +m[1]+ +m[2])<384;}}"
                        + "return d?'1':'0'}catch(e){return '0'}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        boolean dark = value != null && value.contains("1");
                        if (dark != barDark) {
                            applyBarColors(dark);
                        }
                    }
                });
    }

    @SuppressWarnings("deprecation")
    private void configureWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        // content:// 必须放行：文件选择器/导入历史对话回传的就是 content URI，
        // 关掉会导致上传与导入拿不到文件内容。
        s.setAllowContentAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            s.setSafeBrowsingEnabled(true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // 网页自己是黑白主题，别让系统再叠一层自动暗色反转
            s.setAlgorithmicDarkeningAllowed(false);
        }

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, false);

        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        webView.addJavascriptInterface(new HostBridge(), "AndroidHost");
        webView.setWebViewClient(new AppWebViewClient());
        webView.setWebChromeClient(new AppWebChromeClient());
        webView.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                handleDownload(url, mimeType, contentDisposition);
            }
        });
    }

    /** 把 assets 里的一个文件包成 WebResourceResponse。 */
    private WebResourceResponse responseFor(String path) {
        String assetPath = Assets.resolve(path);
        if (assetPath == null) {
            return textResponse(403, "Forbidden", "forbidden: " + path);
        }
        try {
            byte[] data = Assets.readAsset(getAssets(), assetPath);
            String type = Assets.mimeType(assetPath);
            Log.d(TAG, "asset " + assetPath + " (" + data.length + " bytes)");
            return new WebResourceResponse(type, Assets.charsetFor(type), 200, "OK",
                    noStoreHeaders(), new ByteArrayInputStream(data));
        } catch (IOException e) {
            // 缺子资源（比如 favicon）很常见，不能算致命错误，也不该刷堆栈
            Log.w(TAG, "asset not found: " + assetPath);
            return textResponse(404, "Not Found", "asset not found: " + assetPath);
        }
    }

    private static Map<String, String> noStoreHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Access-Control-Allow-Origin", "*");
        return headers;
    }

    private static WebResourceResponse textResponse(int code, String reason, String text) {
        byte[] body = text.getBytes();
        return new WebResourceResponse("text/plain", "utf-8", code, reason,
                noStoreHeaders(), new ByteArrayInputStream(body));
    }

    // ---------------------------------------------------------------- 网页交互

    private final class AppWebViewClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri == null || !APP_HOST.equals(uri.getHost())) {
                return null;
            }
            String path = uri.getPath();
            return responseFor(path);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String host = uri.getHost();
            if (APP_HOST.equals(host) || "127.0.0.1".equals(host) || "localhost".equals(host)) {
                return false;
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
            if ("http".equals(scheme) || "https".equals(scheme)
                    || "mailto".equals(scheme) || "tel".equals(scheme)) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(MainActivity.this, "没有可以打开该链接的应用", Toast.LENGTH_SHORT).show();
                }
            }
            return true;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            // 只认"当前这一轮加载"的首页，避免主路径失败后的残留回调被误判成加载成功
            boolean ours;
            if (fallbackMode) {
                ours = serverUrl != null && url != null && url.startsWith(serverUrl);
            } else {
                ours = url != null && url.startsWith("https://" + APP_HOST);
            }
            if (ours) {
                hideSplash();
                if (lastError.isEmpty() && !diagnosticsShown) {
                    pageReady = true;
                    cancelWatchdog();
                    // 再等几秒确认脚本真的渲染了内容
                    uiHandler.removeCallbacks(renderProbe);
                    uiHandler.postDelayed(renderProbe, 6000L);
                }
            }
            syncSystemBarsWithPage();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request == null || !request.isForMainFrame()) {
                return;
            }
            String desc = error == null ? "" : String.valueOf(error.getDescription());
            String code = error == null ? "?" : String.valueOf(error.getErrorCode());
            Log.e(TAG, "main frame error " + code + " " + desc + " url=" + request.getUrl());
            if (!fallbackMode) {
                // 主路径失败先自动回退到本机环回 http，别急着弹诊断页
                lastError = "主路径加载失败（" + code + "）：" + desc;
                Toast.makeText(MainActivity.this, "正在尝试备用加载方式…", Toast.LENGTH_SHORT).show();
                loadFallback();
                return;
            }
            lastError = "页面加载失败（" + code + "）：" + desc;
            showDiagnostics(lastError);
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                        WebResourceResponse errorResponse) {
            if (request == null || !request.isForMainFrame() || errorResponse == null) {
                return;
            }
            if (errorResponse.getStatusCode() >= 400) {
                String reason = "页面返回 HTTP " + errorResponse.getStatusCode()
                        + "（" + errorResponse.getReasonPhrase() + "）";
                Log.e(TAG, reason + " url=" + request.getUrl());
                if (!fallbackMode) {
                    lastError = reason;
                    loadFallback();
                    return;
                }
                lastError = reason;
                showDiagnostics(lastError);
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            boolean crashed = detail != null && detail.didCrash();
            Log.e(TAG, "render process gone, crashed=" + crashed);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, "页面内核异常，正在重启", Toast.LENGTH_LONG).show();
                    Intent again = getIntent();
                    finish();
                    startActivity(again);
                }
            });
            return true;
        }
    }

    private final class AppWebChromeClient extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(android.webkit.ConsoleMessage msg) {
            if (msg == null) {
                return false;
            }
            String line = msg.messageLevel() + " " + msg.message()
                    + " @" + msg.sourceId() + ":" + msg.lineNumber();
            Log.d(TAG_CONSOLE, line);
            synchronized (console) {
                console.add(line);
                while (console.size() > 60) {
                    console.remove(0);
                }
            }
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (pendingFileCallback != null) {
                pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = null;
            }
            pendingFileCallback = callback;
            try {
                Intent intent = params.createIntent();
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(intent, REQ_FILE_CHOOSER);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "file chooser failed", e);
                pendingFileCallback = null;
                Toast.makeText(MainActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
                return false;
            }
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    boolean wantsAudio = false;
                    for (String res : request.getResources()) {
                        if (RES_AUDIO.equals(res)) {
                            wantsAudio = true;
                        }
                    }
                    if (!wantsAudio) {
                        request.deny();
                        return;
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{RES_AUDIO});
                    } else {
                        pendingPermission = request;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    }
                }
            });
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            // target=_blank 之类交给系统浏览器
            final WebView opener = new WebView(MainActivity.this);
            opener.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                    } catch (Exception ignored) {
                    }
                    return true;
                }
            });
            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(opener);
            resultMsg.sendToTarget();
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            if (pendingFileCallback != null) {
                pendingFileCallback.onReceiveValue(results);
                pendingFileCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_MIC) {
            if (pendingPermission != null) {
                boolean granted = grantResults.length > 0
                        && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                if (granted) {
                    pendingPermission.grant(new String[]{RES_AUDIO});
                } else {
                    pendingPermission.deny();
                }
                pendingPermission = null;
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    // ---------------------------------------------------------------- 启动诊断

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        String full = sw.toString();
        return t.getClass().getSimpleName() + ": " + t.getMessage() + "\n" + full;
    }

    /** 把失败原因、环境信息、网页控制台日志画成一个本地页面显示出来。 */
    private void showDiagnostics(String reason) {
        if (webView == null) {
            return;
        }
        if (diagnosticsShown) {
            return;
        }
        diagnosticsShown = true;
        cancelWatchdog();
        uiHandler.removeCallbacks(renderProbe);
        hideSplash();
        lastError = reason;
        Log.e(TAG, "diagnostics: " + reason);
        webView.loadDataWithBaseURL(null, diagnosticsHtml(reason), "text/html", "utf-8", null);
    }

    private String diagnosticsHtml(String reason) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">")
                .append("<style>")
                .append("*{box-sizing:border-box}body{margin:0;padding:20px 16px 40px;"
                        + "font:15px/1.55 -apple-system,Roboto,'Noto Sans CJK SC',sans-serif;"
                        + "background:#fff;color:#111;-webkit-text-size-adjust:100%}")
                .append("h1{font-size:19px;margin:0 0 4px}p{margin:0 0 14px}")
                .append("h2{font-size:14px;margin:20px 0 6px;color:#555;font-weight:600}")
                .append("pre{margin:0;padding:10px;background:#f4f4f4;border-radius:8px;"
                        + "font:12px/1.5 ui-monospace,Menlo,Consolas,monospace;white-space:pre-wrap;word-break:break-all}")
                .append("button{display:block;width:100%;margin:10px 0 0;padding:12px;border-radius:10px;"
                        + "border:1px solid #111;background:#111;color:#fff;font-size:15px}")
                .append("button.sec{background:#fff;color:#111}")
                .append("@media (prefers-color-scheme:dark){body{background:#000;color:#eee}"
                        + "h2{color:#aaa}pre{background:#141414}button{border-color:#eee;background:#eee;color:#000}"
                        + "button.sec{background:#000;color:#eee}}")
                .append("</style></head><body>")
                .append("<h1>DeepSeek 启动诊断</h1>")
                .append("<p>页面没能正常显示，下面是具体原因。可以把这一页截图发给我。</p>");

        sb.append("<h2>失败原因</h2><pre>").append(esc(reason == null ? "(空)" : reason)).append("</pre>");

        sb.append("<h2>加载环境</h2><pre>");
        sb.append("加载方式：").append(fallbackMode ? "本机环回 http（备用）" : "assets 拦截（主路径）")
                .append('\n');
        sb.append("主路径地址：").append(APP_URL).append('\n');
        sb.append("备用地址：").append(serverUrl == null ? "尚未启动" : serverUrl).append('\n');
        sb.append("Android：").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT)
                .append(")\n");
        sb.append("机型：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("WebView：").append(chromeVersion()).append('\n');
        sb.append("SystemWebViewPackage：").append(webViewPackage()).append('\n');
        sb.append("页面就绪：").append(pageReady ? "是" : "否").append('\n');
        sb.append("assets/www/index.html：").append(assetProbe()).append('\n');
        sb.append("</pre>");

        sb.append("<h2>网页控制台（最近 ").append(consoleSize()).append(" 条）</h2><pre>");
        sb.append(esc(consoleTail()));
        sb.append("</pre>");

        sb.append("<button onclick=\"AndroidHost.retryLoad()\">重新加载页面</button>");
        sb.append("<button class=\"sec\" onclick=\"AndroidHost.fallbackLoad()\">改用备用方式加载</button>");
        sb.append("<button class=\"sec\" onclick=\"AndroidHost.copy(document.body.innerText)\">复制诊断信息</button>");
        sb.append("</body></html>");
        return sb.toString();
    }

    private String assetProbe() {
        try {
            return Assets.readAsset(getAssets(), "www/index.html").length + " 字节，可读";
        } catch (Throwable t) {
            return "读取失败：" + t;
        }
    }

    private String chromeVersion() {
        try {
            String ua = WebSettings.getDefaultUserAgent(this);
            int i = ua.indexOf("Chrome/");
            if (i >= 0) {
                int end = ua.indexOf(' ', i);
                return end > i ? ua.substring(i, end) : ua.substring(i);
            }
            return ua;
        } catch (Throwable t) {
            return "未知（" + t + "）";
        }
    }

    private String webViewPackage() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.content.pm.PackageInfo info = WebView.getCurrentWebViewPackage();
                if (info != null) {
                    return info.packageName + " " + info.versionName;
                }
            }
            return "系统内置";
        } catch (Throwable t) {
            return "未知";
        }
    }

    private int consoleSize() {
        synchronized (console) {
            return console.size();
        }
    }

    private String consoleTail() {
        synchronized (console) {
            if (console.isEmpty()) {
                return "(没有任何控制台输出)";
            }
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, console.size() - 20);
            for (int i = from; i < console.size(); i++) {
                sb.append(console.get(i)).append('\n');
            }
            return sb.toString();
        }
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("DeepSeek 诊断", text));
                Toast.makeText(this, "诊断信息已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败：" + t, Toast.LENGTH_SHORT).show();
        }
    }

    private static String esc(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 下载 / 导出

    private void handleDownload(String url, String mimeType, String contentDisposition) {
        if (url == null) {
            return;
        }
        String mime = TextUtils.isEmpty(mimeType) ? "application/octet-stream" : mimeType;
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            pullBlobToDownloads(url, mime);
            return;
        }
        try {
            String name = guessFileName(url, contentDisposition, mime);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                throw new IOException("下载服务不可用");
            }
            dm.enqueue(req);
            Toast.makeText(this, "开始下载：" + name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.w(TAG, "download failed", e);
            Toast.makeText(this, "下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 网页用 a[download] + blob: 导出时，浏览器不会走下载器，这里把内容抓出来交给桥接保存。 */
    private void pullBlobToDownloads(final String url, final String mime) {
        StringBuilder js = new StringBuilder(512);
        js.append("(function(){var u=").append(jsString(url)).append(",m=").append(jsString(mime)).append(';')
                .append("fetch(u).then(function(r){return r.blob()}).then(function(b){")
                .append("if(b.size>134217728){AndroidHost.toast('文件超过 128MB，请改用电脑浏览器导出');return}")
                .append("var fr=new FileReader();")
                .append("fr.onload=function(){var s=String(fr.result);var i=s.indexOf(',');")
                .append("AndroidHost.saveBase64(i<0?'':s.slice(i+1),m)};")
                .append("fr.onerror=function(){AndroidHost.toast('读取导出内容失败')};")
                .append("fr.readAsDataURL(b);")
                .append("}).catch(function(e){AndroidHost.toast('导出失败：'+(e&&e.message?e.message:e))})")
                .append("})();");
        webView.evaluateJavascript(js.toString(), null);
    }

    private static String jsString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        sb.append('\'');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c < 0x20) {
                sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        sb.append('\'');
        return sb.toString();
    }

    private static String guessFileName(String url, String contentDisposition, String mime) {
        if (contentDisposition != null) {
            int idx = contentDisposition.indexOf("filename=");
            if (idx >= 0) {
                String name = contentDisposition.substring(idx + "filename=".length()).trim();
                if (name.startsWith("\"")) {
                    name = name.substring(1, name.length() - (name.endsWith("\"") ? 1 : 0));
                }
                int semi = name.indexOf(';');
                if (semi > 0) {
                    name = name.substring(0, semi);
                }
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        String path = Uri.parse(url).getLastPathSegment();
        if (!TextUtils.isEmpty(path) && path.contains(".")) {
            return path;
        }
        String ext = ".bin";
        if (mime.contains("zip")) {
            ext = ".zip";
        } else if (mime.startsWith("image/")) {
            ext = "." + mime.substring("image/".length());
        } else if (mime.startsWith("text/")) {
            ext = ".txt";
        }
        return "deepseek_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ext;
    }

    // ---------------------------------------------------------------- JS 桥

    public final class HostBridge {
        /** base64 是去掉 data: 前缀后的纯数据；写盘放到工作线程，避免卡住 JS 线程。 */
        @JavascriptInterface
        public void saveBase64(final String base64, final String mime) {
            final String safeBase64 = base64 == null ? "" : base64;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String message;
                    try {
                        byte[] data = Base64.decode(safeBase64, Base64.DEFAULT);
                        String name = "deepseek_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                                .format(new Date()) + extensionFor(mime);
                        message = FileSaver.saveToDownloads(MainActivity.this, name, mime, data);
                    } catch (Exception e) {
                        Log.w(TAG, "save failed", e);
                        message = "保存失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                    }
                    final String text = message;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }, "save-download").start();
        }

        @JavascriptInterface
        public void toast(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(MainActivity.this, String.valueOf(text), Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** 诊断页用：重新走主路径。 */
        @JavascriptInterface
        public void retryLoad() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (fallbackMode) {
                        loadFallback();
                    } else {
                        loadPrimary();
                    }
                }
            });
        }

        /** 诊断页用：切到 127.0.0.1 备用路径。 */
        @JavascriptInterface
        public void fallbackLoad() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    loadFallback();
                }
            });
        }

        /** 诊断页用：把整页文字复制出来，方便发给开发者。 */
        @JavascriptInterface
        public void copy(String text) {
            copyToClipboard(text);
        }
    }

    private static String extensionFor(String mime) {
        if (mime == null) {
            return ".bin";
        }
        if (mime.contains("zip")) {
            return ".zip";
        }
        if (mime.contains("json")) {
            return ".json";
        }
        if (mime.startsWith("image/")) {
            return "." + mime.substring("image/".length());
        }
        if (mime.startsWith("text/")) {
            return ".txt";
        }
        return ".bin";
    }

    // ---------------------------------------------------------------- 生命周期

    @Override
    protected void onResume() {
        super.onResume();
        barHandler.removeCallbacks(barSync);
        barHandler.postDelayed(barSync, 400);
    }

    @Override
    protected void onPause() {
        barHandler.removeCallbacks(barSync);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        barHandler.removeCallbacks(barSync);
        uiHandler.removeCallbacks(loadWatchdog);
        uiHandler.removeCallbacks(renderProbe);
        if (webView != null) {
            webView.setWebChromeClient(null);
            try {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) {
                    parent.removeView(webView);
                }
            } catch (Exception ignored) {
            }
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.destroy();
            webView = null;
        }
        if (server != null) {
            server.stop();
            server = null;
            serverUrl = null;
        }
        super.onDestroy();
    }
}
