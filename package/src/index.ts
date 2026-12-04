// Calendars and events for NitroUI, after expo-calendar's event API:
// EventKit on iOS, CalendarContract on Android. Every function returns a
// Promise; failures reject with a `CalendarError` whose `code` says why.
import {
  Calendar as CalendarModule,
  type CalendarDialogAction,
  type CalendarPermissionStatus as NativePermissionStatus,
  type EventDetails as NativeEventDetails,
  type EventTarget as NativeEventTarget,
  type NativeCalendar,
  type NativeEvent,
  type RecurrenceRule as NativeRecurrenceRule
} from './Calendar.nitro'

// Types

/**
 * How much calendar access to check or ask for. iOS 17 and later ask for
 * `full` access (read and write) or `write-only` access (add events to the
 * default calendar, read nothing) separately. Android has no write-only
 * access: both levels ask for `READ_CALENDAR` and `WRITE_CALENDAR`.
 */
export type CalendarAccessLevel = 'full' | 'write-only'

/** Where a permission stands. */
export type PermissionStatus = 'granted' | 'denied' | 'undetermined'

/** A permission's state, the same shape as Expo's `PermissionResponse`. */
export interface PermissionResponse {
  status: PermissionStatus
  /** `status === 'granted'`. */
  granted: boolean
  /**
   * False once the system won't show the prompt again (denied on iOS, or
   * "don't ask again" on Android): send the person to Settings instead.
   */
  canAskAgain: boolean
  /** Calendar access doesn't expire. */
  expires: 'never'
}

/** A calendar on the device. */
export interface Calendar {
  id: string
  title: string
  /** `#RRGGBB`. */
  color: string
  /** The account it belongs to: iCloud, a Google account, a local account... */
  sourceName: string
  /** `local`, `caldav`, `exchange`, `subscribed`, `birthdays` or `other` on iOS; the account type (`local`, `com.google`...) on Android. */
  sourceType: string
  /** False for read-only calendars: subscriptions, birthdays, a shared calendar you can only see. */
  allowsModifications: boolean
  /** Where new events go: iOS's default calendar, Android's primary writable one. */
  isPrimary: boolean
}

/** A calendar to create. */
export interface NewCalendar {
  title: string
  /** `#RRGGBB`. */
  color?: string
}

export type RecurrenceFrequency = 'daily' | 'weekly' | 'monthly' | 'yearly'

/**
 * How an event repeats: every `interval` days, weeks, months or years, until
 * `occurrences` or `endDate` (or forever). Expo's `daysOfTheWeek`,
 * `daysOfTheMonth` and other BY-rules aren't supported; an event with them
 * reads back with only these fields.
 */
export interface RecurrenceRule {
  frequency: RecurrenceFrequency
  /** 1 or more. Default 1. */
  interval?: number
  /** Ends after this many occurrences. */
  occurrences?: number
  /** Ends on this date. */
  endDate?: Date
}

/**
 * A reminder, in minutes from the event's start: `-15` is a quarter of an
 * hour before. Android's calendar can only remind before the start.
 */
export interface Alarm {
  relativeOffset: number
}

/**
 * An event, or one occurrence of a recurring event: occurrences share an
 * `id`, and their `startDate` tells them apart (pass it as
 * `instanceStartDate` to act on that occurrence alone).
 */
export interface Event {
  id: string
  calendarId: string
  title: string
  startDate: Date
  endDate: Date
  allDay: boolean
  location?: string
  notes?: string
  /** An IANA identifier. Unset for floating events, such as all-day ones on iOS. */
  timeZone?: string
  recurrenceRule?: RecurrenceRule
  alarms: Alarm[]
}

/** An event's fields to set. Left-out fields keep their value on update. */
export interface EventDetails {
  /** The calendar; the default one when a new event leaves it out. Android can't move an event to another calendar. */
  calendarId?: string
  title?: string
  startDate?: Date
  endDate?: Date
  allDay?: boolean
  location?: string
  notes?: string
  /** An IANA identifier; the device's zone when left out. */
  timeZone?: string
  recurrenceRule?: RecurrenceRule
  /** Replaces the event's alarms. */
  alarms?: Alarm[]
}

