# 聊天正文内嵌交互式渲染

本分支在官方 RikkaHub 3.4.0 的 Markdown 代码块基础上增加了聊天正文内的实时 SVG / HTML / Mermaid 预览。它保留官方代码高亮、折叠、复制、下载、表格、LaTeX 和 Mermaid 的本地资源，并尽量把预览实现收敛在一个独立包中：

```
app/src/main/java/me/rerere/rikkahub/ui/components/richtext/preview/
```

## 行为

- 聊天消息正文里的 ` ```svg `、` ```html ` / `htm` / `xhtml`、` ```mermaid ` 默认自动渲染；可通过
  「设置 → 对话显示 → 代码块自动预览」全局关闭。每个代码块右上角的源码按钮可单独关闭自动渲染。
- 自动预览只在**聊天消息正文**开启。思考过程、工具卡片、翻译、图片导出等位置默认显示源码；
  这些位置仍可点代码块上的预览按钮手动进入预览，避免在与外层高度动画/离屏截图冲突的地方
  自动挂载 WebView。
- SVG / HTML 在流式生成期间持续更新：SVG 只发布已经闭合的图形元素，HTML 只发布已经闭合且
  可见的结构。围栏闭合后，HTML 的 `<script>` 会在同一个 WebView 文档内执行，不重新加载 WebView。
- 高度完全由文档决定：文档中的 ResizeObserver 报告内容高度，Compose 只负责给这个高度。
  预览没有固定 200dp 窗口，也没有展开按钮；答题组件展开解析时下面的聊天内容自然下移。
- 全屏按钮打开对话内全屏对话框，不跳到外部浏览器。源码按钮可随时切回高亮源码；复制、保存、
  Mermaid 图片导出和以前一样可用。
- Mermaid 使用本地 `mermaid.min.js`，没有 CDN 依赖。

## 关键实现

### 文档壳与增量更新

`InlinePreviewDocuments.kt` 为 HTML / SVG 生成一个很小的本地文档壳：

- 固定的 viewport、CSP 和基础样式；
- 建文档期在 `<head><style>:root{...}</style>` 注入 28 个 `--md-*`（外加 `--rikka-*`）主题变量和
  `--md-is-dark`，并把 `data-theme`、对应 class、`color-scheme` 写到 `<html>`；卡片脚本解析期即可读取；
- 随壳注入主题桥（对齐上游 `a30dba5` 的 `CardDocumentBuilder` 契约）：`window.RikkaCardTheme`、
  `window.__rikkaApplyTheme`、`rikka-theme-change` 事件，以及会跟随 App 主题改写
  `@media (prefers-color-scheme: ...)` 和 `matchMedia()` 结果的运行时逻辑；App 切换深浅色时通过
  `evaluateJavascript` 原地更新变量和事件，不重建 WebView 文档；
- `window.__rikkaUpdateHtml` / `window.__rikkaCompleteHtml` / `window.__rikkaUpdateSvg`；
- 一个 DOM 对账器，保留未变化节点的身份（按钮、输入框、canvas 状态不因流式更新而重建）；
- HTML script 在围栏闭合时按原顺序注入，等待本地外部脚本的 load/error 后再合成
  `DOMContentLoaded` / `load`，避免只依赖 `readyState` 的脚本失效。

`ProgressiveHtml.kt` 只把完整可见结构写入文档，并在安全位置补上未闭合的标签；`<script>` 和
`<style>` 不进入 body。`ProgressiveSvg.kt` 只发布完整图形，并主动剥离 SVG `<script>`。

### 高度

`InlinePreviewHeightState` 保存最近一次文档高度：

- 初始高度为 96dp；SVG 可按 `viewBox` / `width` / `height` 预估，但上限为 320dp，
  因而很“高”的 SVG 不会再在首帧占出多屏黑色区域。
- 高度变化不足 0.5dp 不触发布局；JS 在变化不足 2 CSS px 时也不上报。
- 完整的代码块会按语言、宽度和内容哈希把上一次高度放入进程内 LRU；LazyColumn 回收后
  再进入视野时先按旧高度占位，减少一次从 96dp 长出的跳动。
- 预览宿主的父级不再使用 `animateContentSize()`。外层动画会在每一帧改变 WebView 高度，
  对流式内容和 `min-height: 100vh` 文档形成高度反馈，是“上下跳动”的放大器。

### 会话/WebView 生命周期

- 每个 WebView 只加载一次壳；流式 token 通过 JS 更新，不再调用 `loadDataWithBaseURL`。
- `PreviewWebView` 继承自 `ViewportSoftwareLayer.ContentView`，支持官方 Android 12/12L
  软件层修复：只分配可见矩形，离屏立即释放位图；其余 API 版本走正常硬件路径。
- 释放时设置不可交互标志，停止页面，移除 JS 接口，整段清理（`visibility = GONE`、`stopLoading`、
  `onPause`、`removeJavascriptInterface`）统一投递到主线程消息队列，等当前 Compose 布局/绘制结束后
  再执行，避免在 `AndroidView.onRelease` 的布局阶段同步改 View 状态触发
  `LayoutNode should be attached to an owner`；销毁再延迟到下一帧之后；
  `onRenderProcessGone` 与已释放 WebView 的回调走同一条延迟释放路径并通知界面显示失败占位。
- 前后台切换时按 Lifecycle 调用 `onPause` / `onResume`，页面状态保留。
- LazyColumn 本身负责整个消息离开视野时的回收；列表使用稳定的 `MessageNode.id` 作为 key。

### 安全边界

预览文档运行在独立的 `https://p-<随机>.rikkahub.local` origin 上（每次重建状态都换新 origin），
localStorage / cookie 不跨组件共享。WebView 配置和 CSP 共同限制能力：

