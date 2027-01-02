//!

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";

function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="yoruprism-content-item">${html}</body></html>`;
}

export default function ContentSlot({ name }) {
  const [items, setItems] = useState(null);
  const mounted = useRef(true);

  const refresh = useCallback(async () => {
    const res = await rpcSoft("core.content.list", {}, null);
    const payload = res && res.content ? res.content : null;
    const entries = (payload && Array.isArray(payload.entries)) ? payload.entries : [];
    const mine = entries.filter((e) => e.anchor === name);
    if (mounted.current) setItems(mine);
  }, [name]);

  useEffect(() => {
    mounted.current = true;
    refresh();
    const onChanged = () => refresh();
    window.addEventListener("yoruprism:plugins-changed", onChanged);
    return () => {
      mounted.current = false;
      window.removeEventListener("yoruprism:plugins-changed", onChanged);
    };
  }, [refresh]);

  if (!items || items.length === 0) return null;

  return (
    <div className="yoruprism-content-slot" data-content-anchor={name}>
      {items.map((it) => (
        <div key={it.id} className="yoruprism-content-item" data-content-id={it.id} title={it.title || it.id}>
          <iframe
            className="yoruprism-content-frame"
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