/** A new event: a title, a start and an end at least. */
export interface NewEvent extends EventDetails {
  title: string
  startDate: Date
  endDate: Date
}

/** Picks one occurrence of a recurring event. Without it, a call acts on the whole series. */
export interface RecurringEventOptions {
  /** The start of the occurrence. */
  instanceStartDate?: Date
}

/** Which event to show or edit in a system screen. */
export interface PresentationOptions extends RecurringEventOptions {
  id: string
}

export type { CalendarDialogAction }

/**
 * How a system calendar screen closed. iOS reports `saved`, `canceled` or
 * `deleted` from the editor, and `done`, `responded` or `deleted` from the
 * event screen (`canceled` when it's swiped away). Android's calendar apps
 * report nothing, so every Android screen ends `undetermined`.
 */
export interface DialogResult {
  action: CalendarDialogAction
  /** The saved event, when iOS's editor saved one and can say which. */
  id?: string
}

// Errors

/**
 * - `PermissionDenied`: no calendar access, or (iOS) write-only access for an action that reads.
 * - `CalendarNotFound`: no calendar with that ID, or no calendar that takes new events.
 * - `EventNotFound`: no event with that ID, or no occurrence at `instanceStartDate`.
 * - `ReadOnly`: the calendar, or the event's calendar, can't be changed.
 * - `InvalidDates`: the end is before the start, a date is missing, or the time zone is unknown.
 * - `AlreadyPresenting`: a system calendar screen is already open.
 * - `Unavailable`: (Android) no calendar app handles the screen asked for.
 * - `Failed`: anything else, such as a missing Info.plist usage description.
 */
export type CalendarErrorCode =
  | 'PermissionDenied'
  | 'CalendarNotFound'
  | 'EventNotFound'
  | 'ReadOnly'
  | 'InvalidDates'
  | 'AlreadyPresenting'
  | 'Unavailable'
  | 'Failed'

const errorCodes: ReadonlySet<string> = new Set<CalendarErrorCode>([
  'PermissionDenied',
  'CalendarNotFound',
  'EventNotFound',
  'ReadOnly',
  'InvalidDates',
  'AlreadyPresenting',
  'Unavailable',
  'Failed'
])

/** Every rejection from this package. */
export class CalendarError extends Error {
  override readonly name = 'CalendarError'
  readonly code: CalendarErrorCode

  constructor(code: CalendarErrorCode, message: string, options?: { cause?: unknown }) {
    super(message, options)
    this.code = code
  }
}

/** True for a `CalendarError`, optionally with the given code. */
export const isCalendarError = (error: unknown, code?: CalendarErrorCode): error is CalendarError =>
  error instanceof CalendarError && (code === undefined || error.code === code)

/**
 * The native side starts each failure with `[Code]`. Nitro puts the method
 * in front of it on iOS, and the exception's class name and stack trace
 * around it on Android, so look for it in the first line.
 */
const toCalendarError = (error: unknown): CalendarError => {
  if (error instanceof CalendarError) return error
  const firstLine = (error instanceof Error ? error.message : String(error)).split('\n')[0] ?? ''
  const match = /\[(\w+)\]\s*(.*)$/.exec(firstLine)
  if (match && errorCodes.has(match[1]!)) {
    return new CalendarError(match[1] as CalendarErrorCode, match[2]!, { cause: error })
  }
  return new CalendarError('Failed', firstLine, { cause: error })
}

// Native

let native: CalendarModule | undefined
const getNative = (): CalendarModule => (native ??= new CalendarModule())

/** Runs a native call; synchronous throws and rejections both become `CalendarError` rejections. */
const call = async <A>(run: (calendar: CalendarModule) => Promise<A>): Promise<A> => {
  try {
    return await run(getNative())
  } catch (error) {
    throw toCalendarError(error)
  }
}

const toPermission = ({ status, canAskAgain }: { status: NativePermissionStatus; canAskAgain: boolean }): PermissionResponse => {
  const mapped: PermissionStatus = status === 'limited' ? 'granted' : status
  return { status: mapped, granted: mapped === 'granted', canAskAgain, expires: 'never' }
}

