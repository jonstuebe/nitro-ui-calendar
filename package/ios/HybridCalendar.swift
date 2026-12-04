internal import EventKit
internal import EventKitUI
internal import Foundation
internal import NitroModules
internal import UIKit

/// Calendars and events through EventKit, after expo-calendar. Reads and
/// writes run on one serial queue, off the main thread, as Expo's module
/// queue does; the system editor and event screens present on the main
/// thread, where the host calls in.
///
/// iOS 17 split calendar access in two: full access reads and writes, and
/// write-only access can only add events, through the default calendar.
final class HybridCalendar: HybridCalendarSpec {
  private let store = EKEventStore()
  private let queue = DispatchQueue(label: "nitroui.calendar")
  private let lock = NSLock()
  private var listeners: [UUID: any Callback<(), Void>] = [:]
  private var observer: (any NSObjectProtocol)?
  /// The open system screen. One at a time: UIKit presents one over another only from the top.
  private var session: DialogSession?

  override init() throws {
    try super.init()
    observer = NotificationCenter.default.addObserver(
      forName: .EKEventStoreChanged, object: store, queue: .main
    ) { [weak self] _ in self?.reportChange() }
  }

  deinit {
    if let observer { NotificationCenter.default.removeObserver(observer) }
  }

  // MARK: Permissions

  func getPermission(level: CalendarAccessLevel) throws -> any Promise<CalendarPermissionResponse> {
    .resolved(with: Self.response(level))
  }

