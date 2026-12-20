import { type PointerEvent, useRef } from 'react'
import type { Definition } from './builderApi'
import { type Point, wireColors } from './wireGeometry'

type Props = {
  definition: Definition
  width: number
  height: number
  nodeWidth: number
  nodeHeight: number
  view: { x: number; y: number; width: number; height: number }
  selected: string | null
  onNavigate: (position: Point) => void
}

export function CanvasMinimap({ definition, width, height, nodeWidth, nodeHeight, view, selected, onNavigate }: Props) {
  const drag = useRef<{ pointer: number; offset: Point } | null>(null)
  const steps = new Map(definition.nodes.map(step => [step.id, step]))
  const viewportWidth = Math.min(width, view.width)
  const viewportHeight = Math.min(height, view.height)

  function worldPoint(event: PointerEvent<SVGSVGElement>): Point {
    const matrix = event.currentTarget.getScreenCTM()
    return matrix ? new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse()) : { x: view.x, y: view.y }
  }

  return <svg className="builder-minimap" viewBox={`0 0 ${width} ${height}`} preserveAspectRatio="xMidYMid meet"
    role="button" tabIndex={0} aria-label="Navigate workflow minimap" aria-description="Click, drag, or use arrow keys to move the viewport."
    onPointerDown={event => {
      if (event.button !== 0 || !event.isPrimary) return
      event.preventDefault()
      event.currentTarget.focus({ preventScroll: true })
      event.currentTarget.setPointerCapture(event.pointerId)
      const point = worldPoint(event)
      const inside = point.x >= view.x && point.x <= view.x + viewportWidth
        && point.y >= view.y && point.y <= view.y + viewportHeight
      const offset = inside ? { x: point.x - view.x, y: point.y - view.y }
        : { x: viewportWidth / 2, y: viewportHeight / 2 }
      drag.current = { pointer: event.pointerId, offset }
      if (!inside) onNavigate({ x: point.x - offset.x, y: point.y - offset.y })
    }} onPointerMove={event => {
      const active = drag.current
      if (!active || active.pointer !== event.pointerId) return
      const point = worldPoint(event)
      onNavigate({ x: point.x - active.offset.x, y: point.y - active.offset.y })
    }} onLostPointerCapture={() => { drag.current = null }}
    onPointerCancel={() => { drag.current = null }}
    onKeyDown={event => {
      const directions: Record<string, Point> = {
        ArrowLeft: { x: -viewportWidth / 3, y: 0 }, ArrowRight: { x: viewportWidth / 3, y: 0 },
        ArrowUp: { x: 0, y: -viewportHeight / 3 }, ArrowDown: { x: 0, y: viewportHeight / 3 },
      }
      const delta = directions[event.key]
      if (!delta) return
      event.preventDefault()
      onNavigate({ x: view.x + delta.x, y: view.y + delta.y })
    }}>
    <title>Workflow minimap</title>
    {definition.edges.map(edge => {
      const from = steps.get(edge.from), to = steps.get(edge.to)
      if (!from || !to) return null
      const startX = from.x + nodeWidth, endX = to.x, mid = (startX + endX) / 2
      return <path key={`${edge.from}-${edge.to}-${edge.outcome}`}
        d={`M ${startX} ${from.y + nodeHeight / 2} H ${mid} V ${to.y + nodeHeight / 2} H ${endX}`}
        fill="none" stroke={wireColors[edge.outcome]} opacity=".64" strokeWidth="1" vectorEffect="non-scaling-stroke" />
    })}
    {definition.nodes.map(node => <rect key={node.id} x={node.x} y={node.y} width={nodeWidth} height={nodeHeight}
      rx={10} className={selected === node.id ? 'builder-minimap-node selected' : 'builder-minimap-node'} />)}
    <rect x={Math.max(0, Math.min(view.x, width - viewportWidth))} y={Math.max(0, Math.min(view.y, height - viewportHeight))}
      width={viewportWidth} height={viewportHeight} rx={12} className="builder-minimap-window" vectorEffect="non-scaling-stroke" />
  </svg>
}
