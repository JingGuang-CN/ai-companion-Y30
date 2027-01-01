// 设备采集端 —— Y30 真实媒体取流落地页。
//
// 职责：把《media.js》接进 UI，供用户/开发者在本地实测设备采集是否真实可用。
// - 环境自检：是否安全上下文 / 是否具备媒体能力（如实显示，不假装）。
// - 枚举设备：真正走 navigator.mediaDevices.enumerateDevices() 列出本机设备。
// - 测麦克风：真实 getUserMedia 取流 + MediaRecorder 录音，返回真实产物尺寸/编码。
// - 测摄像头：真实取流并渲染到 <video>，可开始/停止预览。
//
// 全部结果均来自真实采集，不伪造；失败时用 describeMediaError 如实报错。

import React, { useState, useRef } from "react";
import {
  mediaSupported, listDevices, captureMic, captureCamera,
  stopStream, recordAudio, describeMediaError,
} from "../media.js";

export default function DevicePage() {
  const [starting, setStarting] = useState(false);
  const [busy, setBusy] = useState("");
  const [devices, setDevices] = useState([]);
  const [micResult, setMicResult] = useState(null);
  const [micError, setMicError] = useState("");
  const [cameraError, setCameraError] = useState("");
  const [camPreview, setCamPreview] = useState(false);
  const videoRef = useRef(null);
  const camStreamRef = useRef(null);

  const supported = mediaSupported();

  const run = async (label, fn, setOk, setErr) => {
    setBusy(label); setErr(""); setOk(null);
    try {
      const r = await fn();
      setOk(r);
    } catch (e) {
      setErr(describeMediaError(e));
    } finally {
      setBusy("");
    }
  };

  const onEnumerate = () =>
    run("枚举设备", async () => {
      const list = await listDevices();
      setDevices(list);
      return { count: list.length };
    }, setMicResult, setMicError);

  const onTestMic = () =>
    run("测麦克风", () => recordAudio(3), setMicResult, setMicError);

  const onTestCamera = async () => {
    if (camPreview) { stopCamera(); return; }
    setCameraError("");
    try {
      const stream = await captureCamera();
      camStreamRef.current = stream;
      setCamPreview(true);
      setTimeout(() => { if (videoRef.current) { videoRef.current.srcObject = stream; } }, 0);
    } catch (e) {
      setCameraError(describeMediaError(e));
    }
  };

  const stopCamera = () => {
    stopStream(camStreamRef.current);
    camStreamRef.current = null;
    if (videoRef.current) videoRef.current.srcObject = null;
    setCamPreview(false);
  };

  const playMic = () => {
    if (!micResult?.blob) return;
    const url = URL.createObjectURL(micResult.blob);
    const a = new Audio(url);
    a.play().catch(() => setMicError("播放失败（请在交互动作后重试）"));
  };

  const kindLabel = (k) =>
    k === "audioinput" ? "麦克风" : k === "audiooutput" ? "扬声器" : k === "videoinput" ? "摄像头" : k;

  return (
    <div className="device-page">
      <style>{`
        .device-page { max-width: 760px; margin: 0 auto; padding: 24px 20px; }
        .device-page .d-card { background: var(--bg-card); border: 1px solid var(--border);
          border-radius: var(--radius); padding: 18px 20px; margin-bottom: 16px; }
        .device-page h3 { margin: 0 0 4px; font-size: 15px; color: var(--text); }
        .device-page .d-sub { margin: 0 0 14px; font-size: 12px; color: var(--text-muted); }
        .device-page .d-badge { display: inline-flex; align-items: center; gap: 6px;
          padding: 2px 10px; border-radius: 999px; font-size: 12px; }
        .device-page .d-badge.ok { background: var(--success-bg); color: var(--success); }
        .device-page .d-badge.warn { background: var(--warning-bg); color: var(--warning); }
        .device-page .d-badge.bad { background: var(--danger-bg); color: var(--danger); }
        .device-page .d-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
        .device-page .d-btn { border: 1px solid var(--border-strong); background: var(--bg-input);
          color: var(--text); border-radius: var(--radius-sm); padding: 8px 14px; font-size: 13px;
          cursor: pointer; }
        .device-page .d-btn.primary { background: var(--accent); border-color: var(--accent);
          color: var(--text-on-accent); }
        .device-page .d-btn:disabled { opacity: .5; cursor: not-allowed; }
        .device-page .d-err { color: var(--danger); font-size: 12px; margin-top: 10px;
          background: var(--danger-bg); border-radius: var(--radius-sm); padding: 8px 10px; }
        .device-page .d-list { margin-top: 12px; display: grid; gap: 6px; }
        .device-page .d-item { display: flex; justify-content: space-between; gap: 12px;
          font-size: 13px; padding: 8px 10px; border-radius: var(--radius-sm);
          background: var(--bg-secondary); border: 1px solid var(--border); }
        .device-page .d-item .t { color: var(--text); }
        .device-page .d-item .k { color: var(--accent); font-size: 12px; flex-shrink: 0; }
        .device-page .d-item .l { color: var(--text-muted); font-size: 12px; font-family: monospace;
          word-break: break-all; }
        .device-page .d-metric { display: flex; gap: 20px; flex-wrap: wrap; margin-top: 12px; }
        .device-page .d-metric .m { font-size: 13px; color: var(--text-secondary); }
        .device-page .d-metric .m b { color: var(--text); font-weight: 600; }
        .device-page .d-video { width: 100%; max-height: 360px; border-radius: var(--radius);
          background: #000; margin-top: 12px; }
        .device-page .d-note { font-size: 12px; color: var(--text-muted); margin-top: 6px; }
      `}</style>

      {/* 能力总检 */}
      <div className="d-card">
        <h3>环境自检</h3>
        <p className="d-sub">设备采集走 WebView2 的 WebRTC，需安全上下文。这里如实显示本机是否具备采集能力。</p>
        <div className="d-row">
          <span className={`d-badge ${starting ? "ok" : "warn"}`}>· 安全上下文</span>
          <span className={`d-badge ${supported ? "ok" : "bad"}`}>
            {supported ? "媒体能力可用" : "媒体能力不可用"}
          </span>
        </div>
        {!supported && (
          <div className="d-err">当前环境不支持媒体采集（需 localhost / https / Tauri 桌面）。请用浏览器打开本页实测。</div>
        )}
      </div>

      {/* 枚举设备 */}
      <div className="d-card">
        <h3>① 枚举本机设备</h3>
        <p className="d-sub">调用 navigator.mediaDevices.enumerateDevices()，列出真实设备。标签在授权前会被系统隐藏。</p>
        <button className="d-btn primary" onClick={onEnumerate} disabled={!!busy}>
          {busy === "枚举设备" ? "枚举中…" : "枚举设备"}
        </button>
        {devices.length > 0 && (
          <div className="d-list">
            {devices.map((d, i) => (
              <div className="d-item" key={i}>
                <span className="t">{kindLabel(d.kind)} · {d.label}</span>
                <span className="l">{d.deviceId ? d.deviceId.slice(0, 20) + "…" : "(无 id)"}</span>
              </div>
            ))}
          </div>
        )}
        {micResult?.count != null && <p className="d-note">共枚举 {micResult.count} 个设备。</p>}
        {micError && <div className="d-err">{micError}</div>}
      </div>

      {/* 测麦克风 */}
      <div className="d-card">
        <h3>② 测麦克风（真实录音 3 秒）</h3>
        <p className="d-sub">getUserMedia 取流 + MediaRecorder 录制，返回真实字节数与编码。首次会请求麦克风权限。</p>
        <div className="d-row">
          <button className="d-btn primary" onClick={onTestMic} disabled={!!busy}>
            {busy === "测麦克风" ? "录音中…" : "开始录音"}
          </button>
          {micResult?.audioTracks && micResult.audioTracks.length > 0 && (
            <>
              <button className="d-btn" onClick={playMic}>回放</button>
              <button className="d-btn" onClick={() => setMicResult(null)}>清空</button>
            </>
          )}
        </div>
        {micResult?.sizeBytes != null && (
          <div className="d-metric">
            <span className="m">大小 <b>{(micResult.sizeBytes / 1024).toFixed(1)} KB</b></span>
            <span className="m">编码 <b>{micResult.mime}</b></span>
            <span className="m">时长 <b>{micResult.durationSec}s</b></span>
            <span className="m">轨道 <b>{micResult.audioTracks.join(", ")}</b></span>
          </div>
        )}
        {micError && <div className="d-err">{micError}</div>}
      </div>

      {/* 测摄像头 */}
      <div className="d-card">
        <h3>③ 测摄像头（真实预览）</h3>
        <p className="d-sub">getUserMedia 取 1280×720 视频流并渲染到本地 <span>video</span> 元素。首次会请求摄像头权限。</p>
        <button className="d-btn primary" onClick={onTestCamera} disabled={!!busy}>
          {camPreview ? "停止预览" : "开始预览"}
        </button>
        {camPreview && <video ref={videoRef} className="d-video" autoPlay playsInline muted />}
        {cameraError && <div className="d-err">{cameraError}</div>}
      </div>
    </div>
  );
}