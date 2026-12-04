// SPDX-License-Identifier: MPL-2.0
//
// Transfers (a port of the Apple app's TransfersScreen): running transfers
// with progress ("Active", never filtered), then the history: a search
// field, a row of filter chips (date, direction, status; apps spec 2,
// section C) and the matching entries under day headers. Filters live in
// the model, in memory only. "Done" is shown only for
// TransferFinished(COMPLETED); a partial transfer says so. Received files
// stay inside Dropumi (ADR-0013 D4) and leave only through an explicit
// Open, Share or Save on their row; Delete removes Dropumi's copies after a
// confirmation. Running transfers continue after the user leaves through
// the transfer service (ADR-0013 D7); where the system refused it, their
// cards say they may pause. After a transfer starts while notifications
// cannot be seen, a card asks to allow them (API 33+: the permission, in
// context; otherwise the system's notification settings).
package io.github.dropumi.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.dropumi.ReceivedFileActions
import io.github.dropumi.appstate.AppModel
import io.github.dropumi.appstate.AppState
import io.github.dropumi.appstate.HistoryEntry
import io.github.dropumi.appstate.TransferCalendar
import io.github.dropumi.appstate.TransferFilter
import io.github.dropumi.appstate.TransferRecord
import io.github.dropumi.ui.Confirmation
import io.github.dropumi.ui.design.DS
import io.github.dropumi.ui.design.DSCard
import io.github.dropumi.ui.design.DSIcons
import io.github.dropumi.ui.design.DSMetrics
import io.github.dropumi.ui.design.DSProgressBar
import io.github.dropumi.ui.design.DSRow
import io.github.dropumi.ui.design.DSTextField
import io.github.dropumi.ui.design.DSType
import io.github.dropumi.ui.design.EmptyState
import io.github.dropumi.ui.design.FileTile
import io.github.dropumi.ui.design.IconAction
import io.github.dropumi.ui.design.LinkButton
import io.github.dropumi.ui.design.ScreenColumn
import io.github.dropumi.ui.design.ScreenHeader
import io.github.dropumi.ui.design.SectionHeading
import io.github.dropumi.ui.design.SoftPill
import io.github.dropumi.ui.design.largeText
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.launch

