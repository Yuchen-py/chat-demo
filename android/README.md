# DeepSeek 网页版 · 安卓外壳

把本仓库根目录的网页（`index.html` + `static/`）装进一个极简的安卓 App 里，
界面和网页完全一致，只是多了一个原生外壳负责启动、返回键、文件选择、麦克风授权、导出文件落盘。

- 包名：`com.chatdemo.deepseek`
- 版本：`0.1.0`（versionCode `1`）
- 最低系统：Android 7.0（API 24），目标：Android 14（API 34）

## 构建

```bash
cd android
bash build.sh          # 构建 + 签名，产物 dist/DeepSeek-0.1.0.apk
bash build.sh clean    # 清理 build/ 与 dist/
```

构建只用到本机已装好的 Android SDK 和 JDK，**不需要 Gradle、不需要联网**：

| 组件 | 来源 |
| --- | --- |
| `aapt2` `zipalign` `d8.jar` `apksigner.jar` | `$ANDROID_SDK_ROOT/build-tools/<最新版本>/` |
| `android.jar` | `$ANDROID_SDK_ROOT/platforms/android-<最新稳定版本>/` |
| `javac` `jar` `java` `keytool` | JDK 8 及以上（`JAVA_HOME` 或 PATH） |
| `python` | 仅用于打包 dex 与同步网页文件（标准库） |

SDK 路径可以用环境变量覆盖：`ANDROID_SDK_ROOT=/path/to/sdk bash build.sh`。

构建流程（`build.sh` 里能看到每一步）：

1. `aapt2 compile` 编译 `res/`，`aapt2 link` 生成带资源 + `AndroidManifest` + `assets/www` 的基础 APK，并生成 `R.java`
2. `javac --release 8` 编译 Java
3. `d8` 把 class 转成 `classes.dex`
4. 把 `classes.dex` 塞进 APK，`zipalign` 对齐
5. `apksigner` 签名（首次运行会用 `keytool` 生成 `keystore/deepseek.keystore`）

## 网页文件怎么进去的

根目录的网页是「一份源码、两处使用」：

```bash
python tools/sync_web.py      # 把 ../index.html 和 ../static 同步到 app/src/main/assets/www
```

`sync_web.py` 是增量同步，会删掉 assets 里多余的文件，避免 APK 里残留旧资源。
`build.sh` 每次构建前会自动跑一次，一般不需要手动执行。

## 页面是怎么加载进去的（两条路径）

`file://` 不能用：它的 origin 是 `null`，页面发往 `https://api.deepseek.com` 的请求会被当作跨域挡掉，
IndexedDB / localStorage 的行为也和正常网站不一致。

所以页面走 `https` origin，但完全不经过网络：

1. **主路径（默认）**：WebView 加载 `https://appassets.androidplatform.net/index.html`，
   `MainActivity.AppWebViewClient.shouldInterceptRequest()` 把这个域名的请求直接从
   `assets/www` 读出来回给页面。没有任何服务进程、不需要明文 HTTP 许可，也绕开了
   `network_security_config` 这类容易踩坑的开关。
2. **备用路径**：万一拦截没生效，`LocalAssetServer` 会在 `127.0.0.1` 起一个临时 HTTP 服务
   （端口系统随机分配，只监听环回地址），加载 `http://127.0.0.1:<端口>/index.html`。

主路径加载失败（报错、HTTP 4xx/5xx、12 秒超时）时会**自动切到备用路径**再试一次，
两条都失败才显示诊断页。

## 启动诊断页

如果页面还是起不来，App 会直接把原因画在屏幕上（而不是一片白），内容包括：

- 失败原因（网络错误码 / HTTP 状态码 / 超时 / JS 渲染为空的判定结果）
- 当前用的是哪条路径、主路径与备用路径地址
- 系统版本、机型、WebView 版本、`assets/www/index.html` 是否可读
- 网页控制台最近 20 条输出

页面上有三个按钮：重新加载、改用备用方式加载、复制诊断信息（复制后可以直接发给我）。
另外内核渲染进程崩溃时会自动重启一次，不会黑屏卡死。

## 老内核兼容（WebView 83 及更早）

网页本身是用较新的构建工具打出来的，直接塞进老 WebView 会白屏——**不是加载失败，是 JS 语法解析失败**：

```
Uncaught SyntaxError: Unexpected token '='
@https://appassets.androidplatform.net/static/js/main.6fd9c886.js:1
```

原因是打包产物里用了 ES2021/ES2022 语法（`||=` `&&=` `??=` 逻辑赋值、class 静态初始化块 `static{}`），
Chrome 85 / 94 才支持。手机上装的是 `com.google.android.webview 83.0.4103.106`，解析到第一行就整包报废。

因此在**构建时**对 `assets/www` 里的 JS 副本做降级（根目录原始 bundle 保持不动）：

```bash
python tools/downgrade_js.py            # 只报告
python tools/downgrade_js.py --apply    # 写回 assets 副本
```

- `X ||= Y` → `X || (X = Y)`（`&&=`、`??=` 同理），只处理左侧是简单标识符 / 成员表达式的 20 处；
  落在正则字面量里的那 1 处（prism 的运算符正则）会被跳过。
- `static{...}` → `static __sbN = (() => {...})();`（静态字段 ES2019 就能解析，`this` 语义不变）。
- 之后 `build.sh` 会对 assets 里每个 JS 跑 `node --check`，任何文件语法不过就直接 `exit 1`，不会把坏包发出去。

