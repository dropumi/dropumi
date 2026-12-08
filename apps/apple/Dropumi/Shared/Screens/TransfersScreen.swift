// SPDX-License-Identifier: MPL-2.0
//
// Transfers: running transfers with progress, then the history. "Done" is
// shown only for TransferFinished(Completed); a partial transfer says so.

import DropumiAppState
import DropumiBindings
import DropumiDesign
import SwiftUI

struct TransfersScreen: View {
    @Environment(AppModel.self) private var model
    /// Kept while the app runs, never saved.
    @State private var filter = TransferFilter()
    @State private var pickingDate = false
    @State private var pickedDate = Date()

    var body: some View {
        ScreenScroll {
            ScreenHeader("Transfers", subtitle: subtitle)
            if model.active.isEmpty && model.history.isEmpty {
                EmptyStateView(
                    symbol: Icons.transfers, title: String(localized: "No transfers yet"),
                    message: String(localized: "Files you send or receive show up here."))
                    .accessibilityIdentifier("transfers.empty")
            }
            // Running transfers are never filtered.
            ForEach(model.active) { record in
                TransferCard(record: record) { model.cancel(record) }
            }
            #if os(iOS)
            if !model.active.isEmpty {
                Text("Keep Dropumi open until transfers finish. If you leave, iOS may stop them.")
                    .font(DSFont.meta)
                    .foregroundStyle(DS.textSecondary)
            }
            #endif
            if !model.history.isEmpty {
                history
            }
        }
        .sheet(isPresented: $pickingDate) { datePicker }
        #if os(iOS)
        // The system search field: an inline one is reported as clipped by
        // the iOS accessibility audit.
        .searchable(text: $filter.query, prompt: Text("Search files or devices"))
        #endif
    }

