//!
//!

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

const icons = ICONS;

function getInitialTheme() {
  try {
    const saved = localStorage.getItem("yoruprism-theme");
    if (saved === "dark" || saved === "light") return saved;
  } catch {}
  return "light";
}

function applyTheme(mode) {
  document.documentElement.setAttribute("data-theme", mode);
}

const BOTTOM_ITEMS = [
  { id: "theme",    title: null,      icon: null,       action: "theme" },
  { id: "device",   title: "设备采集", icon: "device",   action: "nav" },
  { id: "plugins",  title: "插件管理", icon: "plugins",  action: "nav" },
  { id: "settings", title: "设置",     icon: "settings", action: "nav" },
  { id: "about",    title: "关于",     icon: "about",    action: "nav" },
];

const MENU_ENTRIES = {
  device: { id: "device", title: "设备采集", renderer: "device" },
  plugins: { id: "plugins", title: "插件管理", renderer: "plugins" },
  settings: { id: "settings", title: "设置", renderer: "settings" },
  about: { id: "about", title: "关于", renderer: "about" },
  "prompt-consolidator": { id: "prompt-consolidator", title: "提示词整合", renderer: "prompt-consolidator", icon: "settings" },
};

const FEATURE_ITEMS = [
  "prompt-consolidator",
];

export default function App() {
  const [activeId, setActiveId] = useState("settings");
  const [sidebarCollapsed, setSidebarCollapsed] = useState(true);
  const [theme, setTheme] = useState(getInitialTheme);
  const [pluginStateKey, setPluginStateKey] = React.useState(0);
  const workspaceRef = useRef(null);

  React.useEffect(() => {
    applyTheme(theme);
    try { localStorage.setItem("yoruprism-theme", theme); } catch {}
  }, [theme]);

  React.useEffect(() => {
    initThemes();
    syncHooks();
    const onPluginsChanged = async (event) => {
      const pluginId = event.detail?.plugin_id || null;
      await Promise.all([
        reloadThemes(),
        syncHooks(),
        pluginId ? _HOOK_UNLOAD(pluginId) : Promise.resolve(),
      ]);
    };
    window.addEventListener("yoruprism:plugins-changed", onPluginsChanged);
    return () => window.removeEventListener("yoruprism:plugins-changed", onPluginsChanged);
  }, []);

  const toggleTheme = useCallback(() => {
    const next = theme === "dark" ? "light" : "dark";
    setTheme(next);
  }, [theme]);

  const [menu, setMenu] = useState([]);
  useEffect(() => {
    ensureBabel().catch(() => {});

    const loadMenu = async () => {
      try {
        const res = await rpcSoft("core.ui.menus.list", {}, null);
        const items = (res && Array.isArray(res.entries)) ? res.entries : [];
        setMenu(items);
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
    window.addEventListener("yoruprism:plugins-changed", onPluginsChanged);
    return () => window.removeEventListener("yoruprism:plugins-changed", onPluginsChanged);
  }, []);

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
    if (!MENU_ENTRIES[id] && !rendererCache.current.has(id)) {
      rpcSoft("core.ui.renderer.invoke", { entry_id: id }, null)
        .then((res) => {
          if (res && res.renderer) {
            rendererCache.current.set(id, res.renderer);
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
        { }
        {sidebarCollapsed && (
          <button
            className="sidebar-float-toggle"
            onClick={() => setSidebarCollapsed(false)}
            title="展开导航"
          >
            {icons.expand}
          </button>
        )}
        { }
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
        { }
        <ContentSlot name="sidebar.top" />
        { }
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
        { }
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
        { }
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
      { }
      <ContentHostFallback />
    </>
  );
}