- CSP 只允许 inline/eval、本地 `rikkahub.local` 资源、data/blob 图片/媒体；`connect-src 'none'`
  禁止 fetch/XHR/WebSocket，`frame-src 'none'` 禁止框架；
- `shouldInterceptRequest` 只放行 `https://rikkahub.local/assets/` 及 preview 子域的本地资源，
  其余网络请求返回 403；`shouldOverrideUrlLoading` 阻止导航；
- 关闭文件/内容访问、跨文件 URL 访问、多窗口、自动弹窗、地理位置、摄像头/麦克风权限；
  文件选择器、`alert/confirm/prompt` 不弹系统框；
- JS 桥只有 `onContentHeight` 和 `onPreviewError`，不暴露任何应用数据；
- 唯一 origin 只用于隔离，页面本身通过 `loadDataWithBaseURL` 加载，不依赖 DNS。

> 外部 CDN 脚本/样式/图片默认不可用。教学组件请生成自包含 HTML/CSS/JS；Mermaid 使用内置本地资源。

### 手势归属

预览 WebView 在 `ACTION_DOWN` 时通过 `LocalInlinePreviewTouchLock` 关闭聊天列表的用户滚动，
`ACTION_UP/CANCEL` 以及预览释放时恢复；15 秒兜底避免丢失取消事件后永久锁死。聊天页的
左右滑动概览手势也读取同一个锁。手势从组件外开始时不设置锁，由列表/概览正常处理。

## 与 #2416 的关系

实现参考了 `LongLongSol/rikkahub` 的 `pr/inline-preview` 分支（HEAD `4435c319`）：

- 保留了文档驱动高度、`InlinePreview` 容器、ResizeObserver 思路和
  `ViewportSoftwareLayer`；
- 新增了固定壳 + DOM 对账 + 闭合时脚本注入，避免社区版本在最终 HTML 有 script 时重新加载；
- 去掉了社区版本在 HTML/SVG 上的普通父级动画放大链，并增加唯一 origin、CSP/网络白名单、
  脚本顺序等待、初始高度上限、按宽度/内容的高度缓存、前后台暂停和手势锁；
- 增加了脚本提取、HTML/SVG 流式前缀、CSP、来源隔离和高度策略单元测试。

相关文件顶部保留了社区分支的 AGPL-3.0 归属说明。项目本身为 AGPL-3.0。