const toCalendar = (calendar: NativeCalendar): Calendar => ({
  id: calendar.id,
  title: calendar.title,
  color: calendar.color,
  sourceName: calendar.sourceName,
  sourceType: calendar.sourceType,
  allowsModifications: calendar.allowsModifications,
  isPrimary: calendar.isPrimary
})

const toRule = (rule: NativeRecurrenceRule): RecurrenceRule => ({
  frequency: rule.frequency,
  ...(rule.interval !== undefined ? { interval: rule.interval } : {}),
  ...(rule.occurrences !== undefined ? { occurrences: rule.occurrences } : {}),
  ...(rule.endDate !== undefined ? { endDate: new Date(rule.endDate) } : {})
})

const toEvent = (event: NativeEvent): Event => ({
  id: event.id,
  calendarId: event.calendarId,
  title: event.title,
  startDate: new Date(event.startDate),
  endDate: new Date(event.endDate),
  allDay: event.allDay,
  ...(event.location !== undefined ? { location: event.location } : {}),
  ...(event.notes !== undefined ? { notes: event.notes } : {}),
  ...(event.timeZone !== undefined ? { timeZone: event.timeZone } : {}),
  ...(event.recurrenceRule !== undefined ? { recurrenceRule: toRule(event.recurrenceRule) } : {}),
  alarms: event.alarms.map(({ relativeOffset }) => ({ relativeOffset }))
})

const time = (date: Date): number => {
  if (!(date instanceof Date) || Number.isNaN(date.getTime())) {
    throw new CalendarError('InvalidDates', `${String(date)} isn't a valid Date.`)
  }
  return date.getTime()
}

const fromRule = (rule: RecurrenceRule): NativeRecurrenceRule => ({
  frequency: rule.frequency,
  ...(rule.interval !== undefined ? { interval: rule.interval } : {}),
  ...(rule.occurrences !== undefined ? { occurrences: rule.occurrences } : {}),
  ...(rule.endDate !== undefined ? { endDate: time(rule.endDate) } : {})
})

const fromDetails = (details: EventDetails): NativeEventDetails => ({
  ...(details.calendarId !== undefined ? { calendarId: details.calendarId } : {}),
  ...(details.title !== undefined ? { title: details.title } : {}),
  ...(details.startDate !== undefined ? { startDate: time(details.startDate) } : {}),
  ...(details.endDate !== undefined ? { endDate: time(details.endDate) } : {}),
  ...(details.allDay !== undefined ? { allDay: details.allDay } : {}),
  ...(details.location !== undefined ? { location: details.location } : {}),
  ...(details.notes !== undefined ? { notes: details.notes } : {}),
  ...(details.timeZone !== undefined ? { timeZone: details.timeZone } : {}),
  ...(details.recurrenceRule !== undefined ? { recurrenceRule: fromRule(details.recurrenceRule) } : {}),
  ...(details.alarms !== undefined ? { alarms: details.alarms.map(({ relativeOffset }) => ({ relativeOffset })) } : {})
})

const target = (id: string, options: RecurringEventOptions = {}): NativeEventTarget => ({
  id,
  ...(options.instanceStartDate !== undefined ? { instanceStartDate: time(options.instanceStartDate) } : {})
})

const toDialogResult = ({ action, id }: { action: CalendarDialogAction; id?: string }): DialogResult =>
  id !== undefined ? { action, id } : { action }

// Permissions

/** Calendar access at `level` (default `full`), without prompting. */
export const getCalendarPermissionsAsync = (level: CalendarAccessLevel = 'full'): Promise<PermissionResponse> =>
  call((c) => c.getPermission(level)).then(toPermission)

/**
 * Asks for calendar access at `level` (default `full`): the system prompt
 * when it can show one, then the state after the answer. On iOS, asking for
 * `full` while holding write-only access offers to upgrade it.
 */
export const requestCalendarPermissionsAsync = (level: CalendarAccessLevel = 'full'): Promise<PermissionResponse> =>
  call((c) => c.requestPermission(level)).then(toPermission)

/** Same as {@link getCalendarPermissionsAsync}. */
export const getPermissionsAsync = getCalendarPermissionsAsync

/** Same as {@link requestCalendarPermissionsAsync}. */
export const requestPermissionsAsync = requestCalendarPermissionsAsync

// Calendars

