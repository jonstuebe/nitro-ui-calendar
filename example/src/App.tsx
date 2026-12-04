// One screen that calls every nitro-ui-calendar function and prints the
// outcome, newest first. With full access it also watches for changes, so
// edits in the Calendar app show up here.
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  addCalendarChangeListener,
  CalendarError,
  createCalendarAsync,
  createEventAsync,
  createEventInCalendarAsync,
  deleteCalendarAsync,
  deleteEventAsync,
  editEventInCalendarAsync,
  getCalendarPermissionsAsync,
  getCalendarsAsync,
  getDefaultCalendarAsync,
  getEventAsync,
  getEventsAsync,
  openEventInCalendarAsync,
  requestCalendarPermissionsAsync,
  updateEventAsync,
  type CalendarAccessLevel,
  type DialogResult,
  type Event,
  type PermissionResponse
} from 'nitro-ui-calendar'
import {
  ScrollView,
  ScrollViewContent,
  TapGestureRecognizer,
  Text,
  useColorScheme,
  useSafeAreaInsets,
  View
} from 'nitro-ui-renderer'

const DAY = 86_400_000
const HOUR = 3_600_000

const time = (date: Date) => date.toTimeString().slice(0, 5)
const day = (date: Date) => date.toDateString().slice(0, 10)
const describeEvent = (event: Event) =>
  `"${event.title}" ${day(event.startDate)} ${event.allDay ? 'all day' : `${time(event.startDate)}–${time(event.endDate)}`}` +
  (event.recurrenceRule ? `, ${event.recurrenceRule.frequency}` : '') +
  (event.alarms.length > 0 ? `, alarm ${event.alarms.map((a) => a.relativeOffset).join('/')} min` : '')

/** Tomorrow at `hour`:`minute` local time. */
const tomorrowAt = (hour: number, minute = 0) => {
  const date = new Date()
  date.setDate(date.getDate() + 1)
  date.setHours(hour, minute, 0, 0)
  return date
}

/** Today and the next week. */
const thisWeek = () => {
  const start = new Date()
  start.setHours(0, 0, 0, 0)
  const end = new Date(start)
  end.setDate(end.getDate() + 8)
  return [start, end] as const
}

const describeError = (error: unknown) =>
  error instanceof CalendarError ? `${error.code}: ${error.message}` : String(error)

const describePermission = ({ status, canAskAgain }: PermissionResponse) =>
  `${status}${canAskAgain ? '' : " (can't ask again)"}`

const describeDialog = ({ action, id }: DialogResult) => `${action}${id ? ' (event saved)' : ''}`

function Button({ label, onPress }: { label: string; onPress: (() => void) | undefined }) {
  const gestures = useMemo(() => {
    if (!onPress) return []
    const tap = new TapGestureRecognizer()
    tap.onTap = onPress
    return [tap]
  }, [onPress])
  return (
    <View
      layout={{ paddingVertical: 12, paddingHorizontal: 20, alignItems: 'center' }}
      style={{ cornerRadius: 12, background: 'rgba(120, 120, 128, 0.16)', opacity: onPress ? 1 : 0.5 }}
      gestureRecognizers={gestures}
    >
      <Text fontSize={17} color="#007AFF">{label}</Text>
    </View>
  )
}

function Section({ title }: { title: string }) {
  return (
    <Text fontSize={13} color="#8E8E93" layout={{ marginTop: 8 }}>
      {title.toUpperCase()}
    </Text>
  )
}

