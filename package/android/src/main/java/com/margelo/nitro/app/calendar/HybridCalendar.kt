package com.margelo.nitro.app.calendar

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.margelo.nitro.core.Callback
import com.margelo.nitro.core.Promise
import com.margelo.nitro.core.callAndForget
import com.margelo.nitro.core.resolved
import com.margelo.nitro.renderer.ActivityAttachment
import com.margelo.nitro.renderer.AndroidHost
import java.util.UUID

/**
 * Calendars and events through `CalendarContract` (see CalendarStore), the
 * calendar app's own screens through `ACTION_INSERT`, `ACTION_EDIT` and
 * `ACTION_VIEW`, and a ContentObserver for changes. After expo-calendar.
 *
 * Android has no write-only calendar access: both levels ask for
 * `READ_CALENDAR` and `WRITE_CALENDAR`. The request runs through the
 * Activity's result registry and tracks "don't ask again" as
 * Modules/Permissions does. Calls arrive on the main Looper; reads and
 * writes run on Nitro's background executor.
 */
class HybridCalendar : HybridCalendarSpec(), ActivityAttachment {
  /** The open permission request. One at a time: the system shows one dialog at a time. */
  private class Request(
    val key: String,
    val level: CalendarAccessLevel,
    val rationaleBefore: Map<String, Boolean>,
    val promise: Promise<CalendarPermissionResponse>
  ) {
    var launcher: ActivityResultLauncher<Array<String>>? = null
  }

  private var pending: Request? = null
  /** The open calendar screen. Calendar apps report nothing back, so it settles when this app resumes. */
  private var dialog: Promise<CalendarDialogResult>? = null
  private val listeners = mutableSetOf<Callback<() -> Unit>>()
  private var observer: ContentObserver? = null
  private val handler = Handler(Looper.getMainLooper())

  // Read lazily: AndroidHost.context throws until the Activity attaches.
  private val context: Context get() = AndroidHost.context.applicationContext
  private val prefs: SharedPreferences get() = context.getSharedPreferences("app.calendar", Context.MODE_PRIVATE)
  private val activity: FragmentActivity?
    get() = try {
      AndroidHost.activity
    } catch (_: IllegalStateException) {
      null
    }
  private val store = CalendarStore({ context.contentResolver }, { context.packageName })

  init {
    AndroidHost.register(this)
  }

  // MARK: Permissions

  override fun getPermission(level: CalendarAccessLevel): Promise<CalendarPermissionResponse> =
    Promise.resolved(response())

  override fun requestPermission(level: CalendarAccessLevel): Promise<CalendarPermissionResponse> {
    if (granted()) return Promise.resolved(response())
    val undeclared = PERMISSIONS.filterNot(declared()::contains)
    if (undeclared.isNotEmpty()) {
      // Android denies an undeclared permission without showing anything.
      return Promise.rejected(CalendarStore.failure("Failed", "This app's AndroidManifest.xml doesn't declare ${undeclared.joinToString()}."))
    }
    if (pending != null) return Promise.rejected(CalendarStore.failure("Failed", "A permission request is already open."))
    val activity = activity
      ?: return Promise.rejected(CalendarStore.failure("Failed", "There's no screen to show the permission dialog over."))
    val request = Request(
      key = "app.calendar.${UUID.randomUUID()}",
      level = level,
      rationaleBefore = PERMISSIONS.associateWith(activity::shouldShowRequestPermissionRationale),
      promise = Promise()
    )
    pending = request
    try {
      register(request, activity).launch(PERMISSIONS.toTypedArray())
    } catch (error: RuntimeException) {
      request.launcher?.unregister()
      pending = null
      return Promise.rejected(error)
    }
    return request.promise
  }

  // Re-register an open request with a recreated Activity under the same
  // key: its registry then delivers the result the old one was waiting for.
  override fun onActivityAttached(activity: FragmentActivity) {
    val request = pending ?: return
    if (request.launcher != null) return
    register(request, activity)
  }

  override fun onActivityDetached() {
    pending?.launcher = null
  }

  private fun register(request: Request, activity: FragmentActivity): ActivityResultLauncher<Array<String>> {
    val launcher = activity.activityResultRegistry.register(
      request.key,
      ActivityResultContracts.RequestMultiplePermissions()
    ) { results -> finish(request, results) }
    request.launcher = launcher
    return launcher
  }

  private fun finish(request: Request, results: Map<String, Boolean>) {
    if (pending !== request) return
    request.launcher?.unregister()
    pending = null
    // An empty result means the request was interrupted, not answered.
    if (results.isNotEmpty()) record(request)
    request.promise.resolve(response())
  }