@Composable
fun TransfersScreen(state: AppState) {
    val model = LocalModel.current
    val scope = LocalAppScope.current
    val confirmations = LocalConfirmations.current
    val files = LocalFileActions.current
    // API 26-28: Save asks for a folder first; the entry waits here meanwhile.
    var savingEntry by rememberSaveable { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = savingEntry
        savingEntry = null
        val tree = result.data?.data
        val entry = model.state.value.history.firstOrNull { it.id == id }
        if (result.resultCode == Activity.RESULT_OK && tree != null && entry != null) {
            scope.launch { model.saveToFolder(entry, tree.toString()) }
        }
    }
    val now = rememberNowMs(ticking = false)
    val context = LocalContext.current
    // Once refused, Android may not show the permission dialog again: the
    // next tap opens the notification settings instead.
    var permissionRefused by rememberSaveable { mutableStateOf(false) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) permissionRefused = true
        model.refreshNotifications()
    }

    ScreenColumn {
        ScreenHeader("Transfers", ScreenText.transfersSubtitle(state, now))
        if (state.askNotifications) {
            NotificationsCard(
                onAllow = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !permissionRefused &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        openNotificationSettings(context, model)
                    }
                },
                onDismiss = model::dismissNotificationHint,
            )
        }
        if (state.active.isEmpty() && state.history.isEmpty()) {
            EmptyState(
                DSIcons.transfers,
                "No transfers yet",
                "Files you send or receive show up here.",
                modifier = Modifier.testTag("transfers.empty"),
            )
        }
        if (state.active.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeading("Active")
                for (record in state.active) TransferCard(record, mayPause = state.transfersMayPause) { model.cancel(record) }
            }
        }
        if (state.history.isNotEmpty()) {
            val filter = state.transferFilter
            // The field's own text: the model's copy is set on every change and
            // cleared with the filters, so a recreated screen starts from it.
            var query by rememberSaveable { mutableStateOf(filter.query) }
            val locale = LocalLocale.current.platformLocale
            val calendar = remember(locale) { TransferCalendar(ZoneId.systemDefault(), locale) }
            val sectionsNow = remember(state.history, filter) { System.currentTimeMillis() }
            val sections = remember(state.history, filter, sectionsNow, calendar) { filter.sections(state.history, sectionsNow, calendar) }
            fun clearFilters() {
                query = ""
                model.clearTransferFilter()
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionHeading("Earlier", modifier = Modifier.weight(1f))
                    LinkButton(
                        "Clear",
                        {
                            confirmations.ask(
                                Confirmation(
                                    title = "Clear the list?",
                                    message = "Files you received are deleted from Dropumi too. " +
                                        "Files you saved to Downloads or another folder stay there.",
                                    confirmLabel = "Clear and delete",
                                    destructive = true,
                                ) { scope.launch { model.clearHistory() } },
                            )
                        },
                        modifier = Modifier.testTag("transfers.clear"),
                    )
                }
                DSTextField(
                    query,
                    {
                        query = it
                        model.setTransferFilter(model.state.value.transferFilter.copy(query = it))
                    },
                    // A label rather than a placeholder: it shows in the empty field
                    // like one, and TalkBack always has the field's name.
                    label = "Search files or devices",
                    modifier = Modifier.testTag("transfers.search"),
                )
                FilterChips(filter, calendar, onChange = model::setTransferFilter)
                if (sections.isEmpty()) NoMatch(::clearFilters)
                for (section in sections) {
                    Text(
                        section.title,
                        style = DSType.smallButton,
                        color = DS.colors.textSecondary,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp).semantics { heading() }.testTag("transfers.day"),
                    )
                    for (entry in section.entries) {
                        HistoryRow(
                            entry,
                            onOpen = { name, context -> open(files, name, model, context) },
                            onShare = { context -> share(files, entry, model, context) },
                            onSave = {
                                if (model.savesToDownloads) {
                                    scope.launch { model.saveToDownloads(entry) }
                                } else {
                                    savingEntry = entry.id
                                    try {
                                        folderPicker.launch(files.pickSaveFolder())
                                    } catch (_: ActivityNotFoundException) {
                                        savingEntry = null
                                        model.notice("Not saved", "No app on this device can choose a folder.")
                                    }
                                }
                            },
                            onDelete = {
                                confirmations.ask(
                                    Confirmation(
                                        title = "Delete these files?",
                                        message = "Dropumi's copies of the files from this transfer are deleted. " +
                                            "Copies you saved or shared elsewhere stay there.",
                                        confirmLabel = "Delete",
                                        destructive = true,
                                    ) { scope.launch { model.deleteReceived(entry) } },
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

/** The date chips, "Pick a date", and the direction and status menus, in one row that scrolls sideways. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterChips(filter: TransferFilter, calendar: TransferCalendar, onChange: (TransferFilter) -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("transfers.filters"),
    ) {
        val dates = listOf(
            Triple("All", TransferFilter.DateFilter.All, "all"),
            Triple("Today", TransferFilter.DateFilter.Today, "today"),
            Triple("This week", TransferFilter.DateFilter.Week, "week"),
            Triple("This month", TransferFilter.DateFilter.Month, "month"),
        )
        for ((label, value, tag) in dates) {
            DateChip(label, filter.date == value, "transfers.filter.$tag") { onChange(filter.copy(date = value)) }
        }
        DateChip(
            ScreenText.pickDateChip(filter.date, calendar.locale),
            filter.date is TransferFilter.DateFilter.Day,
            "transfers.filter.pickDate",
        ) { picking = true }
        MenuChip(
            ScreenText.directionChip(filter.direction),
            active = filter.direction != TransferFilter.DirectionFilter.ALL,
            options = TransferFilter.DirectionFilter.entries,
            current = filter.direction,
            optionLabel = ScreenText::directionOption,
            tag = "transfers.filter.direction",
        ) { onChange(filter.copy(direction = it)) }
        MenuChip(
            ScreenText.statusChip(filter.status),
            active = filter.status != TransferFilter.StatusFilter.ALL,
            options = TransferFilter.StatusFilter.entries,
            current = filter.status,
            optionLabel = ScreenText::statusOption,
            tag = "transfers.filter.status",
        ) { onChange(filter.copy(status = it)) }
    }
    if (picking) {
        // The Material date picker works in UTC days.
        val today = calendar.day(System.currentTimeMillis())
        val initial = (filter.date as? TransferFilter.DateFilter.Day)?.date ?: today
        val lastSelectable = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis < lastSelectable
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { ms ->
                            val day = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                            onChange(filter.copy(date = TransferFilter.DateFilter.Day(day)))
                        }
                        picking = false
                    },
                    modifier = Modifier.testTag("transfers.datePicker.ok"),
                ) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { picking = false }) { Text("Cancel") }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }
}

/** A date chip: one of them is selected at a time. */
@Composable
private fun DateChip(label: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    val c = DS.colors
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = DSType.smallButton) },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = c.surface,
            labelColor = c.textPrimary,
            selectedContainerColor = c.accentSoft,
            selectedLabelColor = c.accentText,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = c.textSecondary,
            selectedBorderColor = c.accentSoft,
        ),
        modifier = Modifier
            .semantics { stateDescription = if (selected) "Selected" else "Not selected" }
            .testTag(tag),
    )
}

/** A chip that opens a menu of [options]; it reads as the current choice. */
@Composable
private fun <T> MenuChip(
    label: String,
    active: Boolean,
    options: List<T>,
    current: T,
    optionLabel: (T) -> String,
    tag: String,
    onPick: (T) -> Unit,
) {
    val c = DS.colors
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = active,
            onClick = { open = true },
            label = { Text(label, style = DSType.smallButton) },
            trailingIcon = {
                Icon(painterResource(DSIcons.chevron), contentDescription = null, modifier = Modifier.size(16.dp).rotate(90f))
            },
            colors = FilterChipDefaults.filterChipColors(
                containerColor = c.surface,
                labelColor = c.textPrimary,
                iconColor = c.textSecondary,
                selectedContainerColor = c.accentSoft,
                selectedLabelColor = c.accentText,
                selectedTrailingIconColor = c.accentText,
            ),
            border = FilterChipDefaults.filterChipBorder(
                enabled = true,
                selected = active,
                borderColor = c.textSecondary,
                selectedBorderColor = c.accentSoft,
            ),
            modifier = Modifier
                .semantics {
                    role = Role.DropdownList
                    stateDescription = if (open) "Menu shown" else "Menu hidden"
                }
                .testTag(tag),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = c.surface) {
            for (option in options) {
                val chosen = option == current
                DropdownMenuItem(
                    text = { Text(optionLabel(option), style = DSType.body, color = c.textPrimary) },
                    onClick = {
                        open = false
                        onPick(option)
                    },
                    trailingIcon = if (chosen) {
                        { Icon(painterResource(DSIcons.check), contentDescription = null, tint = c.accentText, modifier = Modifier.size(18.dp)) }
                    } else {
                        null
                    },
                    modifier = Modifier.semantics { selected = chosen }.testTag("$tag.${optionLabel(option)}"),
                )
            }
        }
    }
}

