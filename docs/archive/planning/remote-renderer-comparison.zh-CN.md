# 远程渲染器架构方案对比

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> 撰写日期：2026-08-27
> 背景：Y30 插件系统的远程渲染器（remoteRenderer）在渲染插件页面时反复出现 React 崩溃（error #130 / #311 / #321），用户要求从 GitHub 调研现成架构后换一套更稳的方案。

---

## 一、问题回顾

当前实现（同源 + Babel standalone + new Function）暴露的问题：

1. **Comp 状态被污染**：`RemoteRendererBridge` 的 `Comp` 状态在某些路径下从"组件函数"变成了"React element 对象"，React 收到非法的 `type` 抛出 error #130。
2. **组件被提前手动调用**：日志显示 `WrappedComp` 在 React 正式渲染前被以 `props === null` 的方式调用了一次，破坏了 hooks 上下文（error #311 / #321）。
3. **React 实例一致性依赖约定**：插件源码里如何拿到 React / hooks 完全靠源码自身的写法，宿主只能靠字符串替换回退，脆弱。

结论：方向（Babel 编译远程 JSX）本身没错，错在实现细节。GitHub 上有成熟、经过长期生产验证的同思路实现，也有彻底换思路的隔离方案。以下两个方案都来自真实项目。

---

## 二、方案 A：同源 Babel 直渲（参考 ihub-apps）

### 参考项目

