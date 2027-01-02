import React, { lazy, Suspense } from 'react'
import { ICONS } from '../components/Icons.jsx'
import Slot from '../components/Slot.jsx'
const Markdown = lazy(() => import('../Markdown.jsx'))
import { fmtDur } from '../lib/format.js'

export default function ChatPage({ messages, busy, error, input, setInput, onSend, scroller, slots, llmMode, running, total, onSpeak, onPlayAudio, onStopAudio, playingFile }) {
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>对话</h2>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (llmMode === 'deepseek' ? 'on' : '')}>
            {llmMode === 'deepseek' ? 'DeepSeek 在线' : llmMode === 'mock' ? '离线演示 LLM' : 'LLM 未接入'}
          </span>
          <span className="badge">
            {running} / {total} 插件运行中
          </span>
        </div>
      </div>

      <div className="chat-body">
        <div className="messages" ref={scroller}>
          {messages.length === 0 && !busy && (
            <div className="empty-state">
              <div className="icon">{ICONS.chat}</div>
              <div className="text">聊一句试试</div>
              <div className="empty-hint">试试「帮我执行 node --version」或「说句语音」</div>
            </div>
          )}
          {messages.map((m, i) => (
            <Message
              key={m.at + '-' + i}
              msg={m}
              onSpeak={onSpeak}
              onPlayAudio={onPlayAudio}
              onStopAudio={onStopAudio}
              playingFile={playingFile}
            />
          ))}
          {busy && (
            <div className="msg-row assistant">
              <div className="bubble thinking">
                <span />
                <span />
                <span />
              </div>
            </div>
          )}
          {error && <div className="alert">{error}</div>}
        </div>

        <form className="composer" onSubmit={onSend}>
          <input
            value={input}
            onChange={(e) => setInput(e.target.value)}
            placeholder="说点什么…"
            disabled={busy}
            autoFocus
          />
          <Slot target="chat.composer.actions" slots={slots} className="composer-slot" />
          <button type="submit" className="btn btn-primary composer-send" disabled={busy || !input.trim()}>
            发送
          </button>
        </form>
      </div>
    </section>
  )
}

const Message = React.memo(function Message({ msg, onSpeak, onPlayAudio, onStopAudio, playingFile }) {
  const mine = msg.role === 'user'
  const voice = msg.voice
  return (
    <div className={'msg-row ' + (mine ? 'user' : 'assistant')}>
      <div className="msg-wrap">
        {msg.steps?.length > 0 && (
          <div className="steps">
            {msg.steps.map((s, i) => (
              <div className="step" key={i}>
                <span className="step-tag">工具</span>
                <span className="step-name">{s.tool}</span>
                <span className="step-args">{s.args?.cmd ?? JSON.stringify(s.args ?? {})}</span>
              </div>
            ))}
          </div>
        )}
        {msg.content ? (
          <div className="bubble">
            <Suspense fallback={<div className="md">{msg.content}</div>}>
              <Markdown content={msg.content} />
            </Suspense>
            {!mine && onSpeak && (
              <div className="bubble-actions">
                <button
                  type="button"
                  className="read-btn"
                  data-read-btn
                  onClick={() => onSpeak(msg.content)}
                  title="合成并朗读这条回复"
                  aria-label="朗读这条回复"
                >
                  {ICONS.volume}
                  <span>朗读</span>
                </button>
              </div>
            )}
          </div>
        ) : null}
        {voice?.audio && <VoiceBubble voice={voice} playing={playingFile === voice.audio} onPlay={onPlayAudio} onStop={onStopAudio} />}
      </div>
    </div>
  )
})

function VoiceBubble({ voice, playing, onPlay, onStop }) {
  const meta = [voice.container ? String(voice.container).toUpperCase() : '', voice.sampleRate ? `${voice.sampleRate}Hz` : ''].filter(Boolean).join(' · ')
  return (
    <div className={'voice-bubble' + (playing ? ' playing' : '')} data-voice-bubble data-audio={voice.audio}>
      <button
        type="button"
        className="voice-play"
        data-voice-play
        onClick={() => (playing ? onStop?.() : onPlay?.(voice.audio))}
        title={playing ? '停止播放' : '播放语音'}
        aria-label={playing ? '停止播放' : '播放语音'}
      >
        {playing ? ICONS.stop : ICONS.play}
      </button>
      <div className="voice-main">
        <div className="voice-bars" aria-hidden="true">
          {[0, 1, 2, 3, 4, 5, 6].map((i) => (
            <span key={i} style={{ animationDelay: `${i * 0.09}s` }} />
          ))}
        </div>
        <div className="voice-meta">
          <span className="voice-dur">{fmtDur(voice.durationMs)}</span>
          {meta && <span className="voice-tech">{meta}</span>}
          {voice.engine && <span className="voice-engine">{voice.engine}</span>}
          {voice.cached && <span className="badge">缓存</span>}
        </div>
        {voice.spoken && <div className="voice-text">{voice.spoken}</div>}
      </div>
    </div>
  )
}
