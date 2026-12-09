import type { Outcome } from './builderApi'

export type Point = { x: number; y: number }

const wireColors: Record<Outcome, string> = { SUCCESS: '#16834d', FAILURE: '#c23755', TRUE: '#245eb2', FALSE: '#a15e13' }

export function wireGeometry(from: Point, to: Point) {
  const bend = Math.min(110, Math.max(18, Math.abs(to.x - from.x) / 2))
  const path = new Path2D()
  path.moveTo(from.x, from.y)
  path.bezierCurveTo(from.x + bend, from.y, to.x - bend, to.y, to.x - 2, to.y)

  const arrowhead = new Path2D()
  arrowhead.moveTo(to.x, to.y)
  arrowhead.lineTo(to.x - 8, to.y - 4)
  arrowhead.lineTo(to.x - 8, to.y + 4)
  arrowhead.closePath()
  return { path, arrowhead }
}

type WireGeometry = ReturnType<typeof wireGeometry>

export function drawWire(context: CanvasRenderingContext2D, wire: WireGeometry, outcome: Outcome, preview = false, selected = false) {
  const color = wireColors[outcome]
  context.setLineDash(preview ? [5, 4] : [])
  if (selected) {
    context.strokeStyle = '#dfc9fb'
    context.lineWidth = 9
    context.stroke(wire.path)
  }
  context.strokeStyle = color
  context.fillStyle = color
  context.lineWidth = selected ? 4 : 2
  context.stroke(wire.path)
  context.fill(wire.arrowhead)
}

export function pickWire<T extends WireGeometry>(context: CanvasRenderingContext2D, wires: T[], point: Point, scale: number): T | undefined {
  context.save()
  context.setLineDash([])
  context.lineCap = 'round'
  // Prefer a hit near the visible line before expanding the click area.
  for (const width of [4, 10, 18]) {
    context.lineWidth = width / scale
    for (let index = wires.length - 1; index >= 0; index--) {
      const wire = wires[index]
      if (context.isPointInStroke(wire.path, point.x, point.y) || context.isPointInPath(wire.arrowhead, point.x, point.y)) {
        context.restore()
        return wire
      }
    }
  }
  context.restore()
}