  /** Remembers which permissions this answer left denied, or blocked, as Modules/Permissions does. */
  private fun record(request: Request) {
    val activity = activity
    val editor = prefs.edit()
    for (permission in PERMISSIONS) {
      val before = prefs.getString(permission, null)
      val rationaleAfter = activity?.shouldShowRequestPermissionRationale(permission) ?: false
      when {
        isGranted(permission) -> editor.remove(permission)
        rationaleAfter -> editor.putString(permission, DENIED)
        request.rationaleBefore[permission] == true || before != null -> editor.putString(permission, BLOCKED)
        else -> {}
      }
    }
    editor.apply()
  }

  private fun response(): CalendarPermissionResponse {
    if (granted()) return CalendarPermissionResponse(CalendarPermissionStatus.GRANTED, true)
    val missing = PERMISSIONS.filterNot(::isGranted)
    val activity = activity
    val rationale = { permission: String -> activity?.shouldShowRequestPermissionRationale(permission) ?: false }
    val blocked = missing.any { prefs.getString(it, null) == BLOCKED && !rationale(it) }
    val denied = missing.any { rationale(it) || prefs.getString(it, null) != null }
    return when {
      blocked -> CalendarPermissionResponse(CalendarPermissionStatus.DENIED, false)
      denied -> CalendarPermissionResponse(CalendarPermissionStatus.DENIED, true)
      else -> CalendarPermissionResponse(CalendarPermissionStatus.UNDETERMINED, true)
    }
  }

  private fun granted() = PERMISSIONS.all(::isGranted)

  private fun isGranted(permission: String): Boolean =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

  private fun declared(): Set<String> {
    val info = if (Build.VERSION.SDK_INT >= 33) {
      context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
    } else {
      @Suppress("DEPRECATION")
      context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
    }
    return info.requestedPermissions?.toSet() ?: emptySet()
  }

  /** Runs `body` off the main thread once both permissions are granted. */
  private fun <T> withAccess(body: () -> T): Promise<T> {
    if (!granted()) {
      return Promise.rejected(CalendarStore.failure("PermissionDenied", "This needs the calendar permission, which the app doesn't have."))
    }
    return Promise.parallel {
      try {
        body()
      } catch (error: SecurityException) {
        throw CalendarStore.failure("PermissionDenied", error.message ?: "The calendar permission was revoked.")
      }
    }
  }

  // MARK: Calendars and events

  override fun getCalendars(): Promise<Array<NativeCalendar>> = withAccess { store.calendars().toTypedArray() }

  override fun getDefaultCalendar(): Promise<NativeCalendar> = withAccess { store.defaultCalendar() }

  override fun createCalendar(calendar: NewCalendar): Promise<NativeCalendar> = withAccess { store.createCalendar(calendar) }

  override fun deleteCalendar(id: String): Promise<Unit> = withAccess { store.deleteCalendar(id) }

  override fun getEvents(startDate: Double, endDate: Double, calendarIds: Array<String>): Promise<Array<NativeEvent>> =
    withAccess { store.events(startDate.toLong(), endDate.toLong(), calendarIds.toList()).toTypedArray() }

  override fun getEvent(target: EventTarget): Promise<NativeEvent> = withAccess { store.event(target) }

  override fun createEvent(details: EventDetails): Promise<NativeEvent> = withAccess { store.createEvent(details) }

  override fun updateEvent(target: EventTarget, details: EventDetails): Promise<NativeEvent> =
    withAccess { store.updateEvent(target, details) }

  override fun deleteEvent(target: EventTarget): Promise<Unit> = withAccess { store.deleteEvent(target) }

  // MARK: Calendar app screens

