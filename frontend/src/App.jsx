//! Y30 宿主门面（仿 Y20 App.jsx）。
//!
//! 参考 Y20：侧边栏底部固定「插件管理 / 设置 / 关于 / 主题切换」四个核心入口，
//! 顶部菜单区为空（未来可扩展插件 UI 条目）。
//!
//! 设计要点：
//! - 核心菜单始终有效（设置 / 插件 / 关于），位置由侧边栏 bottom 区决定。
//! - 主题切换走本地 localStorage（backend 无 core.theme）。
//! - 设置页：日志查看 + 危险操作。
//! - 插件页：展示插件管理 UI 骨架，提示 backend 待对接。
//! - 关于页：展示应用信息 + 快捷键。
//! - 任意模块可 `registerRenderer(name, component)` 注入新页面形态。

import React, { useState, useMemo, useCallback, useRef, useEffect } from "react";
import Workspace from "./components/Workspace.jsx";
import OverlayHost from "./components/OverlayHost.jsx";
import ContentSlot from "./components/ContentSlot.jsx";
import ContentHostFallback from "./components/ContentHostFallback.jsx";
import { ICONS } from "./components/Icons.jsx";
import { initThemes, reloadThemes, syncHooks, _HOOK_UNLOAD, BUILTIN_PLUGIN_NS } from "./theme.js";
import { rpcSoft } from "./core.js";
import { loadRemoteRenderer, isBuiltinRenderer, ensureBabel } from "./remoteRenderer.js";
import "./App.css";

// 图标表
const icons = ICONS;

// 从 localStorage 读取主题偏好，默认浅色
function getInitialTheme() {
  try {
    const saved = localStorage.getItem("y30-theme");
    if (saved === "dark" || saved === "light") return saved;
  } catch {}
  return "light";
}

// 应用主题到 DOM
function applyTheme(mode) {
  document.documentElement.setAttribute("data-theme", mode);
}

// 侧边栏底部固定按钮（从上到下：主题切换 / 设备采集 / 插件管理 / 设置 / 关于）
const BOTTOM_ITEMS = [
  { id: "theme",    title: null,      icon: null,       action: "theme" },
  { id: "device",   title: "设备采集", icon: "device",   action: "nav" },
  { id: "plugins",  title: "插件管理", icon: "plugins",  action: "nav" },
  { id: "settings", title: "设置",     icon: "settings", action: "nav" },
  { id: "about",    title: "关于",     icon: "about",    action: "nav" },
];

// 菜单条目映射表（id → entry 对象）
const MENU_ENTRIES = {
  device: { id: "device", title: "设备采集", renderer: "device" },
  plugins: { id: "plugins", title: "插件管理", renderer: "plugins" },
  settings: { id: "settings", title: "设置", renderer: "settings" },
  about: { id: "about", title: "关于", renderer: "about" },
  "prompt-consolidator": { id: "prompt-consolidator", title: "提示词整合", renderer: "prompt-consolidator", icon: "settings" },
};

// 宿主内建的功能页（导入到顶部菜单，动态插件条目前展示；不依赖任何插件）。
const FEATURE_ITEMS = [
  "prompt-consolidator",
];

