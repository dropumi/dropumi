// SPDX-License-Identifier: MPL-2.0
//
// The Transfers tab's filters: by date, direction, result and text, and the
// history grouped by day. Pure, so it is tested with a fixed clock and
// calendar.

import Foundation

public struct TransferFilter: Equatable, Sendable {
    public enum DateRange: Equatable, Sendable {
        case all, today, week, month
        /// One calendar day (any time on that day).
        case day(Date)
    }

    public enum Direction: Equatable, Sendable, CaseIterable { case all, received, sent }
    public enum Status: Equatable, Sendable, CaseIterable { case all, completed, notCompleted }

    public struct Section: Equatable, Sendable {
        public let title: String
        public let entries: [HistoryEntry]
    }

    public var date: DateRange = .all
    public var direction: Direction = .all
    public var status: Status = .all
    public var query = ""

    public init() {}

    /// Whether anything is filtered.
    public var isActive: Bool { self != TransferFilter() }

    public func matches(_ entry: HistoryEntry, now: Date, calendar: Calendar) -> Bool {
        switch direction {
        case .all: break
        case .received: if entry.outgoing { return false }
        case .sent: if !entry.outgoing { return false }
        }
        switch status {
        case .all: break
        case .completed: if entry.outcome != .completed { return false }
        case .notCompleted: if entry.outcome == .completed { return false }
        }
        switch date {
        case .all: break
        case .today:
            if !calendar.isDate(entry.finishedAt, inSameDayAs: now) { return false }
        case .week:
            if !calendar.isDate(entry.finishedAt, equalTo: now, toGranularity: .weekOfYear) { return false }
        case .month:
            if !calendar.isDate(entry.finishedAt, equalTo: now, toGranularity: .month) { return false }
        case let .day(day):
            if !calendar.isDate(entry.finishedAt, inSameDayAs: day) { return false }
        }
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.isEmpty {
            let found = entry.peerName.localizedCaseInsensitiveContains(text)
                || entry.fileNames.contains { $0.localizedCaseInsensitiveContains(text) }
                || entry.savedAs.contains { $0.localizedCaseInsensitiveContains(text) }
            if !found { return false }
        }
        return true
    }

    /// The matching entries, newest first, grouped by the day they finished.
    public func sections(_ history: [HistoryEntry], now: Date, calendar: Calendar) -> [Section] {
        let matching = history
            .filter { matches($0, now: now, calendar: calendar) }
            .sorted { $0.finishedAt > $1.finishedAt }
        var sections: [Section] = []
        var current: (day: Date, entries: [HistoryEntry])?
        for entry in matching {
            let day = calendar.startOfDay(for: entry.finishedAt)
            if current?.day == day {
                current?.entries.append(entry)
            } else {
                if let done = current {
                    sections.append(Section(title: Self.title(of: done.day, now: now, calendar: calendar), entries: done.entries))
                }
                current = (day, [entry])
            }
        }
        if let done = current {
            sections.append(Section(title: Self.title(of: done.day, now: now, calendar: calendar), entries: done.entries))
        }
        return sections
    }

    /// "Today", "Yesterday", or the date ("Mon 27 Oct", with the year when it
    /// is not this year).
    public static func title(of day: Date, now: Date, calendar: Calendar) -> String {
        if calendar.isDate(day, inSameDayAs: now) { return String(localized: "Today") }
        if let yesterday = calendar.date(byAdding: .day, value: -1, to: now),
           calendar.isDate(day, inSameDayAs: yesterday) {
            return String(localized: "Yesterday")
        }
        var style = Date.FormatStyle(date: .omitted, time: .omitted, locale: calendar.locale ?? .current,
                                     calendar: calendar, timeZone: calendar.timeZone)
            .weekday(.abbreviated).day().month(.abbreviated)
        if !calendar.isDate(day, equalTo: now, toGranularity: .year) {
            style = style.year()
        }
        return day.formatted(style)
    }
}
