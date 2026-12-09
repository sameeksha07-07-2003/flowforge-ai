import { type DragEvent, type KeyboardEvent, type PointerEvent, type RefObject, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { GripVertical, Maximize2, Minimize2, Minus, Network, Plus, Scan, Trash2 } from 'lucide-react'
import { type ActivityType, type Connection, type Definition, type Edge, type Outcome, type Step, activityLabels, activityTypes, maxCoordinate, outcomeLabel, sameEdge, stepName, stepOutcomes, upperOutcome } from './builderApi'
import { activityIcons } from './activityIcons'
import { drawWire, pickWire, type Point, wireGeometry } from './wireGeometry'

const nodeWidth = 184
const nodeMidpoint = 34
const minZoom = .35
const maxZoom = 1.5
const stepDragType = 'application/x-flowforge-step'

export function dragActivity(event: DragEvent<HTMLButtonElement>, type: ActivityType) {
  event.dataTransfer.effectAllowed = 'copy'
  event.dataTransfer.setData(stepDragType, type)
}

type Props = {
  definition: Definition
  selected: string | null
  selectedEdge: Edge | null
  connecting: Connection | null
  invalid: Set<string>
  disabled: boolean
  viewport: RefObject<HTMLDivElement | null>
  expanded: boolean
  onToggleExpanded: () => void
  onAdd: (type: ActivityType, position: Point) => void
  onMove: (id: string, x: number, y: number) => void
  onSelect: (id: string) => void
  onSelectEdge: (edge: Edge | null) => void
  onConnectFrom: (connection: Connection | null) => void
  onConnect: (from: string, to: string, outcome: Outcome) => void
  onDelete: (id: string) => void
  onDisconnect: (edge: Edge) => void
}

export function BuilderCanvas({ definition, selected, selectedEdge, connecting, invalid, disabled, viewport, expanded, onToggleExpanded,
  onAdd, onMove, onSelect, onSelectEdge, onConnectFrom, onConnect, onDelete, onDisconnect }: Props) {
  const plane = useRef<HTMLDivElement>(null)
  const lines = useRef<HTMLCanvasElement>(null)
  const removeConnectionButton = useRef<HTMLButtonElement>(null)
  const drag = useRef<{ id: string; pointer: number; startX: number; startY: number; x: number; y: number }>(null)
  const [viewportSize, setViewportSize] = useState({ width: 0, height: 0 })
  const [zoom, setZoom] = useState<number>()
  const zoomCenter = useRef<Point | null>(null)
  const [dragScale, setDragScale] = useState<number>()
  const wire = useRef<{ connection: Connection; pointer: number; start: Point; moved: boolean }>(null)
  const [draggingWire, setDraggingWire] = useState<Connection | null>(null)
  const [cursor, setCursor] = useState<Point | null>(null)
  const [hoveringWire, setHoveringWire] = useState(false)
  const graphWidth = Math.max(288, ...definition.nodes.map(node => node.x + nodeWidth + 25))
  const graphHeight = Math.max(260, ...definition.nodes.map(node => node.y + 110))
  const fitScale = viewportSize.width && viewportSize.height
    ? Math.max(minZoom, Math.min(1, viewportSize.width / graphWidth, viewportSize.height / graphHeight)) : 1
  const scale = dragScale ?? zoom ?? fitScale
  const activeWire = draggingWire ?? connecting
  const canSelectWire = !disabled && !activeWire && dragScale === undefined
  const source = definition.nodes.find(step => step.id === activeWire?.from)
  const canConnect = !disabled && definition.nodes.length > 1
  const boundsWidth = Math.max(viewportSize.width, Math.ceil(graphWidth * scale))
  const boundsHeight = Math.max(viewportSize.height, Math.ceil(graphHeight * scale))
  const planeWidth = Math.ceil(boundsWidth / scale)
  const planeHeight = Math.ceil(boundsHeight / scale)
  const wires = useMemo(() => {
    const steps = new Map(definition.nodes.map(node => [node.id, node]))
    return definition.edges.flatMap(edge => {
      const from = steps.get(edge.from)
      const to = steps.get(edge.to)
      if (!from || !to) return []
      const end = { x: to.x, y: to.y + nodeMidpoint + (upperOutcome(edge.outcome) ? -8 : 8) }
      return [{ edge, from, to, ...wireGeometry(outlet(from, edge.outcome), end) }]
    })
  }, [definition.edges, definition.nodes])
  const selectedWire = selectedEdge && wires.find(wire => sameEdge(wire.edge, selectedEdge))

  useEffect(() => {
    const element = viewport.current
    if (!element) return
    const observe = () => setViewportSize(current => current.width === element.clientWidth && current.height === element.clientHeight
      ? current : { width: element.clientWidth, height: element.clientHeight })
    const resize = new ResizeObserver(observe)
    resize.observe(element)
    observe()
    return () => resize.disconnect()
  }, [viewport])

  useEffect(() => {
    const context = lines.current?.getContext('2d')
    if (!context) return
    context.clearRect(0, 0, planeWidth, planeHeight)
    for (const wire of wires) {
      if (wire !== selectedWire) drawWire(context, wire, wire.edge.outcome)
    }
    if (selectedWire) drawWire(context, selectedWire, selectedWire.edge.outcome, false, true)
    if (source && activeWire && cursor) {
      drawWire(context, wireGeometry(outlet(source, activeWire.outcome), cursor), activeWire.outcome, true)
    }
  }, [wires, selectedWire, planeWidth, planeHeight, activeWire, cursor, source])

  useLayoutEffect(() => {
    const element = viewport.current
    const center = zoomCenter.current
    if (!element || !center) return
    element.scrollTo(center.x * scale - element.clientWidth / 2, center.y * scale - element.clientHeight / 2)
    zoomCenter.current = null
  }, [scale, viewport])

  function changeZoom(amount: number) {
    const element = viewport.current
    const next = Math.max(minZoom, Math.min(maxZoom, Math.round((scale + amount) * 100) / 100))
    if (!element || next === scale) return
    zoomCenter.current = { x: (element.scrollLeft + element.clientWidth / 2) / scale,
      y: (element.scrollTop + element.clientHeight / 2) / scale }
    setZoom(next)
  }

  function fitCanvas() {
    setZoom(undefined)
    viewport.current?.scrollTo(0, 0)
  }

  function drop(event: DragEvent<HTMLDivElement>) {
    const type = event.dataTransfer.getData(stepDragType) as ActivityType
    if (disabled || !activityTypes.includes(type)) return
    event.preventDefault()
    const area = plane.current?.getBoundingClientRect()
    if (area) onAdd(type, { x: clamp((event.clientX - area.left) / scale - nodeWidth / 2),
      y: clamp((event.clientY - area.top) / scale - nodeMidpoint) })
  }

  function startMove(event: PointerEvent<HTMLButtonElement>, step: Step) {
    if (disabled || event.button !== 0) return
    event.currentTarget.setPointerCapture(event.pointerId)
    drag.current = { id: step.id, pointer: event.pointerId, startX: event.clientX, startY: event.clientY, x: step.x, y: step.y }
    setDragScale(scale)
  }

  function move(event: PointerEvent<HTMLButtonElement>) {
    const current = drag.current
    if (!current || current.pointer !== event.pointerId || disabled) return
    onMove(current.id, clamp(current.x + (event.clientX - current.startX) / scale), clamp(current.y + (event.clientY - current.startY) / scale))
  }

  function keyMove(event: KeyboardEvent<HTMLButtonElement>, step: Step) {
    const arrows: Record<string, [number, number]> = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }
    const direction = arrows[event.key]
    if (!direction || disabled) return
    event.preventDefault()
    onMove(step.id, clamp(step.x + direction[0] * 16), clamp(step.y + direction[1] * 16))
  }

  function canvasPoint(event: { clientX: number; clientY: number }): Point | null {
    const area = plane.current?.getBoundingClientRect()
    return area ? { x: (event.clientX - area.left) / scale, y: (event.clientY - area.top) / scale } : null
  }

  function wireAt(event: { clientX: number; clientY: number }) {
    const point = canvasPoint(event)
    const context = lines.current?.getContext('2d')
    return point && context ? pickWire(context, wires, point, scale) : undefined
  }

  function removeSelectedConnection() {
    if (!selectedWire || !canSelectWire) return
    plane.current?.focus({ preventScroll: true })
    onDisconnect(selectedWire.edge)
  }

  function chooseConnection(connection: Connection, step: Step) {
    const same = connecting?.from === connection.from && connecting.outcome === connection.outcome
    const start = outlet(step, connection.outcome)
    onConnectFrom(same ? null : connection)
    setCursor(same ? null : { x: start.x + 40, y: start.y })
  }

  function startWire(event: PointerEvent<HTMLButtonElement>, connection: Connection) {
    if (!canConnect || event.button !== 0 || !event.isPrimary) return
    event.currentTarget.setPointerCapture(event.pointerId)
    wire.current = { connection, pointer: event.pointerId, start: { x: event.clientX, y: event.clientY }, moved: false }
  }

  function moveWire(event: PointerEvent<HTMLButtonElement>) {
    const current = wire.current
    if (!current || current.pointer !== event.pointerId) return
    if (!current.moved && Math.hypot(event.clientX - current.start.x, event.clientY - current.start.y) >= 4) {
      current.moved = true
      setDraggingWire(current.connection)
    }
    if (current.moved) setCursor(canvasPoint(event))
  }

  function finishWire(event: PointerEvent<HTMLButtonElement>, step: Step) {
    const current = wire.current
    if (!current || current.pointer !== event.pointerId) return
    wire.current = null
    setDraggingWire(null)
    if (!current.moved) {
      chooseConnection(current.connection, step)
      return
    }
    setCursor(null)
    onConnectFrom(null)
    const target = document.elementFromPoint(event.clientX, event.clientY)?.closest<HTMLElement>('[data-step-id]')
    if (target?.dataset.stepId && plane.current?.contains(target)) {
      onConnect(current.connection.from, target.dataset.stepId, current.connection.outcome)
    }
  }

  function cancelWire() {
    wire.current = null
    setDraggingWire(null)
    setCursor(null)
    onConnectFrom(null)
  }

  return <section className="builder-card builder-canvas" aria-label="Workflow canvas" onKeyDown={event => {
    if (event.key === 'Escape' && activeWire) { cancelWire(); return }
    if (event.key === 'Escape' && selectedWire) {
      plane.current?.focus({ preventScroll: true })
      onSelectEdge(null)
      return
    }
    if (event.key !== 'Delete' || event.repeat || disabled || activeWire) return
    if (selectedWire && (event.target === plane.current || event.target === removeConnectionButton.current)) {
      event.preventDefault()
      removeSelectedConnection()
    } else if (selected && event.target instanceof HTMLElement && event.target.closest('.builder-node[data-selected="true"]')) {
      event.preventDefault()
      onDelete(selected)
    }
  }}>
    <header className="builder-card-header">
      <h3><Network size={18} aria-hidden="true" /> Canvas</h3>
      <div className="builder-canvas-tools">
        <span>{definition.nodes.length} {definition.nodes.length === 1 ? 'step' : 'steps'} · {definition.edges.length} {definition.edges.length === 1 ? 'connection' : 'connections'}</span>
        {(expanded || definition.nodes.length > 0) && <button className="builder-icon-button" type="button" disabled={dragScale !== undefined} onClick={onToggleExpanded}
          aria-label={expanded ? 'Restore builder layout' : 'Expand canvas'} title={expanded ? 'Restore builder layout' : 'Expand canvas'}>
          {expanded ? <Minimize2 size={17} aria-hidden="true" /> : <Maximize2 size={17} aria-hidden="true" />}
        </button>}
      </div>
    </header>
    {source && activeWire && <div className="builder-connect-notice" role="status">
      Connect <strong>{stepName(source)} · {outcomeLabel[activeWire.outcome]}</strong> to the next step.
      <button type="button" onClick={cancelWire}>Cancel</button>
    </div>}
    {selectedWire && !activeWire && <div className="builder-connect-notice builder-selected-connection">
      <span role="status">{stepName(selectedWire.from)} <strong>{outcomeLabel[selectedWire.edge.outcome]} →</strong> {stepName(selectedWire.to)}</span>
      <button className="builder-icon-button builder-remove-connection" ref={removeConnectionButton} type="button" aria-keyshortcuts="Delete"
        disabled={!canSelectWire} onClick={removeSelectedConnection}><Trash2 size={16} aria-hidden="true" /> Remove connection</button>
    </div>}
    <div className="builder-canvas-viewport" ref={viewport} onPointerMove={event => {
      if (connecting && !wire.current) setCursor(canvasPoint(event))
    }} onDragOver={event => {
      if (!disabled && event.dataTransfer.types.includes(stepDragType)) {
        event.preventDefault()
        event.dataTransfer.dropEffect = 'copy'
      }
    }} onDrop={drop}>
      <div className="builder-canvas-bounds" style={{ width: boundsWidth, height: boundsHeight }}>
        <div className="builder-canvas-plane" ref={plane} tabIndex={-1} data-hovering-wire={canSelectWire && hoveringWire}
          style={{ width: planeWidth, height: planeHeight, transform: `scale(${scale})` }} onPointerMove={event => {
            setHoveringWire(canSelectWire && event.target === event.currentTarget && !!wireAt(event))
          }} onPointerLeave={() => setHoveringWire(false)} onClick={event => {
            if (!canSelectWire || event.target !== event.currentTarget) return
            const clickedWire = wireAt(event)
            onSelectEdge(clickedWire?.edge ?? null)
            if (clickedWire) plane.current?.focus({ preventScroll: true })
          }}>
          <canvas ref={lines} width={planeWidth} height={planeHeight} aria-hidden="true" />
          {!definition.nodes.length && <div className="builder-canvas-empty">
            <span><Network size={27} aria-hidden="true" /></span>
            <strong>Build your workflow</strong>
            <p>{expanded ? 'Restore the builder layout to add an activity.' : 'Add an activity from the Activities panel.'}</p>
          </div>}
          {definition.nodes.map(step => <div key={step.id} className="builder-node" data-step-id={step.id} data-selected={selected === step.id}
            data-connect-target={!!source && activeWire?.from !== step.id} data-invalid={invalid.has(step.id)}
            style={{ left: step.x, top: step.y, width: nodeWidth }}>
            <button type="button" className="builder-node-move" aria-label={`Move ${stepName(step)}`} title="Drag or use arrow keys to move"
              disabled={disabled} onPointerDown={event => startMove(event, step)} onPointerMove={move}
              onLostPointerCapture={() => { drag.current = null; setDragScale(undefined) }} onKeyDown={event => keyMove(event, step)}>
              <GripVertical size={16} aria-hidden="true" />
            </button>
            <button type="button" className="builder-node-select" aria-label={`Select ${stepName(step)}`} title={stepName(step)} aria-pressed={selected === step.id}
              disabled={disabled} onClick={() => onSelect(step.id)}>
              {(() => { const Icon = activityIcons[step.type]; return <Icon size={17} aria-hidden="true" /> })()}
              <span><strong>{stepName(step)}</strong><small>{step.type === 'API_CALL' ? step.config.method || 'API Call' : activityLabels[step.type]}</small></span>
            </button>
            <div className="builder-node-outcomes">
              {stepOutcomes(step.type).map(outcome => {
                const connection = { from: step.id, outcome }
                return <button key={outcome} type="button" className={`builder-node-outcome ${outcome.toLowerCase()}`}
                  aria-label={`Connect ${outcomeLabel[outcome]} from ${stepName(step)}`}
                  title={canConnect ? `Drag or select the ${outcomeLabel[outcome]} arrow` : 'Add a second step to connect'}
                  aria-pressed={activeWire?.from === step.id && activeWire.outcome === outcome} disabled={!canConnect}
                  onPointerDown={event => startWire(event, connection)} onPointerMove={moveWire}
                  onPointerUp={event => finishWire(event, step)} onLostPointerCapture={() => { if (wire.current) cancelWire() }}
                  onClick={event => { if (event.detail === 0) chooseConnection(connection, step) }}>
                  {outcomeLabel[outcome]} <span aria-hidden="true">→</span>
                </button>
              })}
            </div>
            {selected === step.id && <button type="button" className="builder-node-delete" aria-label={`Delete step ${stepName(step)}`}
              title={`Delete ${stepName(step)} (Delete key)`} disabled={disabled} onClick={() => onDelete(step.id)}>
              <Trash2 size={15} aria-hidden="true" />
            </button>}
          </div>)}
        </div>
      </div>
    </div>
    {definition.nodes.length > 0 && <footer className="builder-canvas-footer" aria-label="Canvas zoom">
      <div className="builder-zoom-controls">
        <button className="builder-icon-button" type="button" aria-label="Zoom out" title="Zoom out"
          disabled={dragScale !== undefined || scale <= minZoom} onClick={() => changeZoom(-.1)}><Minus size={16} aria-hidden="true" /></button>
        <output aria-label="Canvas zoom level">{Math.round(scale * 100)}%</output>
        <button className="builder-icon-button" type="button" aria-label="Zoom in" title="Zoom in"
          disabled={dragScale !== undefined || scale >= maxZoom} onClick={() => changeZoom(.1)}><Plus size={16} aria-hidden="true" /></button>
      </div>
      <button className="builder-icon-button builder-fit-button" type="button" onClick={fitCanvas}
        disabled={dragScale !== undefined} title="Fit steps to the canvas"><Scan size={16} aria-hidden="true" /> Fit view</button>
    </footer>}
  </section>
}

function outlet(step: Step, outcome: Outcome): Point {
  return { x: step.x + nodeWidth, y: step.y + (upperOutcome(outcome) ? 20 : 48) }
}

function clamp(value: number) {
  return Math.min(maxCoordinate, Math.max(0, Math.round(value)))
}