  func requestPermission(level: CalendarAccessLevel) throws -> any Promise<CalendarPermissionResponse> {
    let key = Self.usageDescriptionKey(level)
    if Bundle.main.object(forInfoDictionaryKey: key) == nil {
      // iOS ends the app if it prompts without one.
      throw RuntimeError("[Failed] This app's Info.plist has no \(key), which iOS requires before asking for calendar access.")
    }
    let store = store
    let queue = queue
    return .async {
      do {
        if #available(iOS 17.0, *) {
          if level == .writeOnly {
            _ = try await store.requestWriteOnlyAccessToEvents()
          } else {
            _ = try await store.requestFullAccessToEvents()
          }
        } else {
          _ = try await store.requestAccess(to: .event)
        }
      } catch {
        throw RuntimeError("[Failed] \(error.localizedDescription)")
      }
      // A store made before access was granted doesn't see the calendars until it's reset.
      queue.sync { store.reset() }
      return Self.response(level)
    }
  }

  private static func usageDescriptionKey(_ level: CalendarAccessLevel) -> String {
    guard #available(iOS 17.0, *) else { return "NSCalendarsUsageDescription" }
    return level == .writeOnly ? "NSCalendarsWriteOnlyAccessUsageDescription" : "NSCalendarsFullAccessUsageDescription"
  }

  private static func response(_ level: CalendarAccessLevel) -> CalendarPermissionResponse {
    let status = EKEventStore.authorizationStatus(for: .event)
    switch status {
    case .notDetermined: return CalendarPermissionResponse(status: .undetermined, canAskAgain: true)
    case .restricted, .denied: return CalendarPermissionResponse(status: .denied, canAskAgain: false)
    default: break
    }
    if hasFullAccess(status) { return CalendarPermissionResponse(status: .granted, canAskAgain: true) }
    // Write-only. Asking for full access then offers to upgrade it.
    return level == .writeOnly
      ? CalendarPermissionResponse(status: .granted, canAskAgain: true)
      : CalendarPermissionResponse(status: .denied, canAskAgain: true)
  }

  private static func hasFullAccess(_ status: EKAuthorizationStatus = EKEventStore.authorizationStatus(for: .event)) -> Bool {
    if #available(iOS 17.0, *) { return status == .fullAccess }
    return status == .authorized
  }

  private static func canWrite() -> Bool {
    let status = EKEventStore.authorizationStatus(for: .event)
    if #available(iOS 17.0, *), status == .writeOnly { return true }
    return hasFullAccess(status)
  }

  private static func requireFullAccess() throws {
    guard hasFullAccess() else {
      throw RuntimeError("[PermissionDenied] This needs full calendar access, which the app doesn't have.")
    }
  }

  private static func requireWriteAccess() throws {
    guard canWrite() else {
      throw RuntimeError("[PermissionDenied] This needs calendar access, full or write-only, which the app doesn't have.")
    }
  }

  // MARK: Calendars

  func getCalendars() throws -> any Promise<[NativeCalendar]> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      let primary = store.defaultCalendarForNewEvents?.calendarIdentifier
      return store.calendars(for: .event).map { Self.native($0, primary: primary) }
    }
  }

  func getDefaultCalendar() throws -> any Promise<NativeCalendar> {
    .parallel(queue) { [store] in
      try Self.requireWriteAccess()
      guard let calendar = store.defaultCalendarForNewEvents else {
        throw RuntimeError("[CalendarNotFound] There's no default calendar for new events.")
      }
      return Self.native(calendar, primary: calendar.calendarIdentifier)
    }
  }

  func createCalendar(calendar details: NewCalendar) throws -> any Promise<NativeCalendar> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      // The default calendar's account first, as Expo does; then a local one.
      // Some accounts don't take new calendars, so try each until one saves.
      var sources: [EKSource] = []
      if let source = store.defaultCalendarForNewEvents?.source { sources.append(source) }
      sources += store.sources.filter { $0.sourceType == .local || $0.sourceType == .calDAV }
      var lastError: (any Error)?
      for source in sources {
        let calendar = EKCalendar(for: .event, eventStore: store)
        calendar.title = details.title
        calendar.source = source
        if let color = details.color { calendar.cgColor = try Self.color(fromHex: color) }
        do {
          try store.saveCalendar(calendar, commit: true)
          return Self.native(calendar, primary: store.defaultCalendarForNewEvents?.calendarIdentifier)
        } catch {
          lastError = error
        }
      }
      throw RuntimeError("[Failed] No account on this device takes a new calendar\(lastError.map { ": \($0.localizedDescription)" } ?? ".")")
    }
  }

  func deleteCalendar(id: String) throws -> any Promise<Void> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      guard let calendar = store.calendar(withIdentifier: id) else {
        throw RuntimeError("[CalendarNotFound] There's no calendar with the ID \(id).")
      }
      guard calendar.allowsContentModifications, !calendar.isImmutable else {
        throw RuntimeError("[ReadOnly] The calendar \"\(calendar.title)\" can't be deleted.")
      }
      try Self.mapping { try store.removeCalendar(calendar, commit: true) }
    }
  }

  // MARK: Events

  func getEvents(startDate: Double, endDate: Double, calendarIds: [String]) throws -> any Promise<[NativeEvent]> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      let (start, end) = try Self.range(startDate, endDate)
      var calendars: [EKCalendar]?
      if !calendarIds.isEmpty {
        calendars = store.calendars(for: .event).filter { calendarIds.contains($0.calendarIdentifier) }
        // An empty list would mean every calendar to EventKit.
        if calendars?.isEmpty == true { return [] }
      }
      let predicate = store.predicateForEvents(withStart: start, end: end, calendars: calendars)
      return store.events(matching: predicate)
        .sorted { $0.startDate < $1.startDate }
        .map(Self.native)
    }
  }

  func getEvent(target: EventTarget) throws -> any Promise<NativeEvent> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      return Self.native(try Self.find(target, in: store))
    }
  }

  func createEvent(details: EventDetails) throws -> any Promise<NativeEvent> {
    .parallel(queue) { [store] in
      try Self.requireWriteAccess()
      guard details.startDate != nil, details.endDate != nil else {
        throw RuntimeError("[InvalidDates] A new event needs a start and an end date.")
      }
      let event = EKEvent(eventStore: store)
      if details.calendarId == nil {
        guard let calendar = store.defaultCalendarForNewEvents else {
          throw RuntimeError("[CalendarNotFound] There's no default calendar for new events.")
        }
        event.calendar = calendar
      }
      try Self.apply(details, to: event, in: store)
      try Self.mapping { try store.save(event, span: .thisEvent, commit: true) }
      // With write-only access EventKit hides a saved event's alarms (they
      // read back as two at the start), so report the ones that were saved.
      if !Self.hasFullAccess() {
        return Self.native(event, alarms: (details.alarms ?? []).map { Alarm(relativeOffset: $0.relativeOffset) })
      }
      return Self.native(event)
    }
  }

  func updateEvent(target: EventTarget, details: EventDetails) throws -> any Promise<NativeEvent> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      let event = try Self.find(target, in: store)
      guard event.calendar?.allowsContentModifications != false else {
        throw RuntimeError("[ReadOnly] The event is in a calendar that can't be changed.")
      }
      try Self.apply(details, to: event, in: store)
      // Without an occurrence, `find` returns the first one: from there,
      // future events are the whole series.
      let span: EKSpan = target.instanceStartDate == nil ? .futureEvents : .thisEvent
      try Self.mapping { try store.save(event, span: span, commit: true) }
      return Self.native(event)
    }
  }

  func deleteEvent(target: EventTarget) throws -> any Promise<Void> {
    .parallel(queue) { [store] in
      try Self.requireFullAccess()
      let event = try Self.find(target, in: store)
      guard event.calendar?.allowsContentModifications != false else {
        throw RuntimeError("[ReadOnly] The event is in a calendar that can't be changed.")
      }
      let span: EKSpan = target.instanceStartDate == nil ? .futureEvents : .thisEvent
      try Self.mapping { try store.remove(event, span: span, commit: true) }
    }
  }

  /// The event, or the occurrence of it that starts at `instanceStartDate`. The same search as Expo's.
  private static func find(_ target: EventTarget, in store: EKEventStore) throws -> EKEvent {
    guard let first = store.calendarItem(withIdentifier: target.id) as? EKEvent else {
      throw RuntimeError("[EventNotFound] There's no event with the ID \(target.id).")
    }
    guard let instanceStart = target.instanceStartDate.map(date) else { return first }
    if first.startDate == instanceStart { return first }
    // Occurrences only exist in a search; a day either side finds this one.
    let predicate = store.predicateForEvents(
      withStart: instanceStart.addingTimeInterval(-86_400), end: instanceStart.addingTimeInterval(86_400),
      calendars: first.calendar.map { [$0] })
    let match = store.events(matching: predicate).first {
      $0.calendarItemIdentifier == first.calendarItemIdentifier && $0.startDate == instanceStart
    }
    guard let match else {
      throw RuntimeError("[EventNotFound] The event \(target.id) has no occurrence at that start date.")
    }
    return match
  }

  /// Sets the fields `details` has. Fails before anything changes in the store.
  private static func apply(_ details: EventDetails, to event: EKEvent, in store: EKEventStore) throws {
    if let calendarId = details.calendarId {
      guard let calendar = store.calendar(withIdentifier: calendarId) else {
        throw RuntimeError("[CalendarNotFound] There's no calendar with the ID \(calendarId).")
      }
      guard calendar.allowsContentModifications else {
        throw RuntimeError("[ReadOnly] The calendar \"\(calendar.title)\" can't be changed.")
      }
      event.calendar = calendar
    }
    let start = details.startDate.map(date) ?? event.startDate
    let end = details.endDate.map(date) ?? event.endDate
    if let start, let end {
      guard start.timeIntervalSince1970.isFinite, end.timeIntervalSince1970.isFinite, end >= start else {
        throw RuntimeError("[InvalidDates] The event ends before it starts.")
      }
    }
    if let timeZone = details.timeZone {
      guard let zone = TimeZone(identifier: timeZone) else {
        throw RuntimeError("[InvalidDates] \"\(timeZone)\" isn't a time zone.")
      }
      event.timeZone = zone
    }
    if let start { event.startDate = start }
    if let end { event.endDate = end }
    if let allDay = details.allDay { event.isAllDay = allDay }
    if let title = details.title { event.title = title }
    if let location = details.location { event.location = location }
    if let notes = details.notes { event.notes = notes }
    if let rule = details.recurrenceRule { event.recurrenceRules = [try recurrence(rule)] }
    if let alarms = details.alarms {
      event.alarms = alarms.map { EKAlarm(relativeOffset: $0.relativeOffset * 60) }
    }
  }

  private static func recurrence(_ rule: RecurrenceRule) throws -> EKRecurrenceRule {
    let frequency: EKRecurrenceFrequency = switch rule.frequency {
    case .daily: .daily
    case .weekly: .weekly
    case .monthly: .monthly
    case .yearly: .yearly
    }
    var end: EKRecurrenceEnd?
    if let endDate = rule.endDate {
      end = EKRecurrenceEnd(end: date(endDate))
    } else if let count = rule.occurrences, count >= 1 {
      end = EKRecurrenceEnd(occurrenceCount: Int(count))
    }
    return EKRecurrenceRule(
      recurrenceWith: frequency, interval: max(1, Int(rule.interval ?? 1)), end: end)
  }

  private static func range(_ startDate: Double, _ endDate: Double) throws -> (Date, Date) {
    guard startDate.isFinite, endDate.isFinite, endDate >= startDate else {
      throw RuntimeError("[InvalidDates] The range ends before it starts.")
    }
    return (date(startDate), date(endDate))
  }

  /// EventKit's own errors, with the ones that have a typed error mapped to it.
  private static func mapping(_ body: () throws -> Void) throws {
    do {
      try body()
    } catch let error as EKError {
      switch error.code {
      case .calendarReadOnly, .calendarIsImmutable:
        throw RuntimeError("[ReadOnly] \(error.localizedDescription)")
      case .datesInverted, .noStartDate, .noEndDate, .durationGreaterThanRecurrence:
        throw RuntimeError("[InvalidDates] \(error.localizedDescription)")
      case .noCalendar, .calendarDoesNotAllowEvents:
        throw RuntimeError("[CalendarNotFound] \(error.localizedDescription)")
      default:
        throw RuntimeError("[Failed] \(error.localizedDescription)")
      }
    } catch {
      throw RuntimeError("[Failed] \(error.localizedDescription)")
    }
  }

  // MARK: System screens

  func createEventInCalendar(details: EventDetails) throws -> any Promise<CalendarDialogResult> {
    // iOS 17's editor runs outside the app and needs no access.
    if #unavailable(iOS 17.0) { try Self.requireFullAccess() }
    let event = EKEvent(eventStore: store)
    if Self.hasFullAccess() || details.calendarId == nil {
      try Self.apply(details, to: event, in: store)
    } else {
      // Without full access no calendar can be looked up; the editor picks one.
      let rest = EventDetails(
        calendarId: nil, title: details.title, startDate: details.startDate, endDate: details.endDate,
        allDay: details.allDay, location: details.location, notes: details.notes, timeZone: details.timeZone,
        recurrenceRule: details.recurrenceRule, alarms: details.alarms)
      try Self.apply(rest, to: event, in: store)
    }
    return try presentEditor(event)
  }

  func editEventInCalendar(target: EventTarget) throws -> any Promise<CalendarDialogResult> {
    try Self.requireFullAccess()
    return try presentEditor(try Self.find(target, in: store))
  }

  func openEventInCalendar(target: EventTarget) throws -> any Promise<CalendarDialogResult> {
    try Self.requireFullAccess()
    let event = try Self.find(target, in: store)
    let (presenter, promise, session) = try begin()
    let controller = EKEventViewController()
    controller.event = event
    controller.allowsEditing = true
    controller.delegate = session
    // In a navigation controller, for the bar its Done button sits in.
    let navigation = UINavigationController(rootViewController: controller)
    presenter.present(navigation, animated: true)
    navigation.presentationController?.delegate = session
    return promise
  }

  private func presentEditor(_ event: EKEvent) throws -> any Promise<CalendarDialogResult> {
    let (presenter, promise, session) = try begin()
    let controller = EKEventEditViewController()
    controller.eventStore = store
    controller.event = event
    controller.editViewDelegate = session
    presenter.present(controller, animated: true)
    // Catches a swipe down, which the editor's own delegate doesn't report.
    if controller.presentationController?.delegate == nil {
      controller.presentationController?.delegate = session
    }
    return promise
  }

  private func begin() throws -> (UIViewController, any Promise<CalendarDialogResult>, DialogSession) {
    guard session == nil else { throw RuntimeError("[AlreadyPresenting] A calendar screen is already open.") }
    guard let presenter = Self.frontmostController() else {
      throw RuntimeError("[Failed] There's no screen to show the calendar over.")
    }
    let promise = Promise___NitroCalendar__CalendarDialogResult.pending()
    let session = DialogSession(promise: promise) { [weak self] in self?.session = nil }
    self.session = session
    return (presenter, promise, session)
  }

  /// The controller on top, skipping any on its way out. The same walk UIKit share sheets use.
  private static func frontmostController() -> UIViewController? {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    let window = scenes.first(where: { $0.activationState == .foregroundActive })?.keyWindow
      ?? scenes.lazy.compactMap(\.keyWindow).first
    var controller = window?.rootViewController
    while let presented = controller?.presentedViewController, !presented.isBeingDismissed {
      controller = presented
    }
    return controller
  }

  // MARK: Changes

  func addChangeListener(listener: any Callback<(), Void>) throws -> CalendarListenerSubscription {
    let id = UUID()
    lock.withLock { listeners[id] = listener }
    return CalendarListenerSubscription(remove: .native { [weak self] in
      guard let self else { return }
      _ = self.lock.withLock { self.listeners.removeValue(forKey: id) }
    })
  }

  private func reportChange() {
    // Call outside the lock: a listener may remove itself.
    let current = lock.withLock { Array(listeners.values) }
    for listener in current { listener.callAndForget() }
  }

  // MARK: Conversion

  private static func date(_ milliseconds: Double) -> Date {
    Date(timeIntervalSince1970: milliseconds / 1000)
  }

  private static func milliseconds(_ date: Date?) -> Double {
    (date?.timeIntervalSince1970 ?? 0) * 1000
  }

  private static func native(_ calendar: EKCalendar, primary: String?) -> NativeCalendar {
    NativeCalendar(
      id: calendar.calendarIdentifier,
      title: calendar.title,
      color: hex(calendar.cgColor),
      sourceName: calendar.source?.title ?? "",
      sourceType: sourceType(calendar.source?.sourceType),
      allowsModifications: calendar.allowsContentModifications,
      isPrimary: calendar.calendarIdentifier == primary)
  }

  private static func native(_ event: EKEvent) -> NativeEvent { native(event, alarms: nil) }

  private static func native(_ event: EKEvent, alarms: [Alarm]?) -> NativeEvent {
    let rule = event.recurrenceRules?.first.map { rule in
      RecurrenceRule(
        frequency: frequency(rule.frequency),
        interval: Double(rule.interval),
        occurrences: rule.recurrenceEnd.flatMap { $0.occurrenceCount > 0 ? Double($0.occurrenceCount) : nil },
        endDate: rule.recurrenceEnd?.endDate.map { milliseconds($0) })
    }
    return NativeEvent(
      id: event.calendarItemIdentifier,
      calendarId: event.calendar?.calendarIdentifier ?? "",
      title: event.title ?? "",
      startDate: milliseconds(event.startDate),
      endDate: milliseconds(event.endDate),
      allDay: event.isAllDay,
      location: event.location?.isEmpty == false ? event.location : nil,
      notes: event.notes?.isEmpty == false ? event.notes : nil,
      timeZone: event.timeZone?.identifier,
      recurrenceRule: rule,
      // Absolute-date and location alarms have no relative offset; they're left out.
      alarms: alarms ?? (event.alarms ?? []).filter { $0.absoluteDate == nil }.map { Alarm(relativeOffset: $0.relativeOffset / 60) })
  }

  private static func frequency(_ frequency: EKRecurrenceFrequency) -> RecurrenceFrequency {
    switch frequency {
    case .daily: .daily
    case .weekly: .weekly
    case .monthly: .monthly
    case .yearly: .yearly
    @unknown default: .daily
    }
  }

  private static func sourceType(_ type: EKSourceType?) -> String {
    switch type {
    case .local: "local"
    case .exchange: "exchange"
    case .calDAV: "caldav"
    case .mobileMe: "mobileme"
    case .subscribed: "subscribed"
    case .birthdays: "birthdays"
    default: "other"
    }
  }

  private static func hex(_ color: CGColor?) -> String {
    guard let color else { return "#000000" }
    var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0, alpha: CGFloat = 0
    UIColor(cgColor: color).getRed(&red, green: &green, blue: &blue, alpha: &alpha)
    let byte = { (value: CGFloat) in Int((min(max(value, 0), 1) * 255).rounded()) }
    return String(format: "#%02X%02X%02X", byte(red), byte(green), byte(blue))
  }

  private static func color(fromHex hex: String) throws -> CGColor {
    let digits = hex.hasPrefix("#") ? String(hex.dropFirst()) : hex
    guard digits.count == 6, let value = UInt32(digits, radix: 16) else {
      throw RuntimeError("[Failed] \"\(hex)\" isn't a #RRGGBB color.")
    }
    return UIColor(
      red: CGFloat((value >> 16) & 0xFF) / 255, green: CGFloat((value >> 8) & 0xFF) / 255,
      blue: CGFloat(value & 0xFF) / 255, alpha: 1
    ).cgColor
  }
}