  /** Needs no permission: the calendar app saves the event. */
  override fun createEventInCalendar(details: EventDetails): Promise<CalendarDialogResult> {
    val start = details.startDate
    val end = details.endDate
    if (start != null && end != null && end < start) {
      return Promise.rejected(CalendarStore.failure("InvalidDates", "The event ends before it starts."))
    }
    val intent = Intent(Intent.ACTION_INSERT, Events.CONTENT_URI).apply {
      details.title?.let { putExtra(Events.TITLE, it) }
      details.notes?.let { putExtra(Events.DESCRIPTION, it) }
      details.location?.let { putExtra(Events.EVENT_LOCATION, it) }
      details.allDay?.let { putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, it) }
      start?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it.toLong()) }
      end?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it.toLong()) }
      details.timeZone?.let { putExtra(Events.EVENT_TIMEZONE, it) }
      details.calendarId?.toLongOrNull()?.let { putExtra(Events.CALENDAR_ID, it) }
      details.recurrenceRule?.let { rule ->
        putExtra(Events.RRULE, buildString {
          append("FREQ=${rule.frequency.name}")
          rule.interval?.toInt()?.takeIf { it > 1 }?.let { append(";INTERVAL=$it") }
          rule.occurrences?.toInt()?.takeIf { it >= 1 }?.let { append(";COUNT=$it") }
        })
      }
    }
    return present(listOf(intent))
  }

  override fun editEventInCalendar(target: EventTarget): Promise<CalendarDialogResult> =
    presentEvent(target, Intent.ACTION_EDIT)

  override fun openEventInCalendar(target: EventTarget): Promise<CalendarDialogResult> =
    presentEvent(target, Intent.ACTION_VIEW)

  /**
   * The event in the calendar app. Google Calendar has no editor for
   * `ACTION_EDIT`, so that falls back to the event's page, which has one.
   */
  private fun presentEvent(target: EventTarget, action: String): Promise<CalendarDialogResult> {
    if (!granted()) {
      return Promise.rejected(CalendarStore.failure("PermissionDenied", "This needs the calendar permission, which the app doesn't have."))
    }
    val row = try {
      store.find(target)
    } catch (error: IllegalStateException) {
      return Promise.rejected(error)
    }
    val intent = { intentAction: String ->
      Intent(intentAction, ContentUris.withAppendedId(Events.CONTENT_URI, row.eventId)).apply {
        // Which occurrence to show, as the calendar app's own links do.
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, row.rawBegin)
        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, row.rawBegin + (row.end - row.start))
      }
    }
    val intents = if (action == Intent.ACTION_EDIT) listOf(intent(action), intent(Intent.ACTION_VIEW)) else listOf(intent(action))
    return present(intents)
  }

  /** Starts the first intent an app handles, and settles once this app's Activity resumes. */
  private fun present(intents: List<Intent>): Promise<CalendarDialogResult> {
    if (dialog != null) return Promise.rejected(CalendarStore.failure("AlreadyPresenting", "A calendar screen is already open."))
    val activity = activity
      ?: return Promise.rejected(CalendarStore.failure("Failed", "There's no screen to open the calendar from."))
    val promise = Promise<CalendarDialogResult>()
    dialog = promise
    // Adding the observer replays the events up to RESUMED, so wait for a
    // pause first: the calendar app covering the Activity. As Modules/MailComposer.
    var paused = false
    val lifecycle = activity.lifecycle
    val observer = object : LifecycleEventObserver {
      override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
          Lifecycle.Event.ON_PAUSE -> paused = true
          Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_DESTROY -> {
            if (event == Lifecycle.Event.ON_RESUME && !paused) return
            lifecycle.removeObserver(this)
            dialog = null
            promise.resolve(CalendarDialogResult(CalendarDialogAction.UNDETERMINED, null))
          }
          else -> {}
        }
      }
    }
    lifecycle.addObserver(observer)
    for (intent in intents) {
      try {
        activity.startActivity(intent)
        return promise
      } catch (_: ActivityNotFoundException) {
        continue
      } catch (error: RuntimeException) {
        lifecycle.removeObserver(observer)
        dialog = null
        promise.reject(CalendarStore.failure("Failed", error.message ?: "The calendar app didn't open."))
        return promise
      }
    }
    lifecycle.removeObserver(observer)
    dialog = null
    promise.reject(CalendarStore.failure("Unavailable", "No calendar app on this device handles this."))
    return promise
  }

  // MARK: Changes

  override fun addChangeListener(listener: Callback<() -> Unit>): CalendarListenerSubscription {
    synchronized(listeners) { listeners.add(listener) }
    if (observer == null) {
      val created = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
          // One edit touches several tables (events, instances, reminders): report it once.
          handler.removeCallbacks(report)
          handler.postDelayed(report, 150)
        }
      }
      try {
        context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, created)
        observer = created
      } catch (error: SecurityException) {
        synchronized(listeners) { listeners.remove(listener) }
        throw CalendarStore.failure("PermissionDenied", error.message ?: "Watching the calendar needs the calendar permission.")
      }
    }
    val remove: Callback<() -> Unit> = Callback.native {
      val empty = synchronized(listeners) {
        listeners.remove(listener)
        listeners.isEmpty()
      }
      if (empty) handler.post(::stopObserving)
      Unit
    }
    return CalendarListenerSubscription(remove)
  }

  private fun stopObserving() {
    if (synchronized(listeners) { listeners.isNotEmpty() }) return
    observer?.let { context.contentResolver.unregisterContentObserver(it) }
    observer = null
    handler.removeCallbacks(report)
  }

  private val report = Runnable {
    val current = synchronized(listeners) { listeners.toList() }
    for (listener in current) listener.callAndForget()
  }

  companion object : HybridCalendarSpec.Companion {
    private val PERMISSIONS = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private const val DENIED = "denied"
    private const val BLOCKED = "blocked"

    override fun constructor() = HybridCalendar()
  }
}
