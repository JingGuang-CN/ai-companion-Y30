function hasSecureContext() {
  return typeof window !== 'undefined' && !!window.isSecureContext
}

export function mediaSupported() {
  return (
    hasSecureContext() && typeof navigator !== 'undefined' && !!navigator.mediaDevices?.getUserMedia
  )
}

export function describeMediaError(error) {
  if (!error) return '未知错误'
  const name =
    error && (error.name || error.message) ? error.name || String(error.message) : String(error)
  switch (name) {
    case 'NotAllowedError':
    case 'PermissionDeniedError':
      return '权限被拒绝：请在系统/浏览器授权麦克风或摄像头后重试'
    case 'NotFoundError':
    case 'DevicesNotFoundError':
      return '找不到请求的设备（本机可能未连接麦克风/摄像头）'
    case 'NotReadableError':
      return '设备被占用或驱动异常，无法读取'
    case 'OverconstrainedError':
      return '约束条件无法满足（设备不支持该参数）'
    case 'SecurityError':
      return '安全上下文不允许（需 localhost / https / Tauri 环境）'
    default:
      return `采集失败[${name}]`
  }
}

export async function listDevices() {
  if (!hasSecureContext()) throw new Error('非安全上下文，无法访问媒体设备')
  if (!navigator.mediaDevices?.enumerateDevices) {
    throw new Error('环境不支持媒体设备枚举')
  }
  const devices = await navigator.mediaDevices.enumerateDevices()
  return devices.map((device, index) => ({
    index,
    kind: device.kind, // audioinput | audiooutput | videoinput
    label: device.label || '(未授权，标签不可见)',
    deviceId: device.deviceId,
  }))
}

export async function captureMic(options = {}) {
  if (!mediaSupported()) throw new Error('媒体能力不可用（需安全上下文）')
  return navigator.mediaDevices.getUserMedia({
    audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, ...options },
  })
}

export async function captureCamera(options = {}) {
  if (!mediaSupported()) throw new Error('媒体能力不可用（需安全上下文）')
  return navigator.mediaDevices.getUserMedia({
    video: { width: { ideal: 1280 }, height: { ideal: 720 }, ...options },
  })
}

export function stopStream(stream) {
  stream?.getTracks?.().forEach((track) => {
    try {
      track.stop()
    } catch {}
  })
}

export async function recordAudio(seconds = 3, options = {}) {
  const stream = await captureMic(options)
  const audioTracks = stream.getAudioTracks().map((track) => track.label || track.kind)
  if (audioTracks.length === 0) {
    stopStream(stream)
    throw new Error('麦克风流中没有音频轨道')
  }
  if (typeof MediaRecorder === 'undefined') {
    stopStream(stream)
    throw new Error('当前环境不支持 MediaRecorder')
  }
  return new Promise((resolve, reject) => {
    let recorder
    try {
      recorder = new MediaRecorder(stream)
    } catch (error) {
      stopStream(stream)
      return reject(new Error('创建 MediaRecorder 失败: ' + error))
    }
    const chunks = []
    recorder.ondataavailable = (event) => {
      if (event.data?.size) chunks.push(event.data)
    }
    recorder.onerror = (event) => {
      stopStream(stream)
      reject(new Error('录制错误: ' + (event?.error || event)))
    }
    recorder.onstop = () => {
      const sizeBytes = chunks.reduce((total, chunk) => total + chunk.size, 0)
      const mime = recorder.mimeType || 'audio/webm'
      stopStream(stream)
      resolve({
        sizeBytes,
        mime,
        durationSec: seconds,
        audioTracks,
        blob: new Blob(chunks, { type: mime }),
      })
    }
    recorder.start()
    setTimeout(() => {
      if (recorder.state !== 'inactive') recorder.stop()
    }, seconds * 1000)
  })
}