    private var history: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("History")
                    .font(DSFont.sectionHeading)
                    .foregroundStyle(DS.textPrimary)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                Button("Clear") { model.clearHistory() }
                    .buttonStyle(.plain)
                    .font(DSFont.smallButton)
                    .foregroundStyle(DS.accentText)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
                    .accessibilityIdentifier("transfers.clear")
            }
            #if os(macOS)
            searchField
            #endif
            chips
            let sections = filter.sections(model.history, now: Date(), calendar: .current)
            if sections.isEmpty {
                VStack(spacing: 8) {
                    Text("No transfers match")
                        .font(DSFont.rowTitle)
                        .foregroundStyle(DS.textPrimary)
                    Button("Clear filters") { filter = TransferFilter() }
                        .buttonStyle(TextLinkButtonStyle())
                        .accessibilityIdentifier("transfers.clearFilters")
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 24)
            }
            ForEach(sections, id: \.title) { section in
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: section.title)
                        .font(DSFont.smallButton)
                        .foregroundStyle(DS.textSecondary)
                        .accessibilityAddTraits(.isHeader)
                    ForEach(section.entries) { entry in
                        HistoryRow(entry: entry, receiveDir: model.paths.receiveDir)
                    }
                }
            }
        }
    }

    #if os(macOS)
    private var searchField: some View {
        HStack(spacing: 8) {
            Image(systemName: "magnifyingglass")
                .foregroundStyle(DS.textSecondary)
                .accessibilityHidden(true)
            // The prompt in the secondary text colour: the system's placeholder
            // grey is too faint on this field.
            TextField(
                "Search files or devices", text: $filter.query,
                prompt: Text("Search files or devices").foregroundStyle(DS.textSecondary))
                .textFieldStyle(.roundedBorder)
                .autocorrectionDisabled()
                // A placeholder is not a name: VoiceOver needs a label (the Mac
                // audit's "Element has no description").
                .accessibilityLabel(Text("Search files or devices"))
                .accessibilityIdentifier("transfers.search")
            if !filter.query.isEmpty {
                Button {
                    filter.query = ""
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundStyle(DS.textSecondary)
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text("Clear search"))
            }
        }
    }
    #endif

    /// Wrapped onto as many lines as needed: a sideways-scrolling row
    /// hides filters off screen.
    private var chips: some View {
        ChipFlow(spacing: 8) {
            Group {
                chip("All", selected: filter.date == .all) { filter.date = .all }
                chip("Today", selected: filter.date == .today) { filter.date = .today }
                chip("This week", selected: filter.date == .week) { filter.date = .week }
                chip("This month", selected: filter.date == .month) { filter.date = .month }
                chip(pickedLabel, selected: isPickedDay) { pickingDate = true }
                Menu {
                    Picker("Direction", selection: $filter.direction) {
                        Text("All directions").tag(TransferFilter.Direction.all)
                        Text("Received").tag(TransferFilter.Direction.received)
                        Text("Sent").tag(TransferFilter.Direction.sent)
                    }
                } label: {
                    chipLabel(directionLabel, selected: filter.direction != .all, menu: true)
                }
                .menuStyle(.button)
                .buttonStyle(.plain)
                .accessibilityIdentifier("transfers.direction")
                Menu {
                    Picker("Result", selection: $filter.status) {
                        Text("All results").tag(TransferFilter.Status.all)
                        Text("Completed").tag(TransferFilter.Status.completed)
                        Text("Not completed").tag(TransferFilter.Status.notCompleted)
                    }
                } label: {
                    chipLabel(statusLabel, selected: filter.status != .all, menu: true)
                }
                .menuStyle(.button)
                .buttonStyle(.plain)
                .accessibilityIdentifier("transfers.status")
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("transfers.filters")
    }

    private func chip(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) { chipLabel(title, selected: selected, menu: false) }
            .buttonStyle(.plain)
            .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func chipLabel(_ title: String, selected: Bool, menu: Bool) -> some View {
        HStack(spacing: 4) {
            Text(verbatim: title)
            if menu {
                Image(systemName: "chevron.down").font(.system(size: 10, weight: .semibold))
            }
        }
        .font(DSFont.smallButton)
        .foregroundStyle(selected ? DS.accentText : DS.textPrimary)
        .padding(.horizontal, 14)
        .frame(minHeight: 44)
        .background(Capsule().fill(selected ? DS.accentSoft : DS.surface2))
        .contentShape(Capsule())
    }

    private var isPickedDay: Bool {
        if case .day = filter.date { return true }
        return false
    }

    private var pickedLabel: String {
        if case let .day(day) = filter.date {
            return day.formatted(.dateTime.day().month(.abbreviated))
        }
        return String(localized: "Pick a date")
    }

    private var directionLabel: String {
        switch filter.direction {
        case .all: String(localized: "All directions")
        case .received: String(localized: "Received")
        case .sent: String(localized: "Sent")
        }
    }

    private var statusLabel: String {
        switch filter.status {
        case .all: String(localized: "All results")
        case .completed: String(localized: "Completed")
        case .notCompleted: String(localized: "Not completed")
        }
    }

    private var datePicker: some View {
        VStack(spacing: 16) {
            DatePicker("Day", selection: $pickedDate, in: ...Date(), displayedComponents: .date)
                .datePickerStyle(.graphical)
                .labelsHidden()
            HStack {
                Button("Cancel") { pickingDate = false }
                    .buttonStyle(OutlinePillButtonStyle(foreground: DS.textPrimary, outline: DS.border))
                Button("Show this day") {
                    filter.date = .day(pickedDate)
                    pickingDate = false
                }
                .buttonStyle(PrimaryPillButtonStyle())
                .accessibilityIdentifier("transfers.pickDay")
            }
        }
        .padding(DS.Metrics.screenPadding)
        .presentationDetents([.medium, .large])
        .frame(minWidth: 320)
    }

    private var subtitle: Text {
        let today = model.history.filter { Calendar.current.isDateInToday($0.finishedAt) }.count
        return Text("\(model.active.count) active · \(today) finished today")
    }
}

/// Lays its children out left to right, starting a new line when the next
/// one does not fit.
private struct ChipFlow: Layout {
    var spacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = rows(proposal.width ?? .infinity, subviews)
        let width = rows.map { $0.width }.max() ?? 0
        let height = rows.reduce(0) { $0 + $1.height } + spacing * CGFloat(max(rows.count - 1, 0))
        return CGSize(width: width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in rows(bounds.width, subviews) {
            var x = bounds.minX
            for index in row.indices {
                let size = subviews[index].sizeThatFits(.unspecified)
                subviews[index].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
                x += size.width + spacing
            }
            y += row.height + spacing
        }
    }

    private struct Row {
        var indices: [Int] = []
        var width: CGFloat = 0
        var height: CGFloat = 0
    }

    private func rows(_ maxWidth: CGFloat, _ subviews: Subviews) -> [Row] {
        var rows: [Row] = []
        var row = Row()
        for index in subviews.indices {
            let size = subviews[index].sizeThatFits(.unspecified)
            let needed = row.indices.isEmpty ? size.width : row.width + spacing + size.width
            if needed > maxWidth, !row.indices.isEmpty {
                rows.append(row)
                row = Row()
            }
            row.width = row.indices.isEmpty ? size.width : row.width + spacing + size.width
            row.height = max(row.height, size.height)
            row.indices.append(index)
        }
        if !row.indices.isEmpty { rows.append(row) }
        return rows
    }
}

/// One running transfer.
struct TransferCard: View {
    @Environment(\.dynamicTypeSize) private var typeSize
    let record: TransferRecord
    let cancel: () -> Void

    var body: some View {
        let label = record.peerLabel
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                FileTile(symbol: Icons.file(named: record.fileNames.first ?? ""))
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: title)
                        .font(DSFont.rowTitle)
                        .foregroundStyle(DS.textPrimary)
                        .lineLimit(typeSize.isAccessibilitySize ? nil : 1)
                        .truncationMode(.middle)
                    peerLine(label)
                        .font(DSFont.meta)
                        .foregroundStyle(DS.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 8)
                Button(action: cancel) {
                    Image(systemName: Icons.close)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(DS.textSecondary)
                        .frame(width: 32, height: 32)
                        .background(Circle().fill(DS.surface2))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text("Cancel"))
                .accessibilityIdentifier("transfer.cancel")
            }
            DSProgressBar(record.fraction)
            HStack {
                Text(status)
                    .font(DSFont.meta)
                    .foregroundStyle(DS.textSecondary)
                Spacer()
                Text(rate)
                    .font(DSFont.smallButton)
                    .monospacedDigit()
                    .foregroundStyle(DS.accentText)
            }
        }
        .padding(16)
        // The shadow is the card's only, never the text's.
        .background(
            RoundedRectangle(cornerRadius: DS.Metrics.cardRadius)
                .fill(DS.surface)
                .shadow(color: DS.navy.opacity(0.08), radius: 14, y: 5))
        .overlay(RoundedRectangle(cornerRadius: DS.Metrics.cardRadius).stroke(DS.border))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("transfer.card")
    }

    private var title: String {
        guard let first = record.fileNames.first else {
            return Formatting.fileCount(record.fileCount)
        }
        let more = max(record.fileCount, record.fileNames.count) - 1
        return more > 0 ? String(localized: "\(first) and \(more) more") : first
    }

    private func peerLine(_ label: PeerLabel) -> Text {
        let name = Text(verbatim: label.title)
        switch record.direction {
        case .outgoing: return Text("Sending to \(name)")
        case .incoming: return Text("Receiving from \(name)")
        }
    }

    private var status: String {
        switch record.phase {
        case .connecting:
            return String(localized: "Connecting and checking the device…")
        case .waitingForAcceptance:
            return String(localized: "Waiting for the other person to accept…")
        case .waitingForAnswer:
            return String(localized: "Waiting for your answer…")
        case .transferring:
            if let progress = record.progress {
                return String(localized: "\(Formatting.bytes(progress.bytesDone)) of \(Formatting.bytes(progress.bytesTotal))")
            }
            return String(localized: "Starting…")
        case .finished:
            return ""
        }
    }

    private var rate: String {
        guard let fraction = record.fraction else { return "" }
        var parts = [fraction.formatted(.percent.precision(.fractionLength(0)))]
        if let speed = record.bytesPerSecond {
            parts.append(Formatting.speed(speed))
        }
        if let left = record.secondsLeft {
            parts.append(Formatting.timeLeft(left))
        }
        return parts.joined(separator: " · ")
    }
}

