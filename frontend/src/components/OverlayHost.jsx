//!
//!

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";
import { loadRemoteRenderer } from "../remoteRenderer.js";

function OverlayFrame({ content, interactive }) {
  const sandbox = interactive ? "allow-scripts allow-forms allow-modals" : "allow-scripts";
  return (
    <iframe
      className="yoruprism-overlay-frame"
      title="插件覆盖层（iframe 舱）"
      srcDoc={content}
      sandbox={sandbox}
      loading="lazy"
    />
  );
}

function FloatCard({ overlay }) {
  return (
    <div className="yoruprism-overlay-card" title={overlay.title}>
      <div className="yoruprism-overlay-card-body">
        <OverlayFrame content={overlay.content} interactive />
      </div>
    </div>
  );
}

function PersistentEffect({ overlay }) {
  const [comp, setComp] = useState(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let alive = true;
    const start = () => {
      loadRemoteRenderer(overlay.renderer, overlay.id)
        .then((c) => {
          if (!alive) return;
          if (c) setComp(c);
          else setFailed(true);
        })
        .catch(() => { if (alive) setFailed(true); });
    };
    let timer = null;
    if (typeof requestIdleCallback === "function") {
      requestIdleCallback(() => start(), { timeout: 500 });
    } else {
      timer = setTimeout(start, 80);
    }
    return () => {
      alive = false;
      if (timer) clearTimeout(timer);
    };
  }, [overlay.id, overlay.renderer]);

  if (!comp) return null;
  const finalProps = {
    title: overlay.title,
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
  return React.createElement(comp, finalProps);
}

export default function OverlayHost() {
  const [overlays, setOverlays] = useState([]);
  const mounted = useRef(true);

  const refresh = useCallback(async () => {
    if (!mounted.current) return;
    const res = await rpcSoft("core.ui.overlays", {}, null);
    const list = (res && Array.isArray(res.overlays))
      ? res.overlays
      : null;
    if (!list) {
      const old = await rpcSoft("overlay_list", {}, []);
      if (mounted.current) setOverlays(Array.isArray(old?.overlays) ? old.overlays : []);
      return;
    }
    setOverlays(list);
  }, []);

  useEffect(() => {
    mounted.current = true;
    refresh();
    window.addEventListener("yoruprism:plugins-changed", refresh);
    return () => {
      mounted.current = false;
      window.removeEventListener("yoruprism:plugins-changed", refresh);
    };
  }, [refresh]);

  if (overlays.length === 0) return null;

  const bg = overlays.filter((o) => o.slot === "background");
  const floats = overlays.filter((o) => o.slot === "float");
  const effects = overlays.filter((o) => o.slot === "effects" && o.renderer);
  const others = overlays.filter((o) => o.slot !== "background" && o.slot !== "float" && o.slot !== "effects");
  const unknownSlots = new Map();
  for (const o of others) {
    if (!unknownSlots.has(o.slot)) unknownSlots.set(o.slot, []);
    unknownSlots.get(o.slot).push(o);
  }

  return (
    <>
      {bg.length > 0 && (
        <div className="yoruprism-overlay-bg">
          {bg.map((o) => (
            <div key={o.id} className="yoruprism-overlay-bg-item">
              <OverlayFrame content={o.content} interactive={false} />
            </div>
          ))}
        </div>
      )}
      {floats.map((o) => (
        <FloatCard key={o.id} overlay={o} />
      ))}
      {effects.length > 0 && (
        <div className="yoruprism-overlay-effects">
          {effects.map((o) => (
            <PersistentEffect key={o.id} overlay={o} />
          ))}
        </div>
      )}
      { }
      {Array.from(unknownSlots.entries()).map(([slot, items]) => (
        <div key={slot} className="yoruprism-overlay-slot" data-overlay-slot={slot}>
          {items.map((o) => (
            <div key={o.id} className="yoruprism-overlay-unknown-item">
              <OverlayFrame content={o.content} interactive={o.slot === "float"} />
            </div>
          ))}
        </div>
      ))}
    </>
  );
}