export default function App() {
  const [activeId, setActiveId] = useState("settings");
  const [sidebarCollapsed, setSidebarCollapsed] = useState(true);
  const [theme, setTheme] = useState(getInitialTheme);
  const [pluginStateKey, setPluginStateKey] = React.useState(0);
  const workspaceRef = useRef(null);

  // 应用浅色/深色模式
  React.useEffect(() => {
    applyTheme(theme);
    try { localStorage.setItem("y30-theme", theme); } catch {}
  }, [theme]);

  // 初始化外观主题（"UI 即插件"）：拉取主题插件清单 + 恢复上次选择并应用
  React.useEffect(() => {
    initThemes();
    syncHooks();
    // 插件安装/卸载后刷新主题清单 + hook
    const onPluginsChanged = async (event) => {
      const pluginId = event.detail?.plugin_id || null;
      await Promise.all([
        reloadThemes(),
        syncHooks(),
        pluginId ? _HOOK_UNLOAD(pluginId) : Promise.resolve(),
      ]);
    };
    window.addEventListener("y30:plugins-changed", onPluginsChanged);
    return () => window.removeEventListener("y30:plugins-changed", onPluginsChanged);
  }, []);

  const toggleTheme = useCallback(() => {
    const next = theme === "dark" ? "light" : "dark";
    setTheme(next);
  }, [theme]);

  // 顶部菜单区：从后端动态加载插件注册的 UI 条目
  const [menu, setMenu] = useState([]);
  useEffect(() => {
    // 应用启动即提前预热 Babel，首次进入插件页免下载等待
    ensureBabel().catch(() => {});

    const loadMenu = async () => {
      try {
        const res = await rpcSoft("core.ui.menus.list", {}, null);
        const items = (res && Array.isArray(res.entries)) ? res.entries : [];
        setMenu(items);
        // 预热：Babel 预热后立即预编译所有插件渲染器，进入页面时直接取缓存
        const pluginEntries = (items || []).filter(
          (it) => it && it.renderer && !isBuiltinRenderer(it.renderer)
        );
        if (pluginEntries.length) {
          ensureBabel()
            .then(() => {
              pluginEntries.forEach((it) => loadRemoteRenderer(it.renderer, it.id).catch(() => {}));
            })
            .catch(() => {});
        }
      } catch {
        setMenu([]);
      }
    };
    loadMenu();
    const onPluginsChanged = () => { loadMenu(); rendererCache.current.clear(); setPluginStateKey(k => k + 1); };
    window.addEventListener("y30:plugins-changed", onPluginsChanged);
    return () => window.removeEventListener("y30:plugins-changed", onPluginsChanged);
  }, []);

  // 当前激活的菜单条目（优先从插件缓存，其次从内置映射）
  const rendererCache = useRef(new Map());

  const activeEntry = useMemo(() => {
    if (MENU_ENTRIES[activeId]) {
      return MENU_ENTRIES[activeId];
    }
    if (rendererCache.current.has(activeId)) {
      const r = rendererCache.current.get(activeId);
      const entry = {
        id: r?.id || activeId,
        title: r?.title || activeId.split('.').pop() || activeId,
        renderer: r?.renderer || '',
        service: r?.service || '',
        plugin_id: r?.service || ''
      };
      return entry;
    }
    // 插件条目：从已加载的菜单里找 renderer 名
    const menuEntry = menu.find((m) => m.id === activeId);
    if (menuEntry && menuEntry.renderer) {
      return {
        id: menuEntry.id,
        title: menuEntry.title || menuEntry.id.split('.').pop() || menuEntry.id,
        renderer: menuEntry.renderer,
        plugin_id: menuEntry.plugin_id || menuEntry.service || ''
      };
    }
    return MENU_ENTRIES.settings;
  }, [activeId, menu]);

  const handleOpenPage = useCallback((id) => {
    setActiveId(id);
    // 若是插件注册的 renderer，通过后端获取完整配置并缓存
    if (!MENU_ENTRIES[id] && !rendererCache.current.has(id)) {
      rpcSoft("core.ui.renderer.invoke", { entry_id: id }, null)
        .then((res) => {
          if (res && res.renderer) {
            rendererCache.current.set(id, res.renderer);
            // 触发重新计算 activeEntry
            setActiveId(id);
          }
        })
        .catch(() => {});
    }
  }, [activeId, menu]);

  const handleActiveChange = (id) => {
    if (id) setActiveId(id);
  };

  return (
    <>
      <div className="app-container">
        {/* 抽屉收起时的浮动展开入口 */}
        {sidebarCollapsed && (
          <button
            className="sidebar-float-toggle"
            onClick={() => setSidebarCollapsed(false)}
            title="展开导航"
          >
            {icons.expand}
          </button>
        )}
        {/* 遮罩层：点击关闭侧边栏 */}
        {!sidebarCollapsed && (
          <div
            className="sidebar-backdrop visible"
            onClick={() => setSidebarCollapsed(true)}
          />
        )}
        <nav className={`sidebar ${sidebarCollapsed ? "collapsed" : ""}`}>
        <div className="sidebar-header">
          <button
            className="sidebar-toggle"
            onClick={() => setSidebarCollapsed(!sidebarCollapsed)}
            title={sidebarCollapsed ? "展开导航" : "收起导航"}
          >
            {sidebarCollapsed ? icons.expand : icons.collapse}
          </button>
        </div>
        {/* 宿主预留孔位：插件内容组件（前端内容扩展） */}
        <ContentSlot name="sidebar.top" />
        {/* 顶部菜单区：插件注册条目（动态，按 order 升序）+ 宿主内建功能页（静态，排在最后） */}
        <div className="sidebar-menu">
          {menu.map((item) => (
            <button
              key={item.id}
              className={`menu-item ${activeId === item.id ? "active" : ""}`}
              onClick={() => handleOpenPage(item.id)}
              title={item.title}
            >
              <span className="menu-icon">{icons[item.icon] || icons.plugins}</span>
              {!sidebarCollapsed && <span className="menu-label">{item.title}</span>}
            </button>
          ))}
          {FEATURE_ITEMS.map((id) => {
            const it = MENU_ENTRIES[id];
            return (
              <button
                key={id}
                className={`menu-item ${activeId === id ? "active" : ""}`}
                onClick={() => handleOpenPage(id)}
                title={it.title}
              >
                <span className="menu-icon">{icons[it.icon] || icons.plugins}</span>
                {!sidebarCollapsed && <span className="menu-label">{it.title}</span>}
              </button>
            );
          })}
        </div>
        {/* 底部固定入口 */}
        <div className="sidebar-bottom">
          {BOTTOM_ITEMS.map((item) => {
            const isActive = item.id === activeId;
            if (item.action === "theme") {
              return (
                <button
                  key="theme"
                  className="menu-item"
                  onClick={toggleTheme}
                  title={theme === "dark" ? "切换到浅色模式" : "切换到深色模式"}
                >
                  <span className="menu-icon">{theme === "dark" ? icons.lightMode : icons.darkMode}</span>
                  {!sidebarCollapsed && <span className="menu-label">{theme === "dark" ? "浅色模式" : "深色模式"}</span>}
                </button>
              );
            }
            return (
              <button
                key={item.id}
                className={`menu-item ${isActive ? "active" : ""}`}
                onClick={() => handleOpenPage(item.id)}
                title={item.title}
              >
                <span className="menu-icon">{icons[item.icon]}</span>
                {!sidebarCollapsed && <span className="menu-label">{item.title}</span>}
              </button>
            );
          })}
        </div>
      </nav>
      <main className="content-area">
        {/* 宿主预留孔位：工作区头部 */}
        <ContentSlot name="workspace.header" />
        <Workspace
          key={pluginStateKey}
          ref={workspaceRef}
          onActiveChange={handleActiveChange}
          activeEntry={activeEntry}
          entries={menu}
        />
      </main>
      </div>
      <OverlayHost />
      {/* 未知内容锚点兜底：插件自由声明的新区域，不丢弃 */}
      <ContentHostFallback />
    </>
  );
}
