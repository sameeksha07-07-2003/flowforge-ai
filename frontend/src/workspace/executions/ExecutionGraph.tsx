import { CalendarClock, Maximize2, Network, Play } from 'lucide-react'
import { useEffect, useRef, useState } from 'react'
import { drawWire, wireGeometry } from '../builder/wireGeometry'
import { activityIcons } from '../builder/activityIcons'
import { outcomeLabel, stepName, upperOutcome } from '../builder/builderApi'
import { type ActivityStatus, type Details, formatTime } from './executionApi'
import { RunStatusBadge } from './RunStatus'

const triggerX = 18
const triggerY = 22
const cardWidth = 150
const cardMid = 33

export function ExecutionGraph({ data, selected, onSelect }: { data: Details; selected: string | null; onSelect: (stepId: string) => void }) {
  const frame = useRef<HTMLDivElement>(null)
  const canvas = useRef<HTMLCanvasElement>(null)
  const [zoom, setZoom] = useState(() => !window.matchMedia('(max-width: 650px)').matches)
  const [available, setAvailable] = useState(0)
  const graph = data.definition
  const xOffset = 191 - Math.min(0, ...graph.nodes.map(step => step.x))
  const width = Math.max(300, ...graph.nodes.map(step => step.x + xOffset + cardWidth + 40))
  const height = Math.max(250, ...graph.nodes.map(step => step.y + 110))
  const scale = zoom && available ? Math.min(1, available / width) : 1

  useEffect(() => {
    const space = frame.current
    if (!space) return
    const measure = () => setAvailable(space.clientWidth)
    const observer = new ResizeObserver(measure)
    observer.observe(space)
    measure()
    return () => observer.disconnect()
  }, [])

  useEffect(() => {
    const context = canvas.current?.getContext('2d')
    if (!context) return
    context.clearRect(0, 0, width, height)
    const steps = new Map(graph.nodes.map(node => [node.id, node]))
    const results = new Map(data.steps.map(step => [step.stepId, step]))
    const obstacles = [
      { x: triggerX, y: triggerY, width: cardWidth, height: cardMid * 2 },
      ...graph.nodes.map(step => ({ x: step.x + xOffset, y: step.y, width: cardWidth, height: cardMid * 2 })),
    ]
    for (const step of graph.nodes) {
      if (!graph.edges.some(edge => edge.to === step.id)) {
        context.globalAlpha = .65
        drawWire(context, wireGeometry({ x: triggerX + cardWidth, y: triggerY + cardMid },
          { x: step.x + xOffset, y: step.y + cardMid }, obstacles), 'SUCCESS')
      }
    }
    for (const edge of graph.edges) {
      const from = steps.get(edge.from)
      const to = steps.get(edge.to)
      if (!from || !to) continue
      const result = results.get(edge.from)
      const passed = edge.outcome === 'FAILURE' ? result?.status === 'FAILED'
        : result?.status === 'SUCCEEDED' && (edge.outcome === 'SUCCESS' || result.outputPreview === edge.outcome.toLowerCase())
      context.globalAlpha = passed ? 1 : .4
      const offset = upperOutcome(edge.outcome) ? -8 : 8
      drawWire(context, wireGeometry({ x: from.x + xOffset + cardWidth, y: from.y + cardMid + offset },
        { x: to.x + xOffset, y: to.y + cardMid + offset }, obstacles), edge.outcome)
    }
    context.globalAlpha = 1
  }, [graph, data.steps, xOffset, width, height])

  const TriggerIcon = data.run.invocation === 'SCHEDULED' ? CalendarClock : Play
  const triggerStatus: ActivityStatus = data.run.startedAt ? 'SUCCEEDED'
    : data.run.status === 'SKIPPED' || data.run.status === 'CANCELED' ? data.run.status : 'PENDING'
  return <section className="execution-panel execution-graph-panel" aria-label="Execution graph">
    <header className="execution-panel-header"><h2><Network size={18} aria-hidden="true" /> Execution Flow</h2>
      {available > 0 && width > available && <button type="button" className="execution-quiet" onClick={() => setZoom(!zoom)}>
        <Maximize2 size={14} aria-hidden="true" /> {zoom ? 'Actual size' : 'Fit view'}
      </button>}
    </header>
    <div className="execution-graph-viewport" ref={frame} tabIndex={0} role="region" aria-label="Scrollable execution graph">
      <div className="execution-graph-bounds" style={{ width: Math.ceil(width * scale), height: Math.ceil(height * scale) }}>
        <div className="execution-graph-plane" style={{ width, height, transform: `scale(${scale})` }}>
          <canvas ref={canvas} width={width} height={height} aria-hidden="true" />
          <div className={`execution-graph-node ${triggerStatus.toLowerCase()}`} style={{ left: triggerX, top: triggerY, width: cardWidth }}>
            <strong><TriggerIcon size={15} aria-hidden="true" /> {data.run.invocation === 'SCHEDULED' ? 'Scheduled Trigger' : 'Manual Trigger'}</strong>
            <small>{formatTime(data.run.scheduledAt ?? data.run.createdAt)}</small>
          </div>
          {graph.nodes.map(step => {
            const Icon = activityIcons[step.type]
            const result = data.steps.find(item => item.stepId === step.id)
            const status = result?.status ?? (data.run.status === 'SKIPPED' ? 'SKIPPED' : 'PENDING')
            return <button key={step.id} type="button" className={`execution-graph-node ${status.toLowerCase()}`}
              style={{ left: step.x + xOffset, top: step.y, width: cardWidth }} aria-pressed={selected === step.id}
              aria-label={`Select ${stepName(step)} on graph`} title={stepName(step)} onClick={() => onSelect(step.id)}>
              <strong><Icon size={15} aria-hidden="true" /> <span>{stepName(step)}</span></strong>
              <RunStatusBadge status={status} />
            </button>
          })}
        </div>
      </div>
    </div>
    <footer className="execution-graph-legend">{(['SUCCESS', 'FAILURE', 'TRUE', 'FALSE'] as const)
      .filter(outcome => outcome === 'SUCCESS' || graph.edges.some(edge => edge.outcome === outcome))
      .map(outcome => <span key={outcome} className={outcome.toLowerCase()}>● {outcomeLabel[outcome]} path</span>)}
      {!zoom && width > available && <span className="execution-graph-scroll-hint">Swipe to explore</span>}
    </footer>
  </section>
}