/// One finished transfer.
private struct HistoryRow: View {
    let entry: HistoryEntry
    let receiveDir: URL

    var body: some View {
        DSRow(title: title, subtitle: subtitle) {
            FileTile(symbol: Icons.file(named: entry.fileNames.first ?? ""), muted: true)
        } trailing: {
            HStack(spacing: 10) {
                if !entry.outgoing, let first = entry.savedAs.first {
                    Button {
                        Platform.reveal(savedAs: first, in: receiveDir)
                    } label: {
                        Image(systemName: Icons.folder)
                            .foregroundStyle(DS.accent)
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    #if os(iOS)
                    .accessibilityLabel(Text("Show in Files"))
                    #else
                    .accessibilityLabel(Text("Show in Finder"))
                    #endif
                }
                Image(systemName: outcomeSymbol)
                    .foregroundStyle(outcomeColor)
                    .accessibilityLabel(Text(outcomeLabel))
            }
        }
        .accessibilityElement(children: .combine)
    }

    private var title: String {
        guard let first = entry.fileNames.first else { return entry.summary }
        let more = entry.fileNames.count - 1
        return more > 0 ? String(localized: "\(first) and \(more) more") : first
    }

    private var subtitle: String {
        let time = entry.finishedAt.formatted(date: .omitted, time: .shortened)
        let who = entry.outgoing
            ? String(localized: "Sent to \(entry.peerName)")
            : String(localized: "Received from \(entry.peerName)")
        if entry.outcome == .completed {
            return "\(who) · \(time)"
        }
        return "\(who) · \(time)\n\(entry.summary)"
    }

    private var outcomeSymbol: String {
        switch entry.outcome {
        case .completed: return Icons.check
        case .partial: return Icons.partial
        case .rejected, .cancelled, .failed: return Icons.failed
        }
    }

    private var outcomeColor: Color {
        switch entry.outcome {
        case .completed: return DS.success
        case .partial: return DS.danger
        case .rejected, .cancelled, .failed: return DS.textSecondary
        }
    }

    private var outcomeLabel: String {
        switch entry.outcome {
        case .completed: return String(localized: "Done")
        case .partial: return String(localized: "Some files failed")
        case .rejected: return String(localized: "Declined")
        case .cancelled: return String(localized: "Cancelled")
        case .failed: return String(localized: "Failed")
        }
    }
}
