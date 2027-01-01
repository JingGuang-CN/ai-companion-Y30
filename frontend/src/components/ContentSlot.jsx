//! 内容锚点槽位（前端内容扩展 · 锚点管线）。
//!
//! 宿主在真实 UI 里预留"孔位"（如侧栏顶部 / 工作区头部 / 工作区底部），
//! 插件经 manifest `content` 声明的自包含 HTML 组件会被渲染进对应孔位，
//! 以沙箱 iframe（opaque origin）承载 —— 宿主本体只读，停用即揭膜。
//! 空孔位不渲染（宿主布局不受插件有无影响）。

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";

/** 把插件片段包成自包含文档（iframe srcDoc 用）。 */
function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="y30-content-item">${html}</body></html>`;
}

/**
 * 渲染某内容锚点上的全部插件组件（按 order 升序）。
 * @param {{ name: string, title?: string }} props  name = 锚点（如 sidebar.top）
 */
export default function ContentSlot({ name }) {
  const [items, setItems] = useState(null); // null=加载中，[]=无内容
  const mounted = useRef(true);

  const refresh = useCallback(async () => {
    const res = await rpcSoft("core.content.list", {}, null);
    // 响应结构：{ content: { known_anchors: [...], entries: [...] } }
    const payload = res && res.content ? res.content : null;
    const entries = (payload && Array.isArray(payload.entries)) ? payload.entries : [];
    // 只保留本锚点条目（服务端已按 order 返回，这里再做一次锚点过滤）。
    const mine = entries.filter((e) => e.anchor === name);
    if (mounted.current) setItems(mine);
  }, [name]);

  useEffect(() => {
    mounted.current = true;
    refresh();
    const onChanged = () => refresh();
    window.addEventListener("y30:plugins-changed", onChanged);
    return () => {
      mounted.current = false;
      window.removeEventListener("y30:plugins-changed", onChanged);
    };
  }, [refresh]);

  if (!items || items.length === 0) return null;

  return (
    <div className="y30-content-slot" data-content-anchor={name}>
      {items.map((it) => (
        <div key={it.id} className="y30-content-item" data-content-id={it.id} title={it.title || it.id}>
          <iframe
            className="y30-content-frame"
            title={it.title || it.id}
            srcDoc={wrapHtml(it.html)}
            sandbox="allow-scripts allow-forms allow-modals"
            loading="lazy"
          />
        </div>
      ))}
    </div>
  );
}