/** History, but none matches the filters. */
@Composable
private fun NoMatch(onClear: () -> Unit) {
    val c = DS.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth().padding(24.dp).testTag("transfers.noMatch"),
    ) {
        Text("No transfers match", style = DSType.rowTitle, color = c.textPrimary, textAlign = TextAlign.Center)
        SoftPill("Clear filters", onClear, modifier = Modifier.testTag("transfers.clearFilters"))
    }
}

private fun open(files: ReceivedFileActions, savedAs: String, model: AppModel, context: Context) {
    val intent = files.open(savedAs)
    if (intent == null) {
        model.notice("Can't open", "This file is no longer in Dropumi.")
        return
    }
    start(context, intent, model, "No app on this device can open this file. Share it or save it instead.")
}

private fun share(files: ReceivedFileActions, entry: HistoryEntry, model: AppModel, context: Context) {
    val intent = files.share(entry.savedAs)
    if (intent == null) {
        model.notice("Can't share", "These files are no longer in Dropumi.")
        return
    }
    start(context, intent, model, "No app on this device can take these files.")
}

/** The system's notification settings for Dropumi (API 26+). */
private fun openNotificationSettings(context: Context, model: AppModel) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    start(context, intent, model, "Open the system settings and allow notifications for Dropumi there.")
}

