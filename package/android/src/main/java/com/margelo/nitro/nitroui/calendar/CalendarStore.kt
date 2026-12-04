package com.margelo.nitro.nitroui.calendar

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import java.text.SimpleDateFormat
import java.util.Calendar as JavaCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * Calendars and events through `CalendarContract`, after expo-calendar's
 * repositories: the Calendars and Events tables, Instances for the
 * occurrences of recurring events, and Reminders for alarms. Blocking; the
 * HybridObject calls it off the main thread.
 *
 * Failures are exceptions whose message starts with a code the TypeScript
 * side maps to a typed error.
 */
internal class CalendarStore(private val resolver: () -> ContentResolver, private val accountName: () -> String) {
  // MARK: Calendars

  fun calendars(): List<NativeCalendar> {
    val rows = queryCalendars(null, null)
    val primary = defaultOf(rows)?.id
    return rows.map { it.toNative(primary) }
  }

  fun defaultCalendar(): NativeCalendar {
    val calendar = defaultOf(queryCalendars(null, null))
      ?: throw failure("CalendarNotFound", "There's no calendar that takes new events. Create one first.")
    return calendar.toNative(calendar.id)
  }

  /** In a local account, as Expo does with `isLocalAccount`: it needs no sync adapter or sign-in. */
  fun createCalendar(details: NewCalendar): NativeCalendar {
    val account = accountName()
    val values = ContentValues().apply {
      put(Calendars.ACCOUNT_NAME, account)
      put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
      put(Calendars.NAME, details.title)
      put(Calendars.CALENDAR_DISPLAY_NAME, details.title)
      put(Calendars.CALENDAR_COLOR, details.color?.let(::parseColor) ?: DEFAULT_COLOR)
      put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
      put(Calendars.OWNER_ACCOUNT, account)
      put(Calendars.VISIBLE, 1)
      put(Calendars.SYNC_EVENTS, 1)
      put(Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
    }
    val uri = resolver().insert(asSyncAdapter(Calendars.CONTENT_URI, account), values)
      ?: throw failure("Failed", "The calendar provider didn't create the calendar.")
    val id = ContentUris.parseId(uri)
    val row = queryCalendars("${Calendars._ID} = ?", arrayOf(id.toString())).firstOrNull()
      ?: throw failure("Failed", "The new calendar couldn't be read back.")
    return row.toNative(defaultOf(queryCalendars(null, null))?.id)
  }

  fun deleteCalendar(id: String) {
    val calendar = calendarRow(id)
    if (!calendar.writable) throw failure("ReadOnly", "The calendar \"${calendar.title}\" can't be deleted.")
    // Only a sync adapter removes a local account's calendar outright.
    val base = ContentUris.withAppendedId(Calendars.CONTENT_URI, calendar.id)
    val uri = if (calendar.accountType == CalendarContract.ACCOUNT_TYPE_LOCAL) {
      asSyncAdapter(base, calendar.accountName, calendar.accountType)
    } else {
      base
    }
    if (resolver().delete(uri, null, null) == 0) throw failure("CalendarNotFound", "There's no calendar with the ID $id.")
  }

  // MARK: Events

  fun events(start: Long, end: Long, calendarIds: List<String>): List<NativeEvent> {
    if (end < start) throw failure("InvalidDates", "The range ends before it starts.")
    val selection = StringBuilder("${Instances.VISIBLE} = 1 AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS} != ${Events.STATUS_CANCELED})")
    val args = mutableListOf<String>()
    if (calendarIds.isNotEmpty()) {
      selection.append(" AND ${Instances.CALENDAR_ID} IN (${calendarIds.joinToString(",") { "?" }})")
      args += calendarIds
    }
    return queryInstances(start, end, selection.toString(), args.toTypedArray()).map { it.toNative() }
  }

  fun event(target: EventTarget): NativeEvent = find(target).toNative()

  fun createEvent(details: EventDetails): NativeEvent {
    val start = details.startDate ?: throw failure("InvalidDates", "A new event needs a start and an end date.")
    val end = details.endDate ?: throw failure("InvalidDates", "A new event needs a start and an end date.")
    val calendar = details.calendarId?.let(::calendarRow)
      ?: defaultOf(queryCalendars(null, null))
      ?: throw failure("CalendarNotFound", "There's no calendar that takes new events. Create one first.")
    if (!calendar.writable) throw failure("ReadOnly", "The calendar \"${calendar.title}\" can't be changed.")
    val values = ContentValues().apply {
      put(Events.CALENDAR_ID, calendar.id)
      put(Events.TITLE, details.title ?: "")
      details.notes?.let { put(Events.DESCRIPTION, it) }
      details.location?.let { put(Events.EVENT_LOCATION, it) }
      putTimes(this, start.toLong(), end.toLong(), details.allDay ?: false, details.timeZone, details.recurrenceRule)
      put(Events.HAS_ALARM, if (details.alarms.isNullOrEmpty()) 0 else 1)
    }
    val uri = resolver().insert(Events.CONTENT_URI, values)
      ?: throw failure("Failed", "The calendar provider didn't create the event.")
    val id = ContentUris.parseId(uri)
    details.alarms?.let { replaceAlarms(id, it) }
    return event(EventTarget(id.toString(), null))
  }

  fun updateEvent(target: EventTarget, details: EventDetails): NativeEvent {
    val current = find(target)
    val calendar = calendarRow(current.calendarId.toString())
    if (!calendar.writable) throw failure("ReadOnly", "The event is in a calendar that can't be changed.")
    if (details.calendarId != null && details.calendarId != current.calendarId.toString()) {
      // Sync adapters own an event's calendar: the provider doesn't move events between them.
      throw failure("Failed", "Android can't move an event to another calendar. Create it there and delete this one.")
    }
    val allDay = details.allDay ?: current.allDay
    val start = details.startDate?.toLong() ?: current.start
    val end = details.endDate?.toLong() ?: current.end
    val values = ContentValues().apply {
      details.title?.let { put(Events.TITLE, it) }
      details.notes?.let { put(Events.DESCRIPTION, it) }
      details.location?.let { put(Events.EVENT_LOCATION, it) }
      details.alarms?.let { put(Events.HAS_ALARM, if (it.isEmpty()) 0 else 1) }
    }
    val id: Long
    if (target.instanceStartDate == null) {
      // The series: its rule stays unless replaced, and keeps its dates as a duration.
      val rule = details.recurrenceRule ?: current.rule
      putTimes(values, start, end, allDay, details.timeZone ?: current.timeZone, rule)
      if (rule == null) values.putNull(Events.RRULE)
      id = current.eventId
      resolver().update(ContentUris.withAppendedId(Events.CONTENT_URI, id), values, null, null)
    } else {
      // One occurrence: an exception event that replaces it in the series.
      putTimes(values, start, end, allDay, details.timeZone ?: current.timeZone, null)
      values.put(Events.ORIGINAL_INSTANCE_TIME, current.rawBegin)
      val uri = resolver().insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, current.eventId), values)
        ?: throw failure("Failed", "The calendar provider didn't change the occurrence.")
      id = ContentUris.parseId(uri)
    }
    details.alarms?.let { replaceAlarms(id, it) }
    return event(EventTarget(id.toString(), null))
  }

  fun deleteEvent(target: EventTarget) {
    val current = find(target)
    if (!calendarRow(current.calendarId.toString()).writable) {
      throw failure("ReadOnly", "The event is in a calendar that can't be changed.")
    }
    if (target.instanceStartDate == null) {
      resolver().delete(ContentUris.withAppendedId(Events.CONTENT_URI, current.eventId), null, null)
    } else {
      // A cancelled exception hides the one occurrence, as Expo does.
      val values = ContentValues().apply {
        put(Events.ORIGINAL_INSTANCE_TIME, current.rawBegin)
        put(Events.STATUS, Events.STATUS_CANCELED)
      }
      resolver().insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, current.eventId), values)
        ?: throw failure("Failed", "The calendar provider didn't delete the occurrence.")
    }
  }

  /** The event row, or the occurrence starting at `instanceStartDate`. */
  fun find(target: EventTarget): EventRow {
    val id = target.id.toLongOrNull() ?: throw failure("EventNotFound", "There's no event with the ID ${target.id}.")
    val instanceStart = target.instanceStartDate?.toLong()
    if (instanceStart == null) {
      return queryEvent(id) ?: throw failure("EventNotFound", "There's no event with the ID ${target.id}.")
    }
    // A day either side: all-day occurrences are stored at UTC midnight.
    return queryInstances(instanceStart - DAY, instanceStart + DAY + 1, "${Instances.EVENT_ID} = ?", arrayOf(id.toString()))
      .firstOrNull { it.start == instanceStart }
      ?: throw failure("EventNotFound", "The event ${target.id} has no occurrence at that start date.")
  }

  // MARK: Rows

  class CalendarRow(
    val id: Long,
    val title: String,
    val color: Int,
    val accountName: String,
    val accountType: String,
    val accessLevel: Int,
    val isPrimary: Boolean,
    val visible: Boolean
  ) {
    val writable get() = accessLevel >= Calendars.CAL_ACCESS_CONTRIBUTOR

    fun toNative(primary: Long?) = NativeCalendar(
      id = id.toString(),
      title = title,
      color = String.format(Locale.US, "#%06X", color and 0xFFFFFF),
      sourceName = accountName,
      sourceType = if (accountType == CalendarContract.ACCOUNT_TYPE_LOCAL) "local" else accountType,
      allowsModifications = writable,
      isPrimary = id == primary
    )
  }

  /** An event, or one occurrence. `start` and `end` are what JavaScript sees; `rawBegin` is the stored instance time. */
  class EventRow(
    val eventId: Long,
    val calendarId: Long,
    val title: String,
    val notes: String?,
    val location: String?,
    val start: Long,
    val end: Long,
    val rawBegin: Long,
    val allDay: Boolean,
    val timeZone: String?,
    val rule: RecurrenceRule?,
    val alarms: List<Alarm>
  ) {
    fun toNative() = NativeEvent(
      id = eventId.toString(),
      calendarId = calendarId.toString(),
      title = title,
      startDate = start.toDouble(),
      endDate = end.toDouble(),
      allDay = allDay,
      location = location?.takeIf { it.isNotEmpty() },
      notes = notes?.takeIf { it.isNotEmpty() },
      timeZone = timeZone,
      recurrenceRule = rule,
      alarms = alarms.toTypedArray()
    )
  }

  private fun queryCalendars(selection: String?, args: Array<String>?): List<CalendarRow> {
    val projection = arrayOf(
      Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_COLOR, Calendars.ACCOUNT_NAME,
      Calendars.ACCOUNT_TYPE, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.IS_PRIMARY, Calendars.VISIBLE
    )
    return resolver().query(Calendars.CONTENT_URI, projection, selection, args, null).rows {
      CalendarRow(
        id = getLong(0),
        title = getString(1) ?: "",
        color = getInt(2),
        accountName = getString(3) ?: "",
        accountType = getString(4) ?: "",
        accessLevel = getInt(5),
        isPrimary = !isNull(6) && getInt(6) == 1,
        visible = getInt(7) == 1
      )
    }
  }

  private fun calendarRow(id: String): CalendarRow =
    id.toLongOrNull()?.let { queryCalendars("${Calendars._ID} = ?", arrayOf(it.toString())).firstOrNull() }
      ?: throw failure("CalendarNotFound", "There's no calendar with the ID $id.")

  /** Where new events go: the account's primary calendar, else the first visible one that takes events. */
  private fun defaultOf(rows: List<CalendarRow>): CalendarRow? {
    val writable = rows.filter { it.writable }
    return writable.firstOrNull { it.isPrimary && it.visible }
      ?: writable.firstOrNull { it.visible }
      ?: writable.firstOrNull()
  }

  private fun queryEvent(id: Long): EventRow? {
    val projection = arrayOf(
      Events._ID, Events.CALENDAR_ID, Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION,
      Events.DTSTART, Events.DTEND, Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.RRULE, Events.DURATION
    )
    return resolver().query(
      ContentUris.withAppendedId(Events.CONTENT_URI, id), projection, "${Events.DELETED} != 1", null, null
    ).rows {
      val allDay = getInt(7) == 1
      val rawStart = getLong(5)
      // A recurring event stores a duration instead of an end.
      val rawEnd = if (isNull(6)) rawStart + parseDuration(getString(10)) else getLong(6)
      EventRow(
        eventId = getLong(0),
        calendarId = getLong(1),
        title = getString(2) ?: "",
        notes = getString(3),
        location = getString(4),
        start = fromStored(rawStart, allDay),
        end = fromStored(rawEnd, allDay),
        rawBegin = rawStart,
        allDay = allDay,
        timeZone = getString(8),
        rule = getString(9)?.let(::parseRule),
        alarms = alarms(getLong(0))
      )
    }.firstOrNull()
  }

  private fun queryInstances(start: Long, end: Long, selection: String, args: Array<String>): List<EventRow> {
    val uri = Instances.CONTENT_URI.buildUpon().also {
      ContentUris.appendId(it, start)
      ContentUris.appendId(it, end)
    }.build()
    val projection = arrayOf(
      Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.TITLE, Instances.DESCRIPTION, Instances.EVENT_LOCATION,
      Instances.BEGIN, Instances.END, Instances.ALL_DAY, Instances.EVENT_TIMEZONE, Instances.RRULE
    )
    return resolver().query(uri, projection, selection, args, "${Instances.BEGIN} ASC").rows {
      val allDay = getInt(7) == 1
      EventRow(
        eventId = getLong(0),
        calendarId = getLong(1),
        title = getString(2) ?: "",
        notes = getString(3),
        location = getString(4),
        start = fromStored(getLong(5), allDay),
        end = fromStored(getLong(6), allDay),
        rawBegin = getLong(5),
        allDay = allDay,
        timeZone = getString(8),
        rule = getString(9)?.let(::parseRule),
        alarms = alarms(getLong(0))
      )
    }
  }

  private fun alarms(eventId: Long): List<Alarm> =
    Reminders.query(resolver(), eventId, arrayOf(Reminders.MINUTES)).rows { Alarm(-getInt(0).toDouble()) }

  private fun replaceAlarms(eventId: Long, alarms: Array<Alarm>) {
    resolver().delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()))
    for (alarm in alarms) {
      // Reminders count minutes before the start.
      resolver().insert(Reminders.CONTENT_URI, ContentValues().apply {
        put(Reminders.EVENT_ID, eventId)
        put(Reminders.MINUTES, -alarm.relativeOffset.toInt())
        put(Reminders.METHOD, Reminders.METHOD_ALERT)
      })
    }
  }

  // MARK: Times and rules

  /**
   * DTSTART and DTEND, or DURATION for a recurring event, which the provider
   * requires. All-day events are stored at UTC midnight in the UTC zone.
   */
  private fun putTimes(values: ContentValues, start: Long, end: Long, allDay: Boolean, timeZone: String?, rule: RecurrenceRule?) {
    if (end < start) throw failure("InvalidDates", "The event ends before it starts.")
    if (timeZone != null && !TimeZone.getAvailableIDs().contains(timeZone)) {
      throw failure("InvalidDates", "\"$timeZone\" isn't a time zone.")
    }
    val storedStart = toStored(start, allDay, roundUp = false)
    var storedEnd = toStored(end, allDay, roundUp = true)
    if (allDay && storedEnd <= storedStart) storedEnd = storedStart + DAY
    values.put(Events.DTSTART, storedStart)
    values.put(Events.ALL_DAY, if (allDay) 1 else 0)
    values.put(Events.EVENT_TIMEZONE, if (allDay) "UTC" else timeZone ?: TimeZone.getDefault().id)
    if (rule != null) {
      values.putNull(Events.DTEND)
      values.put(Events.DURATION, if (allDay) "P${(storedEnd - storedStart) / DAY}D" else "PT${(storedEnd - storedStart) / 1000}S")
      values.put(Events.RRULE, ruleString(rule, allDay))
    } else {
      values.put(Events.DTEND, storedEnd)
      values.putNull(Events.DURATION)
    }
  }

  /** A local time to what the provider stores: unchanged, or for all-day, that local date's UTC midnight. */
  private fun toStored(millis: Long, allDay: Boolean, roundUp: Boolean): Long {
    if (!allDay) return millis
    val local = JavaCalendar.getInstance().apply { timeInMillis = millis }
    val pastMidnight = local.get(JavaCalendar.HOUR_OF_DAY) != 0 || local.get(JavaCalendar.MINUTE) != 0 ||
      local.get(JavaCalendar.SECOND) != 0 || local.get(JavaCalendar.MILLISECOND) != 0
    return JavaCalendar.getInstance(UTC).apply {
      clear()
      set(local.get(JavaCalendar.YEAR), local.get(JavaCalendar.MONTH), local.get(JavaCalendar.DAY_OF_MONTH))
      // An end part-way through a day covers that whole day.
      if (roundUp && pastMidnight) add(JavaCalendar.DAY_OF_MONTH, 1)
    }.timeInMillis
  }

  /** The reverse: an all-day UTC midnight to local midnight on the same date. */
  private fun fromStored(millis: Long, allDay: Boolean): Long {
    if (!allDay) return millis
    val utc = JavaCalendar.getInstance(UTC).apply { timeInMillis = millis }
    return JavaCalendar.getInstance().apply {
      clear()
      set(utc.get(JavaCalendar.YEAR), utc.get(JavaCalendar.MONTH), utc.get(JavaCalendar.DAY_OF_MONTH))
    }.timeInMillis
  }

  private fun ruleString(rule: RecurrenceRule, allDay: Boolean): String {
    val parts = mutableListOf("FREQ=${rule.frequency.name}")
    rule.interval?.toInt()?.takeIf { it > 1 }?.let { parts += "INTERVAL=$it" }
    val endDate = rule.endDate
    val count = rule.occurrences?.toInt()
    if (endDate != null) {
      val format = SimpleDateFormat(if (allDay) "yyyyMMdd" else "yyyyMMdd'T'HHmmss'Z'", Locale.US)
      format.timeZone = UTC
      parts += "UNTIL=${format.format(toStored(endDate.toLong(), allDay, roundUp = false))}"
    } else if (count != null && count >= 1) {
      parts += "COUNT=$count"
    }
    return parts.joinToString(";")
  }

  /** The core of an RRULE: the parts this API sets. BYDAY and the rest are dropped. */
  private fun parseRule(rrule: String): RecurrenceRule? {
    val parts = rrule.split(";").mapNotNull { part ->
      part.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1] }
    }.toMap()
    val frequency = when (parts["FREQ"]?.uppercase()) {
      "DAILY" -> RecurrenceFrequency.DAILY
      "WEEKLY" -> RecurrenceFrequency.WEEKLY
      "MONTHLY" -> RecurrenceFrequency.MONTHLY
      "YEARLY" -> RecurrenceFrequency.YEARLY
      else -> return null
    }
    val until = parts["UNTIL"]?.let { value ->
      listOf("yyyyMMdd'T'HHmmss'Z'", "yyyyMMdd'T'HHmmss", "yyyyMMdd").firstNotNullOfOrNull { pattern ->
        runCatching {
          SimpleDateFormat(pattern, Locale.US).apply { timeZone = UTC; isLenient = false }.parse(value)?.time
        }.getOrNull()
      }
    }
    return RecurrenceRule(
      frequency = frequency,
      interval = parts["INTERVAL"]?.toDoubleOrNull() ?: 1.0,
      occurrences = parts["COUNT"]?.toDoubleOrNull(),
      endDate = until?.toDouble()
    )
  }

  /** An RFC 5545 duration (`PT3600S`, `P1D`, `P1W`, `PT1H30M`) in milliseconds. */
  private fun parseDuration(duration: String?): Long {
    val match = duration?.let { Regex("""^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$""").find(it) }
      ?: return 0
    val number = { group: Int -> match.groupValues[group].toLongOrNull() ?: 0 }
    val seconds = number(2) * 604_800 + number(3) * 86_400 + number(4) * 3_600 + number(5) * 60 + number(6)
    return seconds * 1000
  }

  private fun parseColor(hex: String): Int {
    val digits = hex.removePrefix("#")
    val value = digits.takeIf { it.length == 6 }?.toIntOrNull(16)
      ?: throw failure("Failed", "\"$hex\" isn't a #RRGGBB color.")
    return value or 0xFF000000.toInt()
  }

  private fun asSyncAdapter(uri: Uri, account: String, type: String = CalendarContract.ACCOUNT_TYPE_LOCAL): Uri =
    uri.buildUpon()
      .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
      .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
      .appendQueryParameter(Calendars.ACCOUNT_TYPE, type)
      .build()

  private fun <T> Cursor?.rows(read: Cursor.() -> T): List<T> {
    val cursor = this ?: throw failure("Failed", "The calendar provider isn't available.")
    return cursor.use { buildList { while (it.moveToNext()) add(it.read()) } }
  }

  companion object {
    private const val DAY = 86_400_000L
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    /** Effect blue, for a calendar created without a color. */
    private const val DEFAULT_COLOR = 0xFF1E6FD9.toInt()

    fun failure(code: String, message: String) = IllegalStateException("[$code] $message")
  }
}