/// One open system screen: its delegates, which settle the promise once.
private final class DialogSession: NSObject, EKEventEditViewDelegate, EKEventViewDelegate,
  UIAdaptivePresentationControllerDelegate
{
  private var promise: (any Promise<CalendarDialogResult>)?
  private let onFinish: () -> Void

  init(promise: any Promise<CalendarDialogResult>, onFinish: @escaping () -> Void) {
    self.promise = promise
    self.onFinish = onFinish
  }

  func eventEditViewController(_ controller: EKEventEditViewController, didCompleteWith action: EKEventEditViewAction) {
    let id = controller.event?.calendarItemIdentifier
    let result: CalendarDialogResult = switch action {
    case .saved: CalendarDialogResult(action: .saved, id: id?.isEmpty == false ? id : nil)
    case .canceled: CalendarDialogResult(action: .canceled, id: nil)
    case .deleted: CalendarDialogResult(action: .deleted, id: nil)
    @unknown default: CalendarDialogResult(action: .undetermined, id: nil)
    }
    // Settle once it's gone, so the next screen can present.
    controller.dismiss(animated: true) { self.finish(result) }
  }

  func eventViewController(_ controller: EKEventViewController, didCompleteWith action: EKEventViewAction) {
    let result: CalendarDialogResult = switch action {
    case .done: CalendarDialogResult(action: .done, id: nil)
    case .responded: CalendarDialogResult(action: .responded, id: nil)
    case .deleted: CalendarDialogResult(action: .deleted, id: nil)
    @unknown default: CalendarDialogResult(action: .undetermined, id: nil)
    }
    (controller.navigationController ?? controller).dismiss(animated: true) { self.finish(result) }
  }

  func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
    finish(CalendarDialogResult(action: .canceled, id: nil))
  }

  private func finish(_ result: CalendarDialogResult) {
    guard let promise else { return }
    self.promise = nil
    onFinish()
    promise.resolve(result: result)
  }
}
