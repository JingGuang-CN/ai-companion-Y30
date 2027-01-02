import React from 'react'

export default function Slot({ target, slots, className }) {
  const nodes = slots?.[target]
  if (!nodes || nodes.length === 0) return null
  return (
    <div className={'ui-slot ' + (className || '')} data-target={target}>
      {nodes.map((node) => (
        <SlotNode key={node.id} node={node} target={target} />
      ))}
    </div>
  )
}

function SlotNode({ node, target }) {
  if (node.type === 'badge') {
    const tone = node.tone === 'accent' ? 'accent' : node.tone === 'warn' ? 'warn' : ''
    return (
      <span className={'badge ' + tone} data-node={node.id}>
        {node.text}
      </span>
    )
  }
  if (node.type === 'button') {
    return (
      <button
        type="button"
        className="btn btn-sm"
        data-node={node.id}
        onClick={() => window.y30.uiAction({ action: node.action, id: node.id, target })}
      >
        {node.text}
      </button>
    )
  }
  if (node.type === 'text') {
    return (
      <span className="slot-text" data-node={node.id}>
        {node.text}
      </span>
    )
  }
  return null
}
