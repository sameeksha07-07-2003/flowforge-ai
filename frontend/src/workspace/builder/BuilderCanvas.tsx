import { type DragEvent, type KeyboardEvent, type PointerEvent, type RefObject, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { GripVertical, Hand, LayoutGrid, Maximize2, Minimize2, Minus, Network, Plus, Scan, Settings2, Trash2 } from 'lucide-react'
import { type ActivityType, type Connection, type Definition, type Edge, type Outcome, type Step, activityLabels, activityTypes, maxCoordinate, outcomeLabel, sameEdge, stepName, stepOutcomes, upperOutcome } from './builderApi'
import { activityIcons } from './activityIcons'
import { drawWire, pickWire, type Point, wireGeometry } from './wireGeometry'
import { CanvasMinimap } from './CanvasMinimap'

const nodeWidth = 184
const nodeMidpoint = 34
const nodeHeight = nodeMidpoint * 2
const workspacePadding = 240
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
  onArrange: () => Promise<void>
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
  onArrange, onAdd, onMove, onSelect, onSelectEdge, onConnectFrom, onConnect, onDelete, onDisconnect }: Props) {
  const plane = useRef<HTMLDivElement>(null)
  const lines = useRef<HTMLCanvasElement>(null)
  const removeConnectionButton = useRef<HTMLButtonElement>(null)
  const drag = useRef<{ id: string; pointer: number; offset: Point }>(null)
  const [viewportSize, setViewportSize] = useState({ width: 0, height: 0 })
  const [scroll, setScroll] = useState<Point>({ x: 0, y: 0 })
  const [extraBounds, setExtraBounds] = useState({ width: 0, height: 0 })
  const [zoom, setZoom] = useState<number>()
  const firstView = useRef(true)
  const zoomCenter = useRef<Point | null>(null)
  const [dragScale, setDragScale] = useState<number>()
  const [panMode, setPanMode] = useState(false)
  const [panning, setPanning] = useState(false)
  const pan = useRef<{ pointer: number; start: Point; scroll: Point } | null>(null)
  const edgeFrame = useRef<number | null>(null)
  const edgePointer = useRef<{ clientX: number; clientY: number } | null>(null)
  const previousSelection = useRef<string | null>(null)
  const wire = useRef<{ connection: Connection; pointer: number; start: Point; moved: boolean }>(null)
  const [draggingWire, setDraggingWire] = useState<Connection | null>(null)
  const [cursor, setCursor] = useState<Point | null>(null)
  const [hoveringWire, setHoveringWire] = useState(false)
  const graphLeft = definition.nodes.length ? Math.max(0, Math.min(...definition.nodes.map(node => node.x - 32))) : 0
  const graphTop = definition.nodes.length ? Math.max(0, Math.min(...definition.nodes.map(node => node.y - 32))) : 0
  const graphWidth = Math.max(288, ...definition.nodes.map(node => node.x + nodeWidth + 40))
  const graphHeight = Math.max(260, ...definition.nodes.map(node => node.y + nodeHeight + 48))
  const fitScale = viewportSize.width && viewportSize.height
    ? Math.max(minZoom, Math.min(1, viewportSize.width / Math.max(288, graphWidth - graphLeft),
      viewportSize.height / Math.max(260, graphHeight - graphTop))) : 1
  const scale = dragScale ?? zoom ?? fitScale
  const activeWire = draggingWire ?? connecting
  const canSelectWire = !disabled && !panMode && !panning && !activeWire && dragScale === undefined
  const source = definition.nodes.find(step => step.id === activeWire?.from)
  const canConnect = !disabled && definition.nodes.length > 1
  const viewWidth = viewportSize.width / scale, viewHeight = viewportSize.height / scale
  const planeWidth = Math.ceil(Math.max(viewWidth, definition.nodes.length ? Math.min(maxCoordinate + nodeWidth + workspacePadding,
    Math.max(graphWidth + workspacePadding, viewWidth + workspacePadding, extraBounds.width)) : viewWidth))
  const planeHeight = Math.ceil(Math.max(viewHeight, definition.nodes.length ? Math.min(maxCoordinate + nodeHeight + workspacePadding,
    Math.max(graphHeight + workspacePadding, viewHeight + workspacePadding, extraBounds.height)) : viewHeight))
  const boundsWidth = Math.ceil(planeWidth * scale), boundsHeight = Math.ceil(planeHeight * scale)
  const lineWidth = Math.min(planeWidth, Math.ceil(Math.max(graphWidth, activeWire && cursor ? cursor.x + 32 : 0)))
  const lineHeight = Math.min(planeHeight, Math.ceil(Math.max(graphHeight, activeWire && cursor ? cursor.y + 32 : 0)))
  const wires = useMemo(() => {
    const steps = new Map(definition.nodes.map(node => [node.id, node]))
    const obstacles = definition.nodes.map(node => ({ x: node.x, y: node.y, width: nodeWidth, height: nodeHeight }))
    return definition.edges.flatMap(edge => {
      const from = steps.get(edge.from)
      const to = steps.get(edge.to)
      if (!from || !to) return []
      const end = { x: to.x, y: to.y + (upperOutcome(edge.outcome) ? 20 : 48) }
      return [{ edge, from, to, ...wireGeometry(outlet(from, edge.outcome), end, obstacles) }]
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
    context.clearRect(0, 0, lineWidth, lineHeight)
    for (const wire of wires) {
      if (wire !== selectedWire) drawWire(context, wire, wire.edge.outcome)
    }
    if (selectedWire) drawWire(context, selectedWire, selectedWire.edge.outcome, false, true)
    if (source && activeWire && cursor) {
      drawWire(context, wireGeometry(outlet(source, activeWire.outcome), cursor), activeWire.outcome, true)
    }
  }, [wires, selectedWire, lineWidth, lineHeight, activeWire, cursor, source])

  useLayoutEffect(() => {
    const element = viewport.current
    if (!element || !viewportSize.width || !viewportSize.height || zoom !== undefined) return
    // On small touch screens start with readable nodes. Fit view remains available for an overview.
    const initialScale = firstView.current && window.matchMedia('(max-width: 650px)').matches
      ? Math.max(.9, fitScale) : fitScale
    firstView.current = false
    setZoom(initialScale)
    element.scrollTo(graphLeft * initialScale, graphTop * initialScale)
  }, [zoom, fitScale, graphLeft, graphTop, viewportSize, viewport])

  useLayoutEffect(() => {
    const element = viewport.current
    if (!element || !viewportSize.width || selected === previousSelection.current) return
    previousSelection.current = selected
    const node = definition.nodes.find(step => step.id === selected)
    if (!node) return
    const margin = 22
    const left = node.x * scale, top = node.y * scale
    const right = (node.x + nodeWidth) * scale, bottom = (node.y + nodeHeight) * scale
    let x = element.scrollLeft, y = element.scrollTop
    if (left < x + margin) x = left - margin
    else if (right > x + element.clientWidth - margin) x = right - element.clientWidth + margin
    if (top < y + margin) y = top - margin
    else if (bottom > y + element.clientHeight - margin) y = bottom - element.clientHeight + margin
    element.scrollTo(x, y)
  }, [definition.nodes, selected, scale, viewport, viewportSize.width])

  useEffect(() => () => {
    if (edgeFrame.current !== null) cancelAnimationFrame(edgeFrame.current)
  }, [])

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
    zoomCenter.current = null
    setExtraBounds({ width: 0, height: 0 })
    setZoom(undefined)
  }

  function trackScroll() {
    const element = viewport.current
    if (!element) return
    setScroll({ x: element.scrollLeft, y: element.scrollTop })
    const nearRight = element.scrollWidth - element.clientWidth - element.scrollLeft < 64
    const nearBottom = element.scrollHeight - element.clientHeight - element.scrollTop < 64
    if (definition.nodes.length && (nearRight || nearBottom)) {
      setExtraBounds(current => {
        const width = nearRight ? Math.max(current.width, Math.min(maxCoordinate + nodeWidth + workspacePadding, planeWidth + 500)) : current.width
        const height = nearBottom ? Math.max(current.height, Math.min(maxCoordinate + nodeHeight + workspacePadding, planeHeight + 500)) : current.height
        return width === current.width && height === current.height ? current : { width, height }
      })
    }
  }

  function navigate(position: Point) {
    viewport.current?.scrollTo(position.x * scale, position.y * scale)
  }

  function startPan(event: PointerEvent<HTMLDivElement>) {
    if ((!panMode || event.button !== 0) && event.button !== 1) return
    if (drag.current || wire.current || !event.isPrimary) return
    event.preventDefault()
    event.stopPropagation()
    const element = event.currentTarget
    element.setPointerCapture(event.pointerId)
    pan.current = { pointer: event.pointerId, start: { x: event.clientX, y: event.clientY },
      scroll: { x: element.scrollLeft, y: element.scrollTop } }
    setPanning(true)
  }

  function movePan(event: PointerEvent<HTMLDivElement>) {
    const current = pan.current
    if (current?.pointer === event.pointerId) {
      event.preventDefault()
      event.currentTarget.scrollTo(current.scroll.x + current.start.x - event.clientX,
        current.scroll.y + current.start.y - event.clientY)
    } else if (connecting && !wire.current) setCursor(canvasPoint(event))
  }

  function endPan() {
    pan.current = null
    setPanning(false)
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
    const point = canvasPoint(event)
    if (!point) return
    event.currentTarget.setPointerCapture(event.pointerId)
    drag.current = { id: step.id, pointer: event.pointerId, offset: { x: point.x - step.x, y: point.y - step.y } }
    setDragScale(scale)
  }

  function move(event: PointerEvent<HTMLButtonElement>) {
    const current = drag.current
    if (!current || current.pointer !== event.pointerId || disabled) return
    updateGesture(event)
    startEdgeScroll(event)
  }

  function updateGesture(event: { clientX: number; clientY: number }) {
    const point = canvasPoint(event)
    if (!point) return
    const current = drag.current
    if (current) onMove(current.id, clamp(point.x - current.offset.x), clamp(point.y - current.offset.y))
    else if (wire.current?.moved) setCursor(point)
  }

  function stopEdgeScroll() {
    if (edgeFrame.current !== null) cancelAnimationFrame(edgeFrame.current)
    edgeFrame.current = null
    edgePointer.current = null
  }

  function startEdgeScroll(event: { clientX: number; clientY: number }) {
    edgePointer.current = { clientX: event.clientX, clientY: event.clientY }
    if (edgeFrame.current !== null) return
    function tick() {
      const element = viewport.current, pointer = edgePointer.current
      edgeFrame.current = null
      if (!element || !pointer || (!drag.current && !wire.current?.moved)) return
      const delta = edgeVelocity(pointer, element.getBoundingClientRect())
      if (delta.x || delta.y) {
        const left = element.scrollLeft, top = element.scrollTop
        element.scrollBy(delta.x, delta.y)
        if (element.scrollLeft !== left || element.scrollTop !== top) updateGesture(pointer)
      }
      edgeFrame.current = requestAnimationFrame(tick)
    }
    edgeFrame.current = requestAnimationFrame(tick)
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
    if (current.moved) {
      setCursor(canvasPoint(event))
      startEdgeScroll(event)
    }
  }

  function finishWire(event: PointerEvent<HTMLButtonElement>, step: Step) {
    const current = wire.current
    if (!current || current.pointer !== event.pointerId) return
    wire.current = null
    stopEdgeScroll()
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
    stopEdgeScroll()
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
        <button className="builder-icon-button builder-canvas-action" type="button"
          disabled={disabled || !definition.nodes.length || dragScale !== undefined || !!draggingWire || panning}
          onClick={() => void onArrange().then(fitCanvas)} title="Arrange steps by their dependencies">
          <LayoutGrid size={15} aria-hidden="true" /> Auto Arrange
        </button>
        <button className="builder-icon-button builder-canvas-action" type="button" aria-pressed={panMode}
          disabled={dragScale !== undefined || !!draggingWire || panning} onClick={() => setPanMode(current => !current)}
          title="Drag to pan the canvas (middle mouse also pans)">
          <Hand size={15} aria-hidden="true" /> Pan
        </button>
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
    <div className="builder-canvas-surface">
    <div className="builder-canvas-viewport" ref={viewport} data-pan-mode={panMode} data-panning={panning}
      onScroll={trackScroll} onPointerDownCapture={startPan} onPointerMove={movePan}
      onLostPointerCapture={event => { if (pan.current?.pointer === event.pointerId) endPan() }}
      onPointerCancel={event => { if (pan.current?.pointer === event.pointerId) endPan() }} onDragOver={event => {
      if (!disabled && event.dataTransfer.types.includes(stepDragType)) {
        event.preventDefault()
        event.dataTransfer.dropEffect = 'copy'
        const element = event.currentTarget
        const delta = edgeVelocity(event, element.getBoundingClientRect())
        if (delta.x || delta.y) element.scrollBy(delta.x, delta.y)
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
          <canvas ref={lines} width={lineWidth} height={lineHeight} aria-hidden="true" />
          {!definition.nodes.length && <div className="builder-canvas-empty" style={{ width: viewWidth || undefined, height: viewHeight || undefined }}>
            <span><Network size={27} aria-hidden="true" /></span>
            <strong>Build your workflow</strong>
            <p>{expanded ? 'Restore the builder layout to add an activity.' : 'Add an activity from the Activities panel.'}</p>
          </div>}
          {definition.nodes.map(step => <div key={step.id} className="builder-node" data-step-id={step.id} data-selected={selected === step.id}
            data-connect-target={!!source && activeWire?.from !== step.id} data-invalid={invalid.has(step.id)}
            style={{ left: step.x, top: step.y, width: nodeWidth }}>
            <button type="button" className="builder-node-move" aria-label={`Move ${stepName(step)}`} title="Drag or use arrow keys to move"
              disabled={disabled} onPointerDown={event => startMove(event, step)} onPointerMove={move}
              onLostPointerCapture={() => { drag.current = null; stopEdgeScroll(); setDragScale(undefined) }} onKeyDown={event => keyMove(event, step)}>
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
    {!!definition.nodes.length && viewportSize.width > 0 && <CanvasMinimap definition={definition} width={planeWidth} height={planeHeight}
      nodeWidth={nodeWidth} nodeHeight={nodeHeight} selected={selected}
      view={{ x: scroll.x / scale, y: scroll.y / scale, width: viewWidth, height: viewHeight }} onNavigate={navigate} />}
    </div>
    {definition.nodes.length > 0 && <footer className="builder-canvas-footer" aria-label="Canvas zoom">
      <div className="builder-zoom-controls">
        <button className="builder-icon-button" type="button" aria-label="Zoom out" title="Zoom out"
          disabled={dragScale !== undefined || !!draggingWire || panning || scale <= minZoom} onClick={() => changeZoom(-.1)}><Minus size={16} aria-hidden="true" /></button>
        <output aria-label="Canvas zoom level">{Math.round(scale * 100)}%</output>
        <button className="builder-icon-button" type="button" aria-label="Zoom in" title="Zoom in"
          disabled={dragScale !== undefined || !!draggingWire || panning || scale >= maxZoom} onClick={() => changeZoom(.1)}><Plus size={16} aria-hidden="true" /></button>
      </div>
      <button className="builder-icon-button builder-fit-button" type="button" onClick={fitCanvas}
        disabled={dragScale !== undefined || !!draggingWire || panning} title="Fit steps to the canvas"><Scan size={16} aria-hidden="true" /> Fit view</button>
      {selected && !expanded && <button className="builder-icon-button builder-configure-button" type="button"
        onClick={() => document.getElementById('builder-step-configuration')?.scrollIntoView({ block: 'start' })}
        aria-controls="builder-step-configuration"><Settings2 size={16} aria-hidden="true" /> Configure</button>}
    </footer>}
  </section>
}

function outlet(step: Step, outcome: Outcome): Point {
  return { x: step.x + nodeWidth, y: step.y + (upperOutcome(outcome) ? 20 : 48) }
}

function clamp(value: number) {
  return Math.min(maxCoordinate, Math.max(0, Math.round(value)))
}

function edgeVelocity(pointer: { clientX: number; clientY: number }, bounds: DOMRect): Point {
  function velocity(value: number, start: number, end: number) {
    if (value < start + 42) return -Math.min(18, (start + 42 - value) / 3)
    if (value > end - 42) return Math.min(18, (value - end + 42) / 3)
    return 0
  }
  return { x: velocity(pointer.clientX, bounds.left, bounds.right), y: velocity(pointer.clientY, bounds.top, bounds.bottom) }
}
