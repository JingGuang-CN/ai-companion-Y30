//! 覆盖层宿主（仿 Y20 OverlayHost）。
//!
//! 宿主只提供两舱槽位：
//!   - background：铺最底、不挡交互（pointer-events:none），装 Live2D/粒子等背景；
//!   - float：可拖浮层卡片（默认右上）。
//! 插件投递的内容放进 <iframe sandbox>（独立文档、opaque origin 隔离），
//! 宿主本体只读；卸载插件 = 移除这个 iframe = 揭膜，底层原貌未被动过，无需"还原"。
//!
//! 数据来源：`core.ui.overlays` RPC。兼容旧 `overlay_list` 端点名。

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";
import { loadRemoteRenderer } from "../remoteRenderer.js";

function OverlayFrame({ content, interactive }) {
  const sandbox = interactive ? "allow-scripts allow-forms allow-modals" : "allow-scripts";
  return (
    <iframe
      className="y30-overlay-frame"
      title="插件覆盖层（iframe 舱）"
      srcDoc={content}
      sandbox={sandbox}
      loading="lazy"
    />
  );
}

function FloatCard({ overlay }) {
  return (
    <div className="y30-overlay-card" title={overlay.title}>
      <div className="y30-overlay-card-body">
        <OverlayFrame content={overlay.content} interactive />
      </div>
    </div>
  );
}

/**
 * effects 槽位：把插件编译后的渲染器 React 组件持久挂载到顶层覆盖层。
 * 专供需要"主文档全局监听 + 常驻 rAF"的特效（鼠标光效/拖尾）——
 * iframe 隔离文档拿不到主文档的全局 mousemove，故必须走编译组件而非 iframe。
 * 卸载插件 = overlay 从清单消失 = 本组件 unmount = 揭膜，底层只读。
 */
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
    // 懒加载：特效渲染器(编译+实例化)延迟到首批空闲再执行，避免冷启动首绘被主线程
    // Babel 编译卡住（配合 remoteRenderer 的磁盘缓存，命中时零编译毫秒级）。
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
    // core.ui.overlays 为正式端点；兼容旧 overlay_list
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
    // 插件安装/卸载后刷新覆盖层
    window.addEventListener("y30:plugins-changed", refresh);
    return () => {
      mounted.current = false;
      window.removeEventListener("y30:plugins-changed", refresh);
    };
  }, [refresh]);

  if (overlays.length === 0) return null;

  // 已知槽位
  const bg = overlays.filter((o) => o.slot === "background");
  const floats = overlays.filter((o) => o.slot === "float");
  // effects 槽位：常驻顶层特效层，仅接受 renderer 型（无 renderer 的内容型覆盖层被忽略）
  const effects = overlays.filter((o) => o.slot === "effects" && o.renderer);
  // 未知槽位：兜底渲染为通用容器，不丢弃插件声明
  const others = overlays.filter((o) => o.slot !== "background" && o.slot !== "float" && o.slot !== "effects");
  // 按 slot 分组（保留原始顺序，便于调试）
  const unknownSlots = new Map();
  for (const o of others) {
    if (!unknownSlots.has(o.slot)) unknownSlots.set(o.slot, []);
    unknownSlots.get(o.slot).push(o);
  }

  return (
    <>
      {bg.length > 0 && (
        <div className="y30-overlay-bg">
          {bg.map((o) => (
            <div key={o.id} className="y30-overlay-bg-item">
              <OverlayFrame content={o.content} interactive={false} />
            </div>
          ))}
        </div>
      )}
      {floats.map((o) => (
        <FloatCard key={o.id} overlay={o} />
      ))}
      {effects.length > 0 && (
        <div className="y30-overlay-effects">
          {effects.map((o) => (
            <PersistentEffect key={o.id} overlay={o} />
          ))}
        </div>
      )}
      {/* 未知槽位兜底：以 slot 名称为 key 渲染通用容器 */}
      {Array.from(unknownSlots.entries()).map(([slot, items]) => (
        <div key={slot} className="y30-overlay-slot" data-overlay-slot={slot}>
          {items.map((o) => (
            <div key={o.id} className="y30-overlay-unknown-item">
              <OverlayFrame content={o.content} interactive={o.slot === "float"} />
            </div>
          ))}
        </div>
      ))}
    </>
  );
}