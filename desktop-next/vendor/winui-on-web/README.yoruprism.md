# YoruPrism 集成说明

本目录来自用户提供的 WinUIonWeb-master.zip，上游版本为 2026.1216.4-motion.1。
原包元数据保存在 package.upstream.json；许可和第三方声明均随源文件保留。

YoruPrism 的适配只包含：

- package.json：把导出入口指向源码，移除上游发布脚本与开发工具依赖，供 Vite 直接编译。
- src/yoruprism-style.css：集中引入上游原有的全局样式。
- README.yoruprism.md、upstream-files.json：集成说明与上游原文件校验清单。
- .gitattributes：仅允许上游源码已有的文件末尾空行，保留原文件内容；应用代码仍使用严格的空白检查。

组件、运行时、主题和素材保持压缩包中的原始内容。校验清单对文本统一按 LF 校验，允许 Windows/Git 正常转换行尾。
YoruPrism 在 src/ui.js 中按需导入并注册控件，在 src/i18n/index.js 中同步中英文资源，不修改上游实现。

更新时从新的授权源码替换本目录，保留新的所有许可说明，更新版本和校验清单，再运行应用构建与全部检查。
