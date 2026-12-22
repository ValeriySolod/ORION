package com.orion.hometheater.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.sources.ScanInterval
import com.orion.hometheater.sources.ScanStatus
import com.orion.hometheater.sources.SourceScans
import com.orion.scanner.ContentKind
import com.orion.scanner.ScanMode
import com.orion.scanner.ScanProblem
import com.orion.scanner.ScanTrigger
import java.util.UUID

@OptIn(ExperimentalTvMaterial3Api::class)
internal fun LazyListScope.scanControls(
    scans: SourceScans,
    id: UUID,
    status: ScanStatus?,
    network: Boolean,
    withPermission: (() -> Unit) -> Unit = { it() },
) {
    val active = status is ScanStatus.Queued || status is ScanStatus.Running
    item("scan-start") {
        Button(onClick = {
            if (active) scans.cancel(id)
            else withPermission { scans.start(id, network, ScanMode.INCREMENTAL, ScanTrigger.MANUAL) }
        }) {
            Text(stringResource(if (active) R.string.scan_cancel else R.string.scan_start))
        }
    }
    item("scan-full") {
        Button(enabled = !active, onClick = {
            withPermission { scans.start(id, network, ScanMode.FULL, ScanTrigger.MANUAL) }
        }) { Text(stringResource(R.string.scan_full)) }
    }
    item("scan-schedule") {
        var interval by remember(id) { mutableStateOf(scans.schedules.interval(id)) }
        var failed by remember(id) { mutableStateOf(false) }
        Button(onClick = {
            val next = ScanInterval.entries[(interval.ordinal + 1) % ScanInterval.entries.size]
            val update = {
                failed = !scans.schedules.set(id, next, network)
                if (!failed) interval = next
            }
            if (next == ScanInterval.OFF) update() else withPermission(update)
        }) {
            Text(stringResource(R.string.scan_schedule, stringResource(interval.title())))
        }
        if (failed) Text(stringResource(R.string.scan_schedule_error), color = MaterialTheme.colorScheme.error)
    }
    if (status != null) item("scan-status") { StatusText(status) }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StatusText(status: ScanStatus) {
    when (status) {
        ScanStatus.Queued -> Text(stringResource(R.string.scan_queued))
        ScanStatus.Cancelled -> Text(stringResource(R.string.scan_cancelled))
        ScanStatus.Failed -> Text(stringResource(R.string.scan_failed), color = MaterialTheme.colorScheme.error)
        ScanStatus.StorageUnavailable -> Text(stringResource(R.string.storage_scan_unavailable),
            color = MaterialTheme.colorScheme.error)
        ScanStatus.CatalogConflict -> Text(stringResource(R.string.storage_scan_conflict),
            color = MaterialTheme.colorScheme.error)
        is ScanStatus.Running -> {
            val progress = status.progress
            Text(stringResource(R.string.scan_running, progress.folders, progress.files))
            if (progress.duplicateCandidates > 0) {
                Text(stringResource(R.string.scan_comparing, progress.duplicateCandidatesChecked,
                    progress.duplicateCandidates))
            }
        }
        is ScanStatus.Done -> {
            val issue = status.issue
            if (issue != null) {
                val reason = issue.access?.title() ?: when (issue.problem) {
                    ScanProblem.INVALID_LISTING -> R.string.scan_invalid_listing
                    ScanProblem.CHANGED_DURING_SCAN -> R.string.scan_source_changed
                    ScanProblem.LIMIT -> R.string.scan_limit
                    ScanProblem.ACCESS, ScanProblem.IO -> R.string.scan_failed
                }
                Text(stringResource(R.string.scan_incomplete, status.issueCount, stringResource(reason)),
                    color = MaterialTheme.colorScheme.error)
            } else {
                val mode = stringResource(if (status.mode == ScanMode.FULL) R.string.scan_mode_full
                    else R.string.scan_mode_incremental)
                val trigger = stringResource(if (status.trigger == ScanTrigger.MANUAL) R.string.scan_trigger_manual
                    else R.string.scan_trigger_scheduled)
                Text(stringResource(R.string.scan_completed, mode, trigger))
            }
            Text(stringResource(R.string.scan_examined, status.progress.folders, status.progress.files))
            Text(stringResource(R.string.scan_changes, status.added, status.changed))
            if (issue == null) Text(stringResource(R.string.scan_missing, status.missing))
            Text(stringResource(R.string.scan_duplicates, status.duplicateGroups))
            if (status.deferredDuplicates > 0) {
                Text(stringResource(R.string.scan_duplicate_deferred, status.deferredDuplicates))
            }
            for (kind in ContentKind.entries) {
                Text(stringResource(R.string.scan_category, stringResource(kind.title()), status.categories[kind] ?: 0))
            }

        }
    }
}

private fun ScanInterval.title() = when (this) {
    ScanInterval.OFF -> R.string.scan_interval_off
    ScanInterval.HOURLY -> R.string.scan_interval_hourly
    ScanInterval.DAILY -> R.string.scan_interval_daily
    ScanInterval.WEEKLY -> R.string.scan_interval_weekly
}

private fun ContentKind.title() = when (this) {
    ContentKind.FILM -> R.string.scan_films
    ContentKind.SERIES -> R.string.scan_series
    ContentKind.PERSONAL_VIDEO -> R.string.scan_personal_video
    ContentKind.MUSIC -> R.string.source_music
    ContentKind.PHOTO -> R.string.source_photo
}