export function App() {
  const colorScheme = useColorScheme()
  const insets = useSafeAreaInsets()
  const label = colorScheme === 'dark' ? 'white' : 'black'
  const [lines, setLines] = useState<string[]>([])
  const [watching, setWatching] = useState(false)
  const [changes, setChanges] = useState(0)
  const [calendarId, setCalendarId] = useState<string>()
  const [eventId, setEventId] = useState<string>()
  const [eventStart, setEventStart] = useState<Date>()
  const [busy, setBusy] = useState(false)
  const [paused, setPaused] = useState(false)

  const log = useCallback((...added: string[]) => setLines((current) => [...added, ...current].slice(0, 12)), [])

  /** Runs one action; prints its outcome, or its typed error. */
  const run = (name: string, action: () => Promise<string | string[]>) => () => {
    action().then(
      (out) => log(...(Array.isArray(out) ? out : [out])),
      (error: unknown) => log(`${name}: ${describeError(error)}`)
    )
  }

  /** A system screen: one at a time, so the buttons wait for it to close. */
  const present = (name: string, action: () => Promise<DialogResult>) => () => {
    setBusy(true)
    action()
      .then(
        (result) => log(`${name}: ${describeDialog(result)}.`),
        (error: unknown) => log(`${name}: ${describeError(error)}`)
      )
      .finally(() => setBusy(false))
  }

  const access = (level: CalendarAccessLevel, request: boolean) =>
    run(`${level} access`, async () => {
      const response = request ? await requestCalendarPermissionsAsync(level) : await getCalendarPermissionsAsync(level)
      if (level === 'full') setWatching(response.granted)
      return `${request ? 'Requested' : 'Checked'} ${level} access: ${describePermission(response)}.`
    })

  useEffect(() => {
    getCalendarPermissionsAsync('full').then(
      (response) => {
        setWatching(response.granted)
        log(`Full access: ${describePermission(response)}.`)
      },
      (error: unknown) => log(`Full access: ${describeError(error)}`)
    )
  }, [log])

  // Watch for changes while the app has full access.
  useEffect(() => {
    if (!watching || paused) return undefined
    try {
      return addCalendarChangeListener(() => setChanges((count) => count + 1))
    } catch (error) {
      log(`Change listener: ${describeError(error)}`)
      return undefined
    }
  }, [watching, paused, log])

  const press = (handler: () => void) => (busy ? undefined : handler)
  const withEvent = (handler: (id: string) => () => void) =>
    eventId === undefined || busy ? undefined : handler(eventId)

  return (
    <ScrollView layout={{ flex: 1 }} style={{ background: colorScheme === 'dark' ? 'black' : 'white' }}>
      <ScrollViewContent
        layout={{ paddingTop: insets.top + 20, paddingBottom: insets.bottom + 20, paddingHorizontal: 20, gap: 10 }}
      >
        <Text fontSize={28} color={label}>Calendar</Text>
        <Text fontSize={15} color="#8E8E93">
          EventKit on iOS, CalendarContract on Android. Outcomes appear below, newest first.
        </Text>
        <Text fontSize={15} color={label}>
          {watching
            ? `${paused ? 'Stopped watching' : 'Watching'} for changes: ${changes} so far.`
            : 'Not watching for changes (needs full access).'}
        </Text>
        <Button
          label={paused ? 'Start watching for changes' : 'Stop watching for changes'}
          onPress={watching ? () => setPaused((value) => !value) : undefined}
        />
        <View layout={{ marginVertical: 6, gap: 4 }}>
          {(lines.length === 0 ? ['Nothing yet.'] : lines).map((line, index) => (
            <Text key={`${index}-${line}`} fontSize={15} color={index === 0 ? label : '#8E8E93'}>
              {line}
            </Text>
          ))}
          {busy ? <Text fontSize={15} color="#8E8E93">Calendar screen open…</Text> : null}
        </View>

        <Section title="Access" />
        <Button label="Check full access" onPress={press(access('full', false))} />
        <Button label="Request full access" onPress={press(access('full', true))} />
        <Button label="Check write-only access" onPress={press(access('write-only', false))} />
        <Button label="Request write-only access (iOS 17+)" onPress={press(access('write-only', true))} />

        <Section title="Calendars" />
        <Button
          label="List calendars"
          onPress={press(run('Calendars', async () => {
            const calendars = await getCalendarsAsync()
            return [
              `Calendars: ${calendars.length}.`,
              ...calendars.slice(0, 6).map((c) =>
                `  ${c.title} (${c.sourceName})${c.allowsModifications ? '' : ', read-only'}${c.isPrimary ? ', default' : ''}`
              )
            ]
          }))}
        />
        <Button
          label="Show the default calendar"
          onPress={press(run('Default calendar', async () => {
            const calendar = await getDefaultCalendarAsync()
            return `Default calendar: "${calendar.title}" (${calendar.sourceName}, ${calendar.color}).`
          }))}
        />
        <Button
          label="Create the demo calendar"
          onPress={calendarId === undefined
            ? press(run('Create calendar', async () => {
              const calendar = await createCalendarAsync({ title: 'nitro-ui-calendar demo', color: '#FF9500' })
              setCalendarId(calendar.id)
              return `Created calendar "${calendar.title}" in ${calendar.sourceName}.`
            }))
            : undefined}
        />
        <Button
          label="Delete the demo calendar"
          onPress={calendarId === undefined
            ? undefined
            : press(run('Delete calendar', async () => {
              await deleteCalendarAsync(calendarId)
              setCalendarId(undefined)
              setEventId(undefined)
              return 'Deleted the demo calendar and its events.'
            }))}
        />

        <Section title={calendarId === undefined ? 'Events (default calendar)' : 'Events (demo calendar)'} />
        <Button
          label="Create an event tomorrow"
          onPress={press(run('Create event', async () => {
            // Tomorrow 10:00–11:00, daily three times, with an alarm a quarter of an hour before.
            // Without the demo calendar it goes to the default one, which write-only access allows.
            const event = await createEventAsync({
              ...(calendarId !== undefined ? { calendarId } : {}),
              title: 'nitro-ui-calendar demo event',
              startDate: tomorrowAt(10),
              endDate: tomorrowAt(11),
              location: 'Somewhere nice',
              notes: 'Made by the nitro-ui-calendar example.',
              recurrenceRule: { frequency: 'daily', occurrences: 3 },
              alarms: [{ relativeOffset: -15 }]
            })
            setEventId(event.id)
            setEventStart(event.startDate)
            return `Created ${describeEvent(event)}.`
          }))}
        />
        <Button
          label="List this week's events"
          onPress={press(run('Events', async () => {
            const [start, end] = thisWeek()
            const events = await getEventsAsync(calendarId !== undefined ? [calendarId] : [], start, end)
            return [`Events this week: ${events.length}.`, ...events.slice(0, 6).map((e) => `  ${describeEvent(e)}`)]
          }))}
        />
        <Button
          label="Get the event"
          onPress={withEvent((id) => run('Get event', async () => `Got ${describeEvent(await getEventAsync(id))}.`))}
        />
        <Button
          label="Get the second occurrence"
          onPress={withEvent((id) => run('Get occurrence', async () => {
            const second = new Date((eventStart ?? tomorrowAt(10)).getTime() + DAY)
            return `Got occurrence ${describeEvent(await getEventAsync(id, { instanceStartDate: second }))}.`
          }))}
        />
        <Button
          label="Move the second occurrence an hour later"
          onPress={withEvent((id) => run('Update occurrence', async () => {
            const second = new Date((eventStart ?? tomorrowAt(10)).getTime() + DAY)
            const event = await updateEventAsync(
              id,
              { startDate: new Date(second.getTime() + HOUR), endDate: new Date(second.getTime() + 2 * HOUR) },
              { instanceStartDate: second }
            )
            return `Moved one occurrence: ${describeEvent(event)}.`
          }))}
        />
        <Button
          label="Move and rename the series"
          onPress={withEvent((id) => run('Update event', async () => {
            const event = await updateEventAsync(id, {
              title: 'nitro-ui-calendar demo event (moved)',
              startDate: tomorrowAt(14),
              endDate: tomorrowAt(15, 30)
            })
            setEventStart(event.startDate)
            return `Updated ${describeEvent(event)}.`
          }))}
        />
        <Button
          label="Delete the third occurrence"
          onPress={withEvent((id) => run('Delete occurrence', async () => {
            const third = new Date((eventStart ?? tomorrowAt(10)).getTime() + 2 * DAY)
            await deleteEventAsync(id, { instanceStartDate: third })
            return `Deleted the occurrence on ${day(third)} ${time(third)}.`
          }))}
        />
        <Button
          label="Delete the event"
          onPress={withEvent((id) => run('Delete event', async () => {
            await deleteEventAsync(id)
            setEventId(undefined)
            return 'Deleted the event (the whole series).'
          }))}
        />

        <Section title="System screens" />
        <Button
          label="Open the add-event sheet"
          onPress={press(present('Add-event sheet', () =>
            createEventInCalendarAsync({
              title: 'From the add-event sheet',
              startDate: tomorrowAt(16),
              endDate: tomorrowAt(17),
              location: 'Prefilled by the example'
            })
          ))}
        />
        <Button
          label="Open two add-event sheets (second fails)"
          onPress={press(() => {
            present('First sheet', () => createEventInCalendarAsync({ title: 'First sheet' }))()
            run('Second sheet', async () => `Second sheet: ${describeDialog(await createEventInCalendarAsync({ title: 'Second sheet' }))}.`)()
          })}
        />
        <Button
          label="Edit the event in the system editor"
          onPress={withEvent((id) => present('Edit sheet', () => editEventInCalendarAsync({ id })))}
        />
        <Button
          label="Show the event"
          onPress={withEvent((id) => present('Event screen', () => openEventInCalendarAsync({ id })))}
        />

        <Section title="Typed failures" />
        <Button
          label="Get a missing event (fails)"
          onPress={press(run('Missing event', async () => `Unexpectedly found ${describeEvent(await getEventAsync('999999999'))}.`))}
        />
        <Button
          label="Get a missing occurrence (fails)"
          onPress={withEvent((id) => run('Missing occurrence', async () => {
            const start = new Date((eventStart ?? tomorrowAt(10)).getTime() + 30 * DAY)
            return `Unexpectedly found ${describeEvent(await getEventAsync(id, { instanceStartDate: start }))}.`
          }))}
        />
        <Button
          label="Delete a missing calendar (fails)"
          onPress={press(run('Missing calendar', async () => {
            await deleteCalendarAsync('no-such-calendar')
            return 'Unexpectedly deleted a missing calendar.'
          }))}
        />
        <Button
          label="Create an event in a missing calendar (fails)"
          onPress={press(run('Missing calendar event', async () => {
            const event = await createEventAsync({ calendarId: 'no-such-calendar', title: 'Nowhere', startDate: tomorrowAt(12), endDate: tomorrowAt(13) })
            return `Unexpectedly created ${describeEvent(event)}.`
          }))}
        />
        <Button
          label="Create an event ending before it starts (fails)"
          onPress={press(run('Backwards event', async () => {
            const event = await createEventAsync({ title: 'Backwards', startDate: tomorrowAt(11), endDate: tomorrowAt(10) })
            return `Unexpectedly created ${describeEvent(event)}.`
          }))}
        />
      </ScrollViewContent>
    </ScrollView>
  )
}
