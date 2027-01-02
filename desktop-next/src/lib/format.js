export const errText = (err) =>
  String(err?.message || err).replace(/^Error invoking remote method '[^']+': (Error: )?/, '')

export const fmtDur = (ms) => {
  if (ms === null || ms === undefined || ms === '' || !Number.isFinite(Number(ms))) return '语音'
  const s = Math.max(0, Math.round(Number(ms) / 1000))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}