/** Asks to allow notifications, so progress shows after the user leaves. Never over a prompt: it is part of Transfers. */
@Composable
private fun NotificationsCard(onAllow: () -> Unit, onDismiss: () -> Unit) {
    val c = DS.colors
    DSCard(modifier = Modifier.testTag("transfers.notifications")) {
        Text(ScreenText.NOTIFICATIONS_CARD, style = DSType.body, color = c.textPrimary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SoftPill("Allow", onAllow, modifier = Modifier.testTag("transfers.notifications.allow"))
            LinkButton("Not now", onDismiss, modifier = Modifier.testTag("transfers.notifications.dismiss"))
        }
    }
}

private fun start(context: Context, intent: Intent, model: AppModel, failure: String) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        model.notice("Nothing to open it with", failure)
    }
}

/** One running transfer. [mayPause]: the transfer service was refused, so it may pause in the background. */
@Composable
fun TransferCard(record: TransferRecord, mayPause: Boolean = false, onCancel: () -> Unit) {
    val c = DS.colors
    val shape = RoundedCornerShape(DSMetrics.cardRadius)
    val large = largeText()
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.surface)
            .border(1.dp, c.border, shape)
            .padding(16.dp)
            .testTag("transfer.card"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FileTile(record.fileNames.firstOrNull().orEmpty())
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(
                    ScreenText.transferTitle(record),
                    style = DSType.rowTitle,
                    color = c.textPrimary,
                    maxLines = if (large) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(ScreenText.transferPeerLine(record), style = DSType.meta, color = c.textSecondary)
            }
            IconAction(DSIcons.close, "Cancel", onCancel, modifier = Modifier.testTag("transfer.cancel"))
        }
        DSProgressBar(record.fraction)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
            Text(ScreenText.transferStatus(record), style = DSType.meta, color = c.textSecondary, modifier = Modifier.weight(1f))
            Text(ScreenText.transferRate(record), style = DSType.smallButton, color = c.accentText)
        }
        if (mayPause) {
            Text(
                ScreenText.TRANSFER_MAY_PAUSE,
                style = DSType.meta,
                color = c.textSecondary,
                modifier = Modifier.testTag("transfer.mayPause"),
            )
        }
    }
}

/** One finished transfer; received files get Open, Share, Save and Delete. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryRow(
    entry: HistoryEntry,
    onOpen: (String, Context) -> Unit,
    onShare: (Context) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = DS.colors
    val context = LocalContext.current
    val received = !entry.outgoing && entry.savedAs.isNotEmpty()
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    Column {
        DSRow(
            title = ScreenText.historyTitle(entry),
            subtitle = ScreenText.historySubtitle(entry),
            onClick = if (received) ({ expanded = !expanded }) else null,
            leading = { FileTile(entry.fileNames.firstOrNull().orEmpty(), muted = true) },
            modifier = Modifier
                .semantics { if (received) stateDescription = if (expanded) "Actions shown" else "Tap for actions" }
                .testTag("history.row"),
        ) {
            val (icon, tint) = when (entry.outcome) {
                HistoryEntry.Outcome.COMPLETED -> DSIcons.check to c.success
                HistoryEntry.Outcome.PARTIAL -> DSIcons.partial to c.danger
                else -> DSIcons.failed to c.textSecondary
            }
            Icon(
                painterResource(icon),
                contentDescription = ScreenText.outcomeLabel(entry.outcome),
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
        }
        if (received && expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(start = 58.dp, top = 8.dp, bottom = 12.dp)) {
                if (entry.savedAs.size > 1) {
                    for (name in entry.savedAs) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button, onClickLabel = "Open") { onOpen(name, context) },
                        ) {
                            Text(name, style = DSType.body, color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("Open", style = DSType.smallButton, color = c.accentText, modifier = Modifier.padding(horizontal = 12.dp))
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (entry.savedAs.size == 1) SoftPill("Open", { onOpen(entry.savedAs.first(), context) }, modifier = Modifier.testTag("history.open"))
                    SoftPill("Share", { onShare(context) }, modifier = Modifier.testTag("history.share"))
                    SoftPill(
                        if (LocalModel.current.savesToDownloads) "Save to Downloads" else "Save to…",
                        onSave,
                        modifier = Modifier.testTag("history.save"),
                    )
                    SoftPill("Delete", onDelete, modifier = Modifier.testTag("history.delete"))
                }
            }
        }
    }
}
