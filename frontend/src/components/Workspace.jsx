//! UI 协调器 —— Y30 门面的"顶部协调器"（仿 Y20 Workspace）。
//!
//! 定位：宿主只提供"渲染器注册表空位 + 内容区渲染"，不锁定任何具体页面形态。
//! - 渲染器注册表：kind/renderer → React 组件。内置若干核心渲染器；
//!   外部模块可经 `registerRenderer`（remoteRenderer.js）在运行时注入，
//!   无需修改本源码。
//! - 未知 renderer → 回落渲染 [`PlaceholderPage`]（如实提示"该能力由插件提供，
//!   请注册对应渲染器"），不崩页、不静默吞。
//! - 插件崩溃 → PluginErrorBoundary 兜底，显示占位页而非白屏。
//! - 渲染器解析：内置 -> 已注册自定义 -> 远程桥（异步取插件源码并注册）。

import React, { Component, forwardRef, useImperativeHandle } from "react";
import PlaceholderPage from "../pages/PlaceholderPage.jsx";
import SettingsPage from "../pages/SettingsPage.jsx";
import PluginsPage from "../pages/PluginsPage.jsx";
import AboutPage from "../pages/AboutPage.jsx";
import DevicePage from "../pages/DevicePage.jsx";
import PromptConsolidatorPage from "../pages/PromptConsolidatorPage.jsx";
import {
  CUSTOM_RENDERERS,
  loadRemoteRenderer,
} from "../remoteRenderer.js";

/// 内置渲染器（协调器出厂即认识的 renderer 名）。
export const BUILTIN_RENDERERS = {
  settings: SettingsPage,
  plugins: PluginsPage,
  about: AboutPage,
  device: DevicePage,
  "prompt-consolidator": PromptConsolidatorPage,
};

/** 解析 renderer → 组件；未识别回到"远程加载器"（异步取插件源码并注册）。 */
function resolveRenderer(name) {
  if (BUILTIN_RENDERERS[name]) return BUILTIN_RENDERERS[name];
  if (CUSTOM_RENDERERS.has(name)) return CUSTOM_RENDERERS.get(name);
  return RemoteRendererBridge;
}

/**
 * 插件渲染错误边界：插件组件在渲染/生命周期中抛错时，捕获并显示占位页，
 * 避免整棵 React 树卸载（历史白屏问题的根源之一）。
 */
class PluginErrorBoundary extends Component {
  constructor(props) {
    super(props);
    this.state = { error: null };
  }
  static getDerivedStateFromError(error) {
    return { error };
  }
  componentDidCatch(error) {
    console.error("[Y30] 插件渲染器崩溃：", error && (error.message || error));
  }
  render() {
    if (this.state.error) {
      const err = this.state.error;
      return (
        <PlaceholderPage
          title={this.props.title || "插件页面"}
          note={String((err && err.message) || err)}
        />
      );
    }
    return this.props.children;
  }
}

/**
 * 远程渲染器桥梁：本地未注册的 renderer（由插件提供）在此异步向宿主要源码、
 * 编译并注册（注册后后续渲染直接命中 CUSTOM_RENDERERS，不再走此桥）。
 * 加载失败 → 回落占位页（不崩、不假装）。核心页面 = 插件协议 props：
 * title/service/method/pluginId/entry，以及方案 A 注入的 React 与 hooks。
 */
function RemoteRendererBridge({ title, method, entry, entryId, service, pluginId }) {
  const name = (entry && entry.renderer) || "";
  const eid = entryId || (entry && entry.id) || "";
  const [state, setState] = React.useState({ comp: null, failed: false });

  React.useEffect(() => {
    let alive = true;
    loadRemoteRenderer(name, eid)
      .then((c) => {
        if (!alive) return;
        setState(c ? { comp: c, failed: false } : { comp: null, failed: true });
      })
      .catch(() => {
        if (alive) setState({ comp: null, failed: true });
      });
    return () => { alive = false; };
  }, [name, eid]);

  if (state.comp) {
    const entryData = entry && entry.id ? entry : null;
    // 方案 A：宿主注入 React 与 hooks（同一实例），插件从 props 取用。
    const finalProps = {
      title: title || name || (entryData && entryData.title) || eid,
      service: service || (entryData && entryData.service),
      method: method,
      pluginId: pluginId || (entryData && entryData.plugin_id),
      entry: entryData,
      React,
      hooks: {
        useState: React.useState,
        useEffect: React.useEffect,
        useRef: React.useRef,
        useMemo: React.useMemo,
        useCallback: React.useCallback,
        useContext: React.useContext,
        useReducer: React.useReducer,
      },
    };
    return React.createElement(state.comp, finalProps);
  }
  if (state.failed) {
    return (
      <PlaceholderPage
        title={title || name}
        note="该插件渲染器未提供源码，或宿主运行时加载失败。"
      />
    );
  }
  return (
    <div className="page">
      <div className="loading"><div className="spinner" />加载插件渲染器 {name || "..."}...</div>
    </div>
  );
}

const Workspace = forwardRef(({ activeEntry, entries = [], onActiveChange }, ref) => {
  // 暴露 openPage 给父组件（App.jsx 使用）
  useImperativeHandle(ref, () => ({
    openPage: (id) => {
      if (onActiveChange) onActiveChange(id);
    },
  }));

  // 兜底：activeEntry 为 null 或 undefined 时，回落默认设置页
  const defaultEntry = { id: "settings", title: "设置", renderer: "settings" };
  const entry = activeEntry || defaultEntry;
  const Comp = resolveRenderer(entry.renderer);
  const pageTitle = entry.title || entry.renderer || "插件页面";

  return (
    <div className="workspace-host">
      <PluginErrorBoundary title={pageTitle}>
        <Comp
          title={entry.title}
          service={entry.service}
          method={entry.method}
          pluginId={entry.plugin_id}
          entry={entry}
          entryId={entry.id}
        />
      </PluginErrorBoundary>
    </div>
  );
});

Workspace.displayName = "Workspace";

export default Workspace;