运行时新增的 API（`Object.hasOwn`、`Array.prototype.at`、`String.prototype.replaceAll`、
`structuredClone`、`WeakRef`、`crypto.randomUUID` 等）由 `static/js/compat-polyfills.js` 补齐，
该文件在 `index.html` 里排在 `main.js` 前面，写法是 ES5 且全部带存在性判断，新内核上等于空操作。

不支持的**样式**特性（`flex gap`、`:is()`、`aspect-ratio`、`inset`、`dvh`）只影响少量间距细节，
`dvh` 已有 `@supports` 兜底，不影响启动。

## 大档案导入失败（图片撑爆渲染进程）

现象：导入 DeepSeek 导出的 ZIP 时弹出「确认导入历史对话？」，确认后对话框消失，
但侧栏里没有新会话，之后「上传 / 导出 / 删除」全部变灰 —— 说明导入在内存里崩了，
`importingHistory` 状态卡在 true（刷新页面即可恢复按钮）。

根因（真机验证：Android 11 + System WebView 126）：

- 页面在 WebView 里解 ZIP，把每条会话写进 `sessionsStaging`、每张图片以 Blob 写进
  `filesStaging`，最后一次性 promote 到 `sessions` / `files`
- 档案里 **图片是原始分辨率**时（一次实测：229 张图 58 MB，解压后 95 MB），
  写图片阶段 WebView 渲染进程被原生干掉：
  `E/chromium: [ERROR:aw_browser_terminator.cc(166)] Renderer process (…) crash detected`
- 崩溃时 `sessionsStaging` 里其实已经写完全部 556 条会话，但因为 promote 没发生，
  界面上什么都没有，看起来就是「有弹窗但没写入」

可行方案：把图片压小再导入。仓库里带了一个转换脚本：

```bash
# 需要 Pillow（pip install pillow）
python tools/trim_archive.py deepseek_data-2026-11-28.zip deepseek-lite.zip --max-edge 1024 --quality 80
```

只改 `_files/` 下的图片（长边 ≤1024，转 JPEG 80），会话 JSON / manifest / 索引原样保留。
实测同一份档案：72 MB → 23.6 MB，图片 58.1 MB → 10.7 MB，
导入耗时约 78 秒，最终 `sessions 556 / files 229` 全部落库、无崩溃。

代价是图片变成 1024 长边的压缩版；要保留原图，得在内存更宽裕的环境里导入
（桌面浏览器直接打开同一份网页产物，配合 `python -m http.server`）。

## 原生外壳做了哪些事

| 能力 | 说明 |
| --- | --- |
| 返回键 | 页面内部能后退就先后退（对话框、侧栏由网页自己处理），到底了才退出 App |
| 外链 | `http(s)` / `mailto` / `tel` 一律交给系统浏览器或对应 App，不在 WebView 里开新窗口 |
| 上传 / 导入 | 网页触发 `<input type=file>` 时打开系统文件选择器，支持多选 |
| 语音输入 | WebView 申请麦克风时弹系统权限，授予后放行；只放行音频，摄像头请求直接拒绝 |
| 导出历史对话 | 网页用 `a[download]` + `blob:` 导出 ZIP，浏览器不会走下载管理器，所以用 JS 桥 `AndroidHost.saveBase64()` 落盘：Android 10+ 走 MediaStore 存到「下载」，老系统存到 App 外部下载目录并提示完整路径 |
| 状态栏 / 导航栏 | 跟随页面当前明暗（网页里可以单独切主题，和系统不必一致），不启用 edge-to-edge，避免内容被状态栏压住 |

## 签名

首次构建自动生成 `keystore/deepseek.keystore`（自签名，口令写在 `build.sh` 顶部）。

- 这是开发用自签名证书，**升级时必须用同一个 keystore**，否则系统会拒绝覆盖安装
- 如果要上架或长期分发，把 keystore 备份好，或者换成自己的正式证书
- `keystore/` 已被 `.gitignore` 忽略，别把它提交到公开仓库

## 安装

```bash
adb install -r dist/DeepSeek-0.1.0.apk
```

或者把 APK 传到手机上点击安装（需要在系统里允许「安装未知来源应用」）。

首次打开会自动弹出「设置」→「数据管理」，填入自己的 DeepSeek API Key 即可开始使用，
历史对话存在手机本地（IndexedDB），不会上传。

## 改版本号

`build.sh` 顶部的 `VERSION_NAME` / `VERSION_CODE`，以及 `AndroidManifest.xml` 里
`android:versionCode` / `android:versionName` 两处保持一致即可。

## 目录

```
android/
├── build.sh                      # 一键构建脚本
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── assets/www/               # 由 tools/sync_web.py 同步的网页
│   ├── java/com/chatdemo/deepseek/
│   │   ├── MainActivity.java     # WebView 外壳：权限、返回键、下载、系统栏
│   │   ├── LocalAssetServer.java # 127.0.0.1 上的静态资源 HTTP 服务
│   │   └── FileSaver.java        # 导出文件落盘
│   └── res/                      # 主题、图标、网络安全配置
├── tools/
│   ├── sync_web.py               # 同步网页产物到 assets
│   ├── make_icons.py             # 生成黑白启动图标（纯 Python）
│   ├── trim_archive.py           # 把导出档案里的图片缩到可导入的体积
│   └── add_dex.py                # 把 dex 塞进 APK
└── dist/DeepSeek-0.1.0.apk       # 构建产物
```
