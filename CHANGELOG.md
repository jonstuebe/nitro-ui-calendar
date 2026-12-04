# Changelog

## 0.1.0 — initial release

- Calendar permissions at `full` or `write-only` level (`getCalendarPermissionsAsync`, `requestCalendarPermissionsAsync`), returning an Expo-style `PermissionResponse`.
- Calendars: `getCalendarsAsync`, `getDefaultCalendarAsync`, `createCalendarAsync`, `deleteCalendarAsync`.
- Events, including single occurrences of recurring events: `getEventsAsync`, `getEventAsync`, `createEventAsync`, `updateEventAsync`, `deleteEventAsync`.
- System screens: `createEventInCalendarAsync`, `editEventInCalendarAsync`, `openEventInCalendarAsync`.
- Change notifications: `addCalendarChangeListener`.
- Typed errors: `CalendarError` with a `CalendarErrorCode`.
