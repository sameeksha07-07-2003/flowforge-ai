import { useRef, useState } from 'react'
import { CalendarClock, Play, X } from 'lucide-react'
import { manualTrigger, type Trigger, weekdays } from './builderApi'

const localTimeZone = new Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
const supportedZones = typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('timeZone') : []
const zones = Array.from(new Set(['UTC', 'Asia/Kolkata', localTimeZone, ...supportedZones])).sort()

type Props = { trigger: Trigger; disabled: boolean; onChange: (trigger: Trigger) => void }

const defaultSchedule: Trigger = { mode: 'SCHEDULED', frequency: 'DAILY', time: '', timeZone: localTimeZone, weekday: 'MONDAY' }

export function TriggerSettings({ trigger, disabled, onChange }: Props) {
  const dialog = useRef<HTMLDialogElement>(null)
  const button = useRef<HTMLButtonElement>(null)
  const [mode, setMode] = useState(trigger.mode)
  const [schedule, setSchedule] = useState(trigger.mode === 'SCHEDULED' ? trigger : defaultSchedule)

  function open() {
    const bounds = button.current?.getBoundingClientRect()
    if (!bounds || !dialog.current) return
    setMode(trigger.mode)
    setSchedule(trigger.mode === 'SCHEDULED' ? trigger : defaultSchedule)
    dialog.current.style.setProperty('--trigger-top', `${bounds.bottom + 8}px`)
    dialog.current.style.setProperty('--trigger-left', `${bounds.left}px`)
    dialog.current.showModal()
  }

  return <>
    <button ref={button} className="workspace-button workspace-secondary builder-trigger-button" type="button" aria-haspopup="dialog"
      disabled={disabled} onClick={open}><CalendarClock size={17} aria-hidden="true" /> Trigger Settings</button>
    <dialog ref={dialog} className="builder-trigger" aria-labelledby="builder-trigger-title" onClose={() => button.current?.focus()}
      onClick={event => { if (event.target === event.currentTarget) dialog.current?.close() }}>
      <header className="builder-card-header">
        <h3 id="builder-trigger-title"><CalendarClock size={17} aria-hidden="true" /> Trigger Settings</h3>
        <button className="builder-icon-button" type="button" aria-label="Close trigger settings" onClick={() => dialog.current?.close()}>
          <X size={17} aria-hidden="true" />
        </button>
      </header>
      <form onSubmit={event => {
        event.preventDefault()
        const next = mode === 'SCHEDULED' ? schedule : manualTrigger
        if (next.mode !== trigger.mode || mode === 'SCHEDULED' && schedule !== trigger) onChange(next)
        dialog.current?.close()
      }}>
        <fieldset className="builder-trigger-modes">
          <legend>Start workflow</legend>
          <label>
            <input type="radio" name="builder-trigger-mode" checked={mode === 'MANUAL'} onChange={() => setMode('MANUAL')} />
            <span><Play size={15} aria-hidden="true" /> Manual</span>
          </label>
          <label>
            <input type="radio" name="builder-trigger-mode" checked={mode === 'SCHEDULED'} onChange={() => setMode('SCHEDULED')} />
            <span><CalendarClock size={15} aria-hidden="true" /> Scheduled</span>
          </label>
        </fieldset>
        {mode === 'SCHEDULED' && <div className="builder-trigger-fields">
          <label>Repeat
            <select value={schedule.frequency ?? 'DAILY'} onChange={event => setSchedule({ ...schedule, frequency: event.target.value as Trigger['frequency'] })}>
              <option value="DAILY">Daily</option><option value="WEEKLY">Weekly</option>
            </select>
          </label>
          <label>Schedule time
            <input type="time" value={schedule.time ?? ''} onChange={event => setSchedule({ ...schedule, time: event.target.value })} />
          </label>
          {schedule.frequency === 'WEEKLY' && <label className="builder-trigger-wide">Weekday
            <select value={schedule.weekday ?? 'MONDAY'} onChange={event => setSchedule({ ...schedule, weekday: event.target.value as Trigger['weekday'] })}>
              {weekdays.map(day => <option key={day} value={day}>{day[0] + day.slice(1).toLowerCase()}</option>)}
            </select>
          </label>}
          <label className="builder-trigger-wide">Time zone
            <select value={schedule.timeZone ?? localTimeZone} onChange={event => setSchedule({ ...schedule, timeZone: event.target.value })}>
              {(schedule.timeZone && !zones.includes(schedule.timeZone) ? [schedule.timeZone, ...zones] : zones).map(zone => <option key={zone}>{zone}</option>)}
            </select>
          </label>
        </div>}
        <footer className="builder-trigger-actions">
          <button className="workspace-button workspace-secondary" type="button" onClick={() => dialog.current?.close()}>Cancel</button>
          <button className="workspace-button workspace-primary" type="submit">Apply to Draft</button>
        </footer>
      </form>
    </dialog>
  </>
}

export function formatTriggerTime(date: string, timeZone: string | null) {
  return new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short', timeZone: timeZone ?? localTimeZone }).format(new Date(date))
}
