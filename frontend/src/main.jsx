import React from "react";
import { createRoot } from "react-dom/client";
import App from "./App.jsx";
import { rpc } from "./core.js";

// 宿主向插件前端渲染器注入的运行环境（膜原则下宿主的"基础设施面"）：
// - 插件 renderer.jsx 由宿主在运行时用 Babel 编译，不再做 import；
//   需用的 React 与 rpc 统一从 window.Y30 取得，避免对宿主源码的硬编码依赖。
// - 插件卸载 = 揭膜，此处只是宿主提供的能力出口，不写入任何插件状态。
window.Y30 = {
  React,
  rpc: (method, params) => rpc(method, params),
};

createRoot(document.getElementById("root")).render(<App />);