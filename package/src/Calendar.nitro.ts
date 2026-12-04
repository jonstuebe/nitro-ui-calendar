import { Android, iOS, type HybridObject } from 'nitro-core'

export * from '#nitro/Calendar'

/**
 * How much calendar access to check or ask for. iOS 17 and later ask for
 * `full` (read and write) or `write-only` (add events, read nothing)
 * separately. Android has no write-only access: both ask for
 * `READ_CALENDAR` and `WRITE_CALENDAR`.
 */
export type CalendarAccessLevel = 'full' | 'write-only'

/** Where calendar access stands, as Expo's `PermissionStatus`. */
export type CalendarPermissionStatus = 'undetermined' | 'granted' | 'denied' | 'limited'

/** The access's state. JavaScript adds `granted` to make Expo's `PermissionResponse`. */
export interface CalendarPermissionResponse {
  status: CalendarPermissionStatus
  /** False once the system won't show the prompt again. */
  canAskAgain: boolean
}

/** A calendar on the device. */
export interface NativeCalendar {
  id: string
  title: string
  /** `#RRGGBB`. */
  color: string
  /** The account it belongs to: iCloud, Google, a local account... */
  sourceName: string
  /** `local`, `caldav`, `exchange`, `subscribed`, `birthdays` or `other` on iOS; the account type on Android. */
  sourceType: string
  /** False for read-only calendars: subscriptions, birthdays, a shared calendar you can only see. */
  allowsModifications: boolean
  /** The calendar new events go to: iOS's default calendar, Android's primary one. */
  isPrimary: boolean
}

/** A calendar to create, in a local account. */
export interface NewCalendar {
  title: string
  /** `#RRGGBB`. */
  color?: string
}

export type RecurrenceFrequency = 'daily' | 'weekly' | 'monthly' | 'yearly'

/** How an event repeats: every `interval` days, weeks, months or years, until `occurrences` or `endDate`. */
export interface RecurrenceRule {
  frequency: RecurrenceFrequency
  /** 1 or more. */
  interval?: number
  /** Ends after this many occurrences. */
  occurrences?: number
  /** Ends on this date, in milliseconds since 1970. */
  endDate?: number
}

/** A reminder before (negative) or after the event's start, in minutes. */
export interface Alarm {
  relativeOffset: number
}

/** An event, or one occurrence of a recurring event (whose `startDate` tells it apart). */
export interface NativeEvent {
  id: string
  calendarId: string
  title: string
  /** Milliseconds since 1970. */
  startDate: number
  endDate: number
  allDay: boolean
  location?: string
  notes?: string
  /** An IANA identifier. Unset for floating events, such as all-day ones on iOS. */
  timeZone?: string
  recurrenceRule?: RecurrenceRule
  alarms: Alarm[]
}

/** An event's fields to set. Unset fields keep their value on update; on create they take defaults. */
export interface EventDetails {
  /** On create: the calendar, or the default one. Moves the event on update (iOS only). */
  calendarId?: string
  title?: string
  startDate?: number
  endDate?: number
  allDay?: boolean
  location?: string
  notes?: string
  timeZone?: string
  recurrenceRule?: RecurrenceRule
  /** Replaces the event's alarms. */
  alarms?: Alarm[]
}

/**
 * Which event, or which occurrence of a recurring one: `instanceStartDate`
 * is that occurrence's start. Without it, the whole series.
 */
export interface EventTarget {
  id: string
  instanceStartDate?: number
}

/**
 * How a system calendar screen closed. Only iOS tells them apart; Android's
 * calendar apps report nothing, so they're `undetermined`.
 */
export type CalendarDialogAction = 'saved' | 'canceled' | 'deleted' | 'done' | 'responded' | 'undetermined'

export interface CalendarDialogResult {
  action: CalendarDialogAction
  /** The saved event, when iOS's editor saved one. */
  id?: string
}

/** Returned by {@linkcode Calendar.addChangeListener}: owns one listener. */
export interface CalendarListenerSubscription {
  remove: () => void
}

/**
 * Calendars and events, after expo-calendar: EventKit (and EventKitUI for
 * the system editor) on iOS, `CalendarContract` through the ContentResolver
 * and the calendar app's intents on Android. nitro-ui 0.3.0 has none.
 *
 * Rejections start with a code the TypeScript side maps to a typed error:
 * `[PermissionDenied]`, `[CalendarNotFound]`, `[EventNotFound]`,
 * `[ReadOnly]`, `[InvalidDates]`, `[AlreadyPresenting]`, `[Unavailable]`
 * or `[Failed]`.
 */
@iOS({ language: 'swift', implementation: { className: 'HybridCalendar' } })
@Android({ language: 'kotlin', implementation: { className: 'HybridCalendar' } })
export declare class Calendar extends HybridObject {
  public constructor()

  getPermission(level: CalendarAccessLevel): Promise<CalendarPermissionResponse>
  /** Shows the system prompt when it can, and resolves with the state after the answer. */
  requestPermission(level: CalendarAccessLevel): Promise<CalendarPermissionResponse>

  getCalendars(): Promise<NativeCalendar[]>
  /** Where new events go. Rejects `[CalendarNotFound]` when no calendar takes events. */
  getDefaultCalendar(): Promise<NativeCalendar>
  /** Creates a calendar in a local account (iOS: the default calendar's account). */
  createCalendar(calendar: NewCalendar): Promise<NativeCalendar>
  deleteCalendar(id: string): Promise<void>

  /** The events and occurrences between two dates (ms), in all calendars or the given ones, by start. */
  getEvents(startDate: number, endDate: number, calendarIds: string[]): Promise<NativeEvent[]>
  getEvent(target: EventTarget): Promise<NativeEvent>
  /** Needs `startDate` and `endDate`. */
  createEvent(details: EventDetails): Promise<NativeEvent>
  /** Updates the series, or one occurrence with `instanceStartDate`. */
  updateEvent(target: EventTarget, details: EventDetails): Promise<NativeEvent>
  /** Deletes the series, or one occurrence with `instanceStartDate`. */
  deleteEvent(target: EventTarget): Promise<void>

  /** The system "new event" screen, filled in with `details`. Needs no permission on iOS 17 and later. */
  createEventInCalendar(details: EventDetails): Promise<CalendarDialogResult>
  /** The system editor for an event. */
  editEventInCalendar(target: EventTarget): Promise<CalendarDialogResult>
  /** The system event details screen. */
  openEventInCalendar(target: EventTarget): Promise<CalendarDialogResult>

  /** Calls `listener` when any calendar or event changes, in this app or another. */
  addChangeListener(listener: () => void): CalendarListenerSubscription
}
