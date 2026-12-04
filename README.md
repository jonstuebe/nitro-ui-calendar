# nitro-ui-calendar

Calendars and events for [NitroUI](https://nitro-ui.com) apps on iOS and Android: permissions, reading, writing and the system event screens.

It follows expo-calendar's event API: EventKit (and EventKitUI for the system editor) on iOS, `CalendarContract` and the calendar app's intents on Android. Reminders are not covered; they belong in a separate package.

## Platforms

| Platform | Minimum | Backend |
| --- | --- | --- |
| iOS | 16.0 (write-only access needs 17.0) | EventKit, EventKitUI |
| Android | API 26 | `CalendarContract` through the ContentResolver, `ACTION_INSERT` / `ACTION_EDIT` / `ACTION_VIEW` intents |

Requires `nitro-core` 1.0.0 alpha and `nitro-ui-renderer` 0.3.

## Install

```sh
bun add nitro-ui-calendar
# or: npm install nitro-ui-calendar
bun run nitro-ui prepare
```

`nitro-ui prepare` links the package's native code into the app. Then add the native setup below and rebuild the app.

## Native setup

### iOS: Info.plist

iOS ends the app if it asks for calendar access without a usage description, so add every key below to `ios/<App>/Info.plist`. This package rejects `requestCalendarPermissionsAsync` with code `Failed` when the key it needs is missing, instead of crashing.

```xml
<!-- iOS 17+: full access (read and write). -->
<key>NSCalendarsFullAccessUsageDescription</key>
<string>This app shows your events and adds new ones.</string>
<!-- iOS 17+: write-only access (add events, read nothing). Only needed if you ask for 'write-only'. -->
<key>NSCalendarsWriteOnlyAccessUsageDescription</key>
<string>This app adds events to your calendar.</string>
<!-- iOS 16 and earlier. -->
<key>NSCalendarsUsageDescription</key>
<string>This app shows your events and adds new ones.</string>
```

No entitlement is needed.

### Android: AndroidManifest.xml

Add both permissions to `android/app/src/main/AndroidManifest.xml`, inside `<manifest>`:

```xml
<uses-permission android:name="android.permission.READ_CALENDAR" />
<uses-permission android:name="android.permission.WRITE_CALENDAR" />
```

Android denies an undeclared permission without showing a prompt, so a missing entry shows up as `status: 'denied'`. Nothing else is needed: the system screens open the calendar app with `startActivity`, which doesn't need a `<queries>` entry.

## Usage

```ts
import {
  addCalendarChangeListener,
  CalendarError,
  createEventAsync,
  getDefaultCalendarAsync,
  getEventsAsync,
  requestCalendarPermissionsAsync
} from 'nitro-ui-calendar'

const { granted } = await requestCalendarPermissionsAsync('full')
if (granted) {
  const calendar = await getDefaultCalendarAsync()

  const start = new Date()
  start.setHours(start.getHours() + 1, 0, 0, 0)
  const event = await createEventAsync({
    calendarId: calendar.id,
    title: 'Coffee',
    startDate: start,
    endDate: new Date(start.getTime() + 30 * 60_000),
    alarms: [{ relativeOffset: -10 }]
  })

  const nextWeek = new Date(Date.now() + 7 * 86_400_000)
  const events = await getEventsAsync([], new Date(), nextWeek) // [] = every calendar

  const unsubscribe = addCalendarChangeListener(() => {
    // Something changed, in this app or another: re-read what you show.
  })
}

try {
  await createEventAsync({ title: 'Backwards', startDate: new Date(2026, 0, 2), endDate: new Date(2026, 0, 1) })
} catch (error) {
  if (error instanceof CalendarError && error.code === 'InvalidDates') {
    // The end is before the start.
  }
}
```

Without any permission you can still hand the person the system "new event" screen:

```ts
import { createEventInCalendarAsync } from 'nitro-ui-calendar'

const { action } = await createEventInCalendarAsync({ title: 'Dinner', startDate, endDate })
// iOS: 'saved' | 'canceled' | 'deleted'. Android: always 'undetermined'.
```

The [`example/`](example) app calls every function on one screen.

## API

Every function returns a Promise. Dates are JavaScript `Date`s. Failures reject with a [`CalendarError`](#errors).

### Permissions

| Function | Returns | |
| --- | --- | --- |
| `getCalendarPermissionsAsync(level = 'full')` | `PermissionResponse` | The current state, without prompting. |
| `requestCalendarPermissionsAsync(level = 'full')` | `PermissionResponse` | Shows the system prompt when it can, and resolves with the state after the answer. On iOS, asking for `'full'` while holding write-only access offers to upgrade it. |
| `getPermissionsAsync` / `requestPermissionsAsync` | | Aliases of the two above. |

`level` is a `CalendarAccessLevel`: `'full'` (read and write) or `'write-only'` (iOS 17+: add events to the default calendar, read nothing). Android has no write-only access; both levels ask for `READ_CALENDAR` and `WRITE_CALENDAR`.

```ts
interface PermissionResponse {
  status: 'granted' | 'denied' | 'undetermined'
  granted: boolean        // status === 'granted'
  canAskAgain: boolean    // false: the system won't prompt again, send the person to Settings
  expires: 'never'
}
```

On iOS, `getCalendarPermissionsAsync('full')` with write-only access reports `denied` with `canAskAgain: true`, and `'write-only'` reports `granted`.

### Calendars

| Function | Returns | Access |
| --- | --- | --- |
| `getCalendarsAsync()` | `Calendar[]` | full |
| `getDefaultCalendarAsync()` | `Calendar`: where new events go | full, or write-only on iOS |
| `createCalendarAsync({ title, color? })` | `Calendar` | full |
| `deleteCalendarAsync(id)` | `void`: deletes the calendar and its events | full |

```ts
interface Calendar {
  id: string
  title: string
  color: string               // '#RRGGBB'
  sourceName: string          // the account: iCloud, a Google account, a local account...
  sourceType: string          // iOS: 'local' | 'caldav' | 'exchange' | 'subscribed' | 'birthdays' | 'mobileme' | 'other'
                              // Android: 'local' or the account type, such as 'com.google'
  allowsModifications: boolean
  isPrimary: boolean          // iOS's default calendar, Android's primary writable one
}
```

`createCalendarAsync` creates the calendar in the default calendar's account on iOS (falling back to a local or CalDAV account), and in a local account on Android, which is how a device without a calendar account gets one.

### Events

| Function | Returns | Access |
| --- | --- | --- |
| `getEventsAsync(calendarIds, startDate, endDate)` | `Event[]`: events and occurrences overlapping the range, by start. `[]` means every calendar. | full |
| `getEventAsync(id, { instanceStartDate? })` | `Event` | full |
| `createEventAsync(event: NewEvent)` | `Event`: the saved event | full, or write-only on iOS (default calendar) |
| `updateEventAsync(id, details: EventDetails, { instanceStartDate? })` | `Event` | full |
| `deleteEventAsync(id, { instanceStartDate? })` | `void` | full |

Without `instanceStartDate`, update and delete act on the whole series. With it, they act on the one occurrence that starts then.

```ts
interface Event {
  id: string
  calendarId: string
  title: string
  startDate: Date
  endDate: Date
  allDay: boolean
  location?: string
  notes?: string
  timeZone?: string           // IANA; unset for floating events
  recurrenceRule?: RecurrenceRule
  alarms: Alarm[]
}

interface EventDetails {      // left-out fields keep their value on update
  calendarId?: string
  title?: string
  startDate?: Date
  endDate?: Date
  allDay?: boolean
  location?: string
  notes?: string
  timeZone?: string
  recurrenceRule?: RecurrenceRule
  alarms?: Alarm[]            // replaces the event's alarms
}

interface NewEvent extends EventDetails { title: string; startDate: Date; endDate: Date }

interface RecurrenceRule {
  frequency: 'daily' | 'weekly' | 'monthly' | 'yearly'
  interval?: number           // default 1
  occurrences?: number        // ends after this many
  endDate?: Date              // or on this date
}

interface Alarm { relativeOffset: number }  // minutes from the start; -15 = a quarter of an hour before
```

### System screens

One at a time: a second call while a screen is open rejects with `AlreadyPresenting`.

| Function | Returns | Access |
| --- | --- | --- |
| `createEventInCalendarAsync(details?: EventDetails)` | `DialogResult` | none on iOS 17+ and Android; full on iOS 16 |
| `editEventInCalendarAsync({ id, instanceStartDate? })` | `DialogResult` | full |
| `openEventInCalendarAsync({ id, instanceStartDate? })` | `DialogResult` | full |

```ts
interface DialogResult {
  action: 'saved' | 'canceled' | 'deleted' | 'done' | 'responded' | 'undetermined'
  id?: string                 // the saved event, when iOS's editor saved one
}
```

### Changes

| Function | Returns |
| --- | --- |
| `addCalendarChangeListener(listener: () => void)` | `() => void`: call it to remove the listener |

Fires when any calendar or event changes, in this app or another (iOS `EKEventStoreChanged`; an Android `ContentObserver`, once per burst of changes). On Android it needs calendar access and throws `CalendarError('PermissionDenied')` without it.

### Errors

Every rejection is a `CalendarError` (`error.name === 'CalendarError'`) with a typed `code`:

| `code` | When |
| --- | --- |
| `PermissionDenied` | No calendar access, or (iOS) write-only access for an action that reads. |
| `CalendarNotFound` | No calendar with that ID, or no calendar that takes new events. |
| `EventNotFound` | No event with that ID, or no occurrence at `instanceStartDate`. |
| `ReadOnly` | The calendar, or the event's calendar, can't be changed. |
| `InvalidDates` | The end is before the start, a date is missing or invalid, or the time zone is unknown. |
| `AlreadyPresenting` | A system calendar screen is already open. |
| `Unavailable` | Android: no calendar app handles the screen asked for. |
| `Failed` | Anything else, such as a missing Info.plist usage description. |

`isCalendarError(error, code?)` narrows an unknown error. All types above are exported, along with `CalendarErrorCode`, `CalendarAccessLevel`, `PermissionStatus`, `RecurrenceFrequency`, `RecurringEventOptions`, `PresentationOptions` and `CalendarDialogAction`.

## Platform differences and limitations

- **Write-only access** exists only on iOS 17+. With it, an app can create events in the default calendar, read the default calendar, and open the system "new event" screen; everything that reads events or lists calendars rejects with `PermissionDenied`.
- **System screen results**: Android's calendar apps report nothing back, so every Android screen resolves `undetermined` once the app returns to the foreground. Google Calendar has no editor intent for existing events, so `editEventInCalendarAsync` falls back to the event's page.
- **Moving events between calendars** (`calendarId` in `updateEventAsync`) works on iOS only. Android rejects it with `Failed`: create the event in the other calendar and delete this one.
- **Alarms**: Android only reminds before the start; iOS's absolute-date and location alarms are left out of `alarms`.
- **Recurrence**: only frequency, interval, count and end date. BY-rules (days of the week, days of the month, ...) aren't supported; events that have them read back with only these fields.
- **One occurrence**: updating or deleting one occurrence on Android creates an exception event, which gets an ID of its own.
- **Date range**: iOS searches at most four years per `getEventsAsync` call.
- **Not tested on devices yet**: this 0.1.0 release builds on both platforms, but the system screens and change notifications have not been checked on real devices.

## Expo equivalent

This package covers the event half of [`expo-calendar`](https://docs.expo.dev/versions/latest/sdk/calendar/) with the same function names (`getCalendarPermissionsAsync`, `getCalendarsAsync`, `getEventsAsync`, `createEventAsync`, `createEventInCalendarAsync`, ...). Differences: `createEventAsync` and `updateEventAsync` resolve with the full `Event` rather than an ID; `getEventsAsync` takes `[]` for every calendar; recurrence rules are simpler; reminders, attendees and sources aren't covered.

## License

[MIT](LICENSE) © 2026 Jon Stuebe