- 主参考：[intrafind/ihub-apps](https://github.com/intrafind/ihub-apps/blob/main/client/src/shared/components/ReactComponentRenderer.jsx) — 企业级知识管理系统，该组件经长期生产使用与安全审查（2026-07 刚做过安全评审，修复了 CDN 加载问题，改为打包 `@babel/standalone` 独立 chunk 懒加载）。
- 辅助参考：[arniebradfo/template-nobuild-react-jsx](https://github.com/arniebradfo/template-nobuild-react-jsx)（纯浏览器端 JSX 实时转译演示）、[dataformsjs jsxLoader](https://github.com/dataformsjs/dataformsjs/blob/master/docs/jsx-loader.md)（6.6kB 轻量 JSX 编译器）。

### 架构原理

```text
后端 core.ui.renderer.invoke
        │  下发插件 renderer.jsx 源码
        ▼
宿主 lazy import('@babel/standalone')   ← 打包进独立 chunk，只加载一次
        │  Babel.transform(source, { presets: [['react', { runtime: "classic" }]] })
        ▼
预处理：去 import/export → new Function('React','useState','useEffect',...)
        │  执行 → 得到组件函数
        ▼
组件模板固定为 function UserComponent(props)，所有 hooks 从 props 解构
        ▼
宿主 setComp(() => fn)   ← 函数式 setState，只存函数
        ▼
React.createElement(Comp, { ...props, React, useState, ... })
```

### 规避当前 bug 的关键手法（ihub 实现）

| 手法                                  | 说明                                                                                                                                                                         |
| ------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **hooks 走 props**                    | 编译后的组件固定签名 `function UserComponent(props)`，源码里 `const { React, useState, useEffect } = props;`。不依赖闭包捕获 React，**统一 hooks 与组件使用的 React 实例**。 |
| **函数式 setState**                   | `setComponentFunction(() => compiledFn)`，保证 state 里存的是函数引用，绝不存渲染结果（element）。                                                                           |
| **强制 classic runtime**              | `presets: [['react', { runtime: 'classic' }]]`，Babel 只产出 `React.createElement`，不依赖 `react/jsx-runtime` 的 `_jsx/_jsxs`。                                             |
| **useEffect 内编译 + isMounted 保护** | 编译是异步的，组件卸载后不再 setState。                                                                                                                                      |
| **编译缓存**                          | `babelModulePromise` 模块级缓存，整个应用生命周期只 fetch 一次 Babel。                                                                                                       |

### 影响面与成本

- **宿主改动**：重写 `frontend/src/remoteRenderer.js` 的 `compileRenderer`（约 60–80 行），调整 `Workspace.jsx` 的 `setComp` 为函数式；其余基础框架（CUSTOM_RENDERERS、resolveRenderer、核心.plugins RPC）不动。
- **插件改动**：**格式基本不变**，仍是 renderer.jsx 默认导出组件函数；只需把源码顶部获取 React 的写法从 `window.Y30.React` 改成"从 props 取 hooks"（theme-color-changer、dummy-nav 两个现有插件的 renderer 各需要小改几行）。
- **适配成本**：低，一天内可完成改造并回归。
- **性能**：启动最快，与宿主共享同一 React 实例（同 heap）。
- **安全/隔离**：插件运行在主线程，**理论上可以碰宿主 DOM**——隔离靠"约定 + 宿主 API"约束（如改主题必须走 RPC / core.ui 钩子），不提供物理隔离。

---

## 三、方案 B：iframe 沙箱渲染（参考 visual-sdk / iframe-bridge）

### 参考项目

- 主参考：[WtecHtec/visual-sdk](https://github.com/WtecHtec/visual-sdk)（沙箱隔离渲染组件：iframe + postMessage 的完整实现，含 props 热更新、错误上报）；配套讲解见 CSDN《沙箱隔离渲染组件：iframe 与主线程的安全通信》（2025-08）。
- 辅助参考：[saquib34/react-iframe-bridge](https://github.com/saquib34/react-iframe-bridge)（iframe ↔ 宿主的类型安全 postMessage 桥接库）、[sujeet.pro 的 widget-framework 系统设计](https://sujeet.pro/articles/system-design/frontend-system-design/widget-framework)（iframe 与 Module Federation、Shadow DOM、WASM 的隔离边界对比）。

### 架构原理

```text
宿主 RemoteRendererBridge
        │  创建 <iframe sandbox="allow-scripts">（宿主内置 sandbox.html，含 React UMD）
        │  postMessage: { type:'init', source, props }
        ▼
iframe 内：Babel standalone 编译 JSX → 渲染到 iframe 自己的 root
        │
        │  组件需要宿主能力（RPC / 主题 / 设置）时：
        │  postMessage: { type:'rpc', method, params, id }
        ▼
宿主转发给后端 → 结果 postMessage 回 iframe
卸载/切页 = 销毁 iframe（揭膜 = 撕掉这张膜）
```

### 关键特性

- **物理隔离**：插件 JS 在独立 browsing context，拿不到宿主 window/DOM/全局，**减少 React 实例混用及全局变量冲突**。
- **生命周期隔离**：插件 UI 在独立 iframe 中渲染，卸载时销毁对应 iframe 并释放通信资源。
- **props 热更新**：宿主可 `postMessage({type:'update-props', props})` 实时同步，无需重载组件。

### 影响面与成本

- **宿主改动**：
  - 新增 iframe-sandbox 页面（含 React UMD + Babel，需作为静态资源打进 dist，Tauri/WebView2 需验证资源加载路径）；
  - 新增 postMessage 协议层 + RPC 桥接（约 300–500 行 + 新资源文件）；
  - 现有 `RemoteRendererBridge` 改造为创建 iframe + 通信。
- **插件改动**：**较大**。插件不再"默认导出组件"，要改为调用 sandbox 内提供的 bridge API（如 `Y30Bridge.render(Component, props)` / `Y30Bridge.rpc()` 风格）。现有 theme-color-changer、dummy-nav 的 renderer**需要重写**。
- **适配成本**：中高（宿主 + 插件两侧都要改）。
- **性能**：每个 iframe 独立 JS heap（约 10–50MB），冷启动约 100–200ms（系统设计文章实测区间），长驻页面建议复用/温备。
- **安全/隔离**：最强。`sandbox` 属性默认禁用脚本/DOM 访问，按需显式开启能力。

---

## 四、对比总表

| 维度                  | A. 同源 Babel 直渲（ihub-apps）          | B. iframe 沙箱渲染（visual-sdk）          |
| --------------------- | ---------------------------------------- | ----------------------------------------- |
| 参考项目成熟度        | 企业级、长期维护、有安全评审             | 开源演示级/教程级，需自行加固桥接层       |
| 宿主改动量            | 小（1 个文件核心函数 + setState 微调）   | 大（新增 sandbox 页 + 协议层 + RPC 桥接） |
| 插件改动量            | 小（取 hooks 方式微调）                  | 大（renderer 需重写为 bridge API 风格）   |
| 对现有插件的兼容      | 现有 renderer 接近零成本迁移             | 需重写                                    |
| React 实例/hooks 问题 | 靠"props 传 hooks"约定根治               | 物理隔离，天然不存在                      |
| 资源隔离与可撤销性    | 约定式隔离，插件仍可访问宿主 DOM         | 独立浏览上下文，卸载时销毁                |
| 全局样式/主题类插件   | 需走宿主 API（约定）                     | 必须走宿主 API（强制）                    |
| 首次渲染性能          | 最快                                     | 100–200ms 冷启动开销                      |
| 内存占用              | 共享宿主 heap                            | 每插件独立 heap（10–50MB）                |
| 失败隔离              | 插件崩溃可能带崩页面（需 ErrorBoundary） | iframe 崩溃不影响宿主                     |
| Tauri/WebView2 适配   | 无额外风险                               | 需验证 sandbox 页面静态资源加载路径       |

---

## 五、推荐意见

**优先选 A（同源直渲 + ihub-apps 手法）**，理由：

1. 问题本质不是"要不要隔离"，而是**实现手法的缺陷**（存了 element 进 state、组件被提前手动调用、hooks 获取方式脆弱）。这些在 A 里都有明确、成熟的解法。
2. A 的迁移成本低、恢复快，符合"插件源码放目录、宿主零重打包"的现有生态。
3. 用户原则"现阶段不做安全、不做沙箱"——A 正好不需要引入沙箱；先通过宿主 API 明确插件的影响范围，日后要加固再补 iframe/WASM 层即可（架构方向不变）。

**B 作为后续增强的备案**：当插件数量增多、需要真正的恶意代码防护或版本隔离时，再把"繁忙/高价值插件"迁入 iframe 沙箱，两者可以共存（宿主先试 A 的自定义渲染器，B 作为可选的"沙箱渲染器"类型）。

---

## 六、待确认问题（定稿前需确认设计决策）

1. 是否接受插件 renderer 顶部"取 hooks 方式"的约定调整（从 `window.Y30.React` 改为 props 注入）？
2. theme-color-changer 插件影响宿主外观（主题色/背景）是**直接改宿主 CSS 变量**还是**走 RPC/宿主 API**？这决定 A 方案下插件侧改动量。（我需要先读该插件源码确认）
3. 是否需要把 B（iframe）作为可选项先留好接口，还是该阶段只做 A？

---

_附：全部参考链接_

- https://github.com/intrafind/ihub-apps/blob/main/client/src/shared/components/ReactComponentRenderer.jsx
- https://github.com/intrafind/ihub-apps/issues/1696 （Babel standalone 安全评审，说明同思路可被审查）
- https://github.com/arniebradfo/template-nobuild-react-jsx
- https://github.com/dataformsjs/dataformsjs/blob/master/docs/jsx-loader.md
- https://github.com/WtecHtec/visual-sdk
- https://github.com/saquib34/react-iframe-bridge
- https://sujeet.pro/articles/system-design/frontend-system-design/widget-framework
- https://github.com/BlueOrgreen/fan-mf-lib （Module Federation 路线，该阶段不推荐）
- https://github.com/HuakunShen/uniview （Worker/RPC 路线，UI 渲染不友好，该阶段不推荐）
