# 第三方组件与资源

本项目自身的许可证见根目录 `LICENSE`。第三方代码和资源适用各自的许可证。

## WinUIonWeb

桌面端采用用户提供的 `WinUIonWeb-master.zip` 中的组件源码，保存在 `desktop-next/vendor/winui-on-web/`。原始压缩包保留在本机 `.local/reference/WinUIonWeb-master.zip`，该目录不进入版本控制；克隆仓库后的构建直接使用已纳入版本控制的组件源码，无需压缩包。

- 包名：`winuionweb`
- 上游包版本：`2026.1216.4-motion.1`
- 作者版权：Copyright (c) 2026 Furry_Xiyi
- 许可证：MIT，完整文本见 `desktop-next/vendor/winui-on-web/LICENSE`
- 来源压缩包 SHA-256：`1334710a271230bbf8cd76309d76e33ee739f7c4793f6f19e99f9e2661b3bc0b`

组件库包含或参考的 Fluent 图标、WinUI 主题与交互资源、Mica For UWP 等上游资源，详见组件目录内保留的 `THIRD_PARTY_NOTICES.md` 及其引用的许可证。更新组件时应一并保留这些声明。

## npm 依赖

运行时及开发依赖由 `desktop-next/package.json` 与 `desktop-next/package-lock.json` 记录；Vue、Electron、Cordis、ONNX Runtime 以及其他依赖适用其随包提供的许可证。本文件中的组件来源说明不替代各依赖的完整许可文本。
