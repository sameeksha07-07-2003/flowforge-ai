import type { Outcome } from './builderApi'

export type Point = { x: number; y: number }
export type WireObstacle = { x: number; y: number; width: number; height: number }

export const wireColors: Record<Outcome, string> = { SUCCESS: '#16834d', FAILURE: '#c23755', TRUE: '#245eb2', FALSE: '#a15e13' }

/** Route across column gaps, using a free horizontal lane for long or backward connections. */
export function wireGeometry(from: Point, to: Point, obstacles: readonly WireObstacle[] = []) {
  const end = { x: to.x - 2, y: to.y }
  const exit = { x: from.x + 12, y: from.y }
  const entry = { x: to.x - 12, y: to.y }
  const padded = obstacles.map(rect => ({ left: rect.x - 7, right: rect.x + rect.width + 7,
    top: rect.y - 7, bottom: rect.y + rect.height + 7 }))
  const candidates: Point[][] = []
  if (exit.x <= entry.x) {
    const columns = [(exit.x + entry.x) / 2, exit.x, entry.x,
      ...padded.flatMap(rect => [rect.left, rect.right])]
    for (const x of columns.filter(x => x >= exit.x && x <= entry.x)) {
      candidates.push([exit, { x, y: exit.y }, { x, y: entry.y }, entry])
    }
  }
  const lanes = [Math.max(4, Math.min(exit.y, entry.y) - 28), Math.max(exit.y, entry.y) + 28,
    ...padded.flatMap(rect => [Math.max(4, rect.top), rect.bottom])]
  for (const y of lanes) candidates.push([exit, { x: exit.x, y }, { x: entry.x, y }, entry])

  let best: Point[] | undefined
  let bestCost = Infinity
  for (const route of candidates) {
    if (route.some((point, index) => index > 0 && padded.some(rect => crosses(route[index - 1], point, rect)))) continue
    const cost = route.reduce((sum, point, index) => index === 0 ? sum
      : sum + Math.abs(point.x - route[index - 1].x) + Math.abs(point.y - route[index - 1].y), 0)
      + route.length * 5
    if (cost < bestCost) { best = route; bestCost = cost }
  }
  const path = best ? roundedPath([from, ...best, end]) : fallbackPath(from, end)

  const arrowhead = new Path2D()
  arrowhead.moveTo(to.x, to.y)
  arrowhead.lineTo(to.x - 8, to.y - 4)
  arrowhead.lineTo(to.x - 8, to.y + 4)
  arrowhead.closePath()
  return { path, arrowhead }
}

function crosses(from: Point, to: Point, rect: { left: number; right: number; top: number; bottom: number }) {
  if (from.y === to.y) {
    return from.y > rect.top && from.y < rect.bottom
      && Math.min(from.x, to.x) < rect.right && Math.max(from.x, to.x) > rect.left
  }
  return from.x > rect.left && from.x < rect.right
    && Math.min(from.y, to.y) < rect.bottom && Math.max(from.y, to.y) > rect.top
}

function roundedPath(points: Point[]) {
  const corners = points.filter((point, index) => index === 0 || point.x !== points[index - 1].x || point.y !== points[index - 1].y)
  const path = new Path2D()
  path.moveTo(corners[0].x, corners[0].y)
  for (let index = 1; index < corners.length - 1; index++) {
    const previous = corners[index - 1], corner = corners[index], next = corners[index + 1]
    const incoming = Math.hypot(corner.x - previous.x, corner.y - previous.y)
    const outgoing = Math.hypot(next.x - corner.x, next.y - corner.y)
    const radius = Math.min(10, incoming / 2, outgoing / 2)
    path.lineTo(corner.x + (previous.x - corner.x) * radius / incoming,
      corner.y + (previous.y - corner.y) * radius / incoming)
    path.quadraticCurveTo(corner.x, corner.y, corner.x + (next.x - corner.x) * radius / outgoing,
      corner.y + (next.y - corner.y) * radius / outgoing)
  }
  const last = corners[corners.length - 1]
  path.lineTo(last.x, last.y)
  return path
}

function fallbackPath(from: Point, to: Point) {
  const path = new Path2D()
  const bend = Math.min(110, Math.max(18, Math.abs(to.x - from.x) / 2))
  path.moveTo(from.x, from.y)
  path.bezierCurveTo(from.x + bend, from.y, to.x - bend, to.y, to.x, to.y)
  return path
}

type WireGeometry = ReturnType<typeof wireGeometry>

export function drawWire(context: CanvasRenderingContext2D, wire: WireGeometry, outcome: Outcome, preview = false, selected = false) {
  const color = wireColors[outcome]
  context.setLineDash(preview ? [5, 4] : [])
  context.lineCap = 'round'
  context.lineJoin = 'round'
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
