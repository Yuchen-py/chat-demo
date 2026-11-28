# DeepSeek Chat Demo · 黑白版 + 安卓外壳

> 本项目是 [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo) 的 fork。
> 在完全保留原网页功能的前提下，把配色改成纯粹的黑白，补齐移动端适配，
> 并额外提供一个可以直接装到安卓手机上的 WebView 外壳（`android/`）。

上游的网页产物（React + webpack 编译结果）原样保留在根目录：`index.html` + `static/`。
**没有改动任何功能代码**，所有改动都落在「样式覆盖」「页面外壳元信息」「原生外壳」三处。

## 相对上游做了什么

| 改动 | 位置 | 说明 |
| --- | --- | --- |
| 纯黑白主题 | `static/css/mono.css` | 重映射全部 `--dsw-*` 设计令牌（品牌蓝/成功绿/警告黄/危险红一律转灰阶），代码高亮单独灰度化，`::selection` 黑白反色，Mermaid 图 `grayscale(1)` |
| 深色对比度修正 | 同上 | 深色下"白底 + 白图标"的发送按钮、危险确认按钮补 `color:#000`，避免看不见 |
| 移动端适配 | 同上 | `viewport-fit=cover` + `env(safe-area-inset-*)`、侧栏改为浮层抽屉（不再挤压主区）、触控热区 ≥ 40px（用伪元素外扩，不改变布局尺寸）、输入框字号 ≥16px 防聚焦缩放、`100dvh` 不支持时回落 `100vh` |
| 标题与品牌 | `index.html`、`static/js/main.*.js` | 网页 title 与侧栏 appName 由「API 使用 demo」改为「DeepSeek」 |
| 老内核兼容 | `static/js/compat-polyfills.js` | Android System WebView 83（Chrome 83）缺 `Object.hasOwn`、`Array.prototype.at`、`replaceAll`、`structuredClone` 等，补 ES5 版实现，新内核上是空操作 |
| 安卓外壳 | `android/` | 单 Activity + WebView，见 [android/README.md](android/README.md) |

## 安卓外壳

- 包名 `com.chatdemo.deepseek`，最低 Android 7.0（API 24），目标 API 34
- 页面通过 `shouldInterceptRequest` 把 `https://appassets.androidplatform.net/**` 直接映射到 APK 内的
  `assets/www`，不起本地 HTTP 服务、也不用 `file://`（否则跨域请求 API 会被挡）；失败时自动回落到
  `127.0.0.1` 环回服务，两条都失败则显示内置诊断页（版本、WebView 内核、控制台错误、重试按钮）
- 原生能力：返回键、外链交给系统浏览器、文件选择器（导入 ZIP / 上传附件）、麦克风授权、
  导出对话的 `blob:` 下载经 JS 桥落盘到「下载」、状态栏深浅跟随页面
- 构建**不需要 Gradle、不需要联网**：`aapt2` + `javac` + `d8` + `zipalign` + `apksigner` 串起来，
  只用本机 Android SDK 和 JDK
- 对 ES2021/ES2022 语法（`||=` `&&=` `??=`、class 静态块）做构建期降级，
  这样 Chrome 83 的老 WebView 也能启动（否则首屏白屏）

## 快速开始

网页版（任意静态服务器）：

```bash
python -m http.server 8080
# 打开 http://127.0.0.1:8080/index.html
```

手机 App：

```bash
cd android
bash build.sh                 # 产物 dist/DeepSeek-0.1.0.apk
adb install -r dist/DeepSeek-0.1.0.apk
```

首次打开会自动弹出「设置 → 数据管理」，填入自己的 DeepSeek API Key 即可使用。
对话记录保存在手机本地 IndexedDB，不上传。

## 目录

```
.
├── index.html                  # 网页入口（title / meta / 主题 CSS 挂载点）
├── static/                     # 上游编译产物（css、js、media）
│   ├── css/mono.css            # 黑白主题 + 移动端适配（本仓库新增）
│   ├── js/compat-polyfills.js  # 老 WebView 运行时兜底（本仓库新增）
│   └── js/main.*.js            # 上游主包（仅替换了 appName 文案）
└── android/                    # 安卓外壳工程，见 android/README.md
```

## 发布

- `v0.1.0`：首个 release。纯黑白主题 + 移动端适配 + 安卓外壳（含老内核兼容与大档案导入说明）。
  APK 由 `android/build.sh` 构建、自签名（开发用证书，见 `android/README.md`「签名」一节）。

## 已知限制

- **大档案导入**：历史对话 ZIP 里若带原始分辨率图片（一次实测：229 张图 58 MB），
  手机 WebView 渲染进程可能在写图片阶段被系统杀掉，表现为"确认框弹了但没写入"。
  用 `android/tools/trim_archive.py` 先把图片缩到长边 1024 再导入即可，
  细节见 [android/README.md](android/README.md) 的「大档案导入失败」一节。
- 老内核（Chrome 83 一类）不支持 `flex gap`、`:is()`、`aspect-ratio` 等样式特性，
  只影响少量间距细节；`dvh` 已有 `@supports` 兜底。

## 许可

上游为 MIT 许可，见 [LICENSE](LICENSE)（版权归 DeepSeek）。本 fork 的改动同样以 MIT 发布。
