// 前端设备采集端（WebRTC 真实采集）。
//
// 职责：媒体设备枚举 + 麦克风/摄像头真实取流 + 真实录音。
// 这是 host `device` 采集职责的前端落地端——host 层不采集（会诚实报错，
// "采集已移交前端 WebRTC"），真正的媒体流由本模块用 `navigator.mediaDevices`
// 在 WebView2 / 浏览器里获得。全部返回真实结果，不伪造。

function secureOk() {
  return typeof window !== "undefined" && !!window.isSecureContext;
}

/** 是否具备媒体能力（需要安全上下文才有 navigator.mediaDevices）。 */
export function mediaSupported() {
  return secureOk() && typeof navigator !== "undefined" && !!navigator.mediaDevices?.getUserMedia;
}

/** 把 getUserMedia 常见错误翻译成可读中文（如实，不吞错）。 */
export function describeMediaError(err) {
  if (!err) return "未知错误";
  const name = err && (err.name || err.message) ? (err.name || String(err.message)) : String(err);
  switch (name) {
    case "NotAllowedError":
    case "PermissionDeniedError":
      return "权限被拒绝：请在系统/浏览器授权麦克风或摄像头后重试";
    case "NotFoundError":
    case "DevicesNotFoundError":
      return "找不到请求的设备（本机可能未连接麦克风/摄像头）";
    case "NotReadableError":
      return "设备被占用或驱动异常，无法读取";
    case "OverconstrainedError":
      return "约束条件无法满足（设备不支持该参数）";
    case "SecurityError":
      return "安全上下文不允许（需 localhost / https / Tauri 环境）";
    default:
      return `采集失败[${name}]`;
  }
}

/** 枚举本机真实媒体设备（无需权限即可枚举，label 需授权后才可见）。 */
export async function listDevices() {
  if (!secureOk()) throw new Error("非安全上下文，无法访问媒体设备");
  if (!navigator.mediaDevices?.enumerateDevices) {
    throw new Error("环境不支持媒体设备枚举");
  }
  const list = await navigator.mediaDevices.enumerateDevices();
  return list.map((d, i) => ({
    index: i,
    kind: d.kind, // audioinput | audiooutput | videoinput
    label: d.label || "(未授权，标签不可见)",
    deviceId: d.deviceId,
  }));
}

/** 获取真实麦克风流。 */
export async function captureMic(extra = {}) {
  if (!mediaSupported()) throw new Error("媒体能力不可用（需安全上下文）");
  return navigator.mediaDevices.getUserMedia({
    audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, ...extra },
  });
}

/** 获取真实摄像头流。 */
export async function captureCamera(extra = {}) {
  if (!mediaSupported()) throw new Error("媒体能力不可用（需安全上下文）");
  return navigator.mediaDevices.getUserMedia({
    video: { width: { ideal: 1280 }, height: { ideal: 720 }, ...extra },
  });
}

/** 释放一条媒体流的所有轨道。 */
export function stopStream(stream) {
  stream?.getTracks?.().forEach((t) => { try { t.stop(); } catch {} });
}

/**
 * 真实录制麦克风 `seconds` 秒，返回录制产物的真实信息。
 * @returns {Promise<{sizeBytes:number, mime:string, durationSec:number, audioTracks:string[], blob:Blob}>}
 */
export async function recordAudio(seconds = 3, extra = {}) {
  const stream = await captureMic(extra);
  const audioTracks = stream.getAudioTracks().map((t) => t.label || t.kind);
  if (audioTracks.length === 0) {
    stopStream(stream);
    throw new Error("麦克风流中没有音频轨道");
  }
  if (typeof MediaRecorder === "undefined") {
    stopStream(stream);
    throw new Error("当前环境不支持 MediaRecorder");
  }
  return new Promise((resolve, reject) => {
    let rec;
    try {
      rec = new MediaRecorder(stream);
    } catch (e) {
      stopStream(stream);
      return reject(new Error("创建 MediaRecorder 失败: " + e));
    }
    const chunks = [];
    rec.ondataavailable = (e) => { if (e.data?.size) chunks.push(e.data); };
    rec.onerror = (e) => {
      stopStream(stream);
      reject(new Error("录制错误: " + (e?.error || e)));
    };
    rec.onstop = () => {
      const sizeBytes = chunks.reduce((s, c) => s + c.size, 0);
      const mime = rec.mimeType || "audio/webm";
      stopStream(stream);
      resolve({
        sizeBytes,
        mime,
        durationSec: seconds,
        audioTracks,
        blob: new Blob(chunks, { type: mime }),
      });
    };
    rec.start();
    setTimeout(() => { if (rec.state !== "inactive") rec.stop(); }, seconds * 1000);
  });
}