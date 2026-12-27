import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import { reactRouter } from "@react-router/dev/vite";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig, type Plugin } from "vite";
import tsconfigPaths from "vite-tsconfig-paths";
import svgr from "vite-plugin-svgr";

// Mermaid 的离线单文件包（自包含，不引用 chunks/ 或 CDN）。
// 工作台预览页是 sandbox 不透明来源，不能靠 'self' 取脚本；父页面读取本资源后
// 经 postMessage 交给预览页，由预览页创建 blob: URL 执行。
const MERMAID_BUNDLE_PATH = fileURLToPath(
  new URL("./node_modules/mermaid/dist/mermaid.min.js", import.meta.url),
);
const MERMAID_BUNDLE_URL = "/mermaid.min.js";

function mermaidOfflineBundle(): Plugin {
  return {
    name: "mermaid-offline-bundle",
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (req.url?.split("?")[0] !== MERMAID_BUNDLE_URL) {
          next();
          return;
        }
        res.setHeader("Content-Type", "text/javascript; charset=utf-8");
        res.end(readFileSync(MERMAID_BUNDLE_PATH));
      });
    },
    generateBundle() {
      this.emitFile({
        type: "asset",
        fileName: "mermaid.min.js",
        source: readFileSync(MERMAID_BUNDLE_PATH),
      });
    },
  };
}

// KaTeX 的 @font-face 同时列出 woff2 / woff / ttf，浏览器只会用第一个支持的 woff2，
// 去掉后两者的引用，避免把用不到的字体文件打进 APK
function katexWoff2Only(): Plugin {
  return {
    name: "katex-woff2-only",
    enforce: "pre",
    transform(code, id) {
      if (!/katex(\.min)?\.css($|\?)/.test(id)) return null;
      return code.replace(/,\s*url\([^)]*\.(?:woff|ttf)\)\s*format\("(?:woff|truetype)"\)/g, "");
    },
  };
}

export default defineConfig({
  plugins: [mermaidOfflineBundle(), katexWoff2Only(), tailwindcss(), reactRouter(), tsconfigPaths(), svgr()],
  server: {
    proxy: {
      "/api": {
        target: "http://localhost:8080",
        changeOrigin: true,
      },
    },
  },
});