/** Every calendar that takes events. Needs full access. */
export const getCalendarsAsync = (): Promise<Calendar[]> =>
  call((c) => c.getCalendars()).then((calendars) => calendars.map(toCalendar))

/** The calendar new events go to. Works with write-only access on iOS. */
export const getDefaultCalendarAsync = (): Promise<Calendar> => call((c) => c.getDefaultCalendar()).then(toCalendar)

/**
 * Creates a calendar for the app's own events: in the default calendar's
 * account on iOS (or a local one), in a local account on Android, which is
 * how a device with no calendar account gets one. Needs full access.
 */
export const createCalendarAsync = (calendar: NewCalendar): Promise<Calendar> =>
  call((c) =>
    c.createCalendar({ title: calendar.title, ...(calendar.color !== undefined ? { color: calendar.color } : {}) })
  ).then(toCalendar)

/** Deletes a calendar and its events. Needs full access. */
export const deleteCalendarAsync = (id: string): Promise<void> => call((c) => c.deleteCalendar(id))

// Events

/**
 * The events and occurrences that overlap `startDate`…`endDate`, sorted by
 * start, in `calendarIds` (an empty array means every calendar). iOS
 * searches at most four years at a time. Needs full access.
 */
export const getEventsAsync = (calendarIds: string[], startDate: Date, endDate: Date): Promise<Event[]> =>
  call((c) => c.getEvents(time(startDate), time(endDate), [...calendarIds])).then((events) => events.map(toEvent))

/** One event, or one occurrence of it. Needs full access. */
export const getEventAsync = (id: string, options?: RecurringEventOptions): Promise<Event> =>
  call((c) => c.getEvent(target(id, options))).then(toEvent)

/** Saves a new event and returns it. Works with write-only access on iOS, in the default calendar. */
export const createEventAsync = (event: NewEvent): Promise<Event> =>
  call((c) => c.createEvent(fromDetails(event))).then(toEvent)

/**
 * Changes an event's fields: the whole series, or with `instanceStartDate`
 * one occurrence (which then gets an ID of its own on Android). Needs full access.
 */
export const updateEventAsync = (id: string, details: EventDetails, options?: RecurringEventOptions): Promise<Event> =>
  call((c) => c.updateEvent(target(id, options), fromDetails(details))).then(toEvent)

/** Deletes an event: the whole series, or with `instanceStartDate` one occurrence. Needs full access. */
export const deleteEventAsync = (id: string, options?: RecurringEventOptions): Promise<void> =>
  call((c) => c.deleteEvent(target(id, options)))

// System screens

/**
 * The system "new event" screen, filled in with `details`, for the person to
 * edit and save. Needs no access on iOS 17 and later or on Android. One
 * screen at a time: a second call rejects with `AlreadyPresenting`.
 */
export const createEventInCalendarAsync = (details: EventDetails = {}): Promise<DialogResult> =>
  call((c) => c.createEventInCalendar(fromDetails(details))).then(toDialogResult)

/** The system editor for an event (on Android, the calendar app's event page when it has no editor). */
export const editEventInCalendarAsync = (params: PresentationOptions): Promise<DialogResult> =>
  call((c) => c.editEventInCalendar(target(params.id, params))).then(toDialogResult)

/** The system screen showing an event. */
export const openEventInCalendarAsync = (params: PresentationOptions): Promise<DialogResult> =>
  call((c) => c.openEventInCalendar(target(params.id, params))).then(toDialogResult)

// Changes

/**
 * Calls `listener` when any calendar or event changes, in this app or
 * another: iOS's `EKEventStoreChanged`, an Android ContentObserver on the
 * calendar provider (one call per burst of changes). Re-read what you show
 * when it fires. Returns a function that removes the listener.
 *
 * On Android it needs calendar access: without it, this throws a
 * `CalendarError` with code `PermissionDenied`.
 */
export const addCalendarChangeListener = (listener: () => void): (() => void) => {
  let subscription: ReturnType<CalendarModule['addChangeListener']>
  try {
    subscription = getNative().addChangeListener(listener)
  } catch (error) {
    throw toCalendarError(error)
  }
  let removed = false
  return () => {
    if (removed) return
    removed = true
    subscription.remove()
  }
}
