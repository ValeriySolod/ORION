package com.orion.hometheater.sources

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import com.orion.scanner.ScanMode
import com.orion.scanner.ScanTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit

internal enum class ScanInterval(val hours: Long) {
    OFF(0), HOURLY(1), DAILY(24), WEEKLY(168)
}

private const val SOURCE_ID = "source"
private const val INTERVAL = "interval"
private const val NETWORK_SOURCE = "network"

internal class ScanSchedules(context: Context) {
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val component = ComponentName(context, SourceScanJobService::class.java)

    fun interval(id: UUID): ScanInterval = find(id)?.let { job ->
        ScanInterval.entries.firstOrNull { it.name == job.extras.getString(INTERVAL) }
    } ?: ScanInterval.OFF

    fun set(id: UUID, interval: ScanInterval, network: Boolean): Boolean {
        if (interval == ScanInterval.OFF) {
            remove(id)
            return true
        }
        val jobs = scheduler.allPendingJobs
        val existing = jobs.firstOrNull { it.service == component && it.extras.getString(SOURCE_ID) == id.toString() }
        val used = jobs.map(JobInfo::getId).toSet()
        val jobId = existing?.id ?: (31000..31099).firstOrNull { it !in used } ?: return false
        val extras = PersistableBundle().apply {
            putString(SOURCE_ID, id.toString())
            putString(INTERVAL, interval.name)
            putBoolean(NETWORK_SOURCE, network)
        }
        return try {
            val job = JobInfo.Builder(jobId, component)
                .setExtras(extras)
                .setPeriodic(TimeUnit.HOURS.toMillis(interval.hours))
                .setPersisted(true)
                .setRequiredNetworkType(if (network) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE)
                .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        } catch (_: IllegalStateException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun remove(id: UUID) {
        find(id)?.let { scheduler.cancel(it.id) }
    }

    private fun find(id: UUID): JobInfo? = scheduler.allPendingJobs.firstOrNull {
        it.service == component && it.extras.getString(SOURCE_ID) == id.toString()
    }
}

class SourceScanJobService : JobService() {
    private data class Execution(val scan: Job, val completion: Job)
    private val running = mutableMapOf<Int, Execution>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = try {
            UUID.fromString(params.extras.getString(SOURCE_ID) ?: return false)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val scan = SourceScans.get(this).start(id, params.extras.getBoolean(NETWORK_SOURCE),
            ScanMode.INCREMENTAL, ScanTrigger.SCHEDULED) ?: return false
        val completion = CoroutineScope(Dispatchers.Main).launch {
            scan.join()
            running.remove(params.jobId)
            jobFinished(params, false)
        }
        running[params.jobId] = Execution(scan, completion)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.let {
            it.completion.cancel()
            it.scan.cancel()
        }
        return false
    }

    override fun onDestroy() {
        running.values.forEach {
            it.completion.cancel()
            it.scan.cancel()
        }
        running.clear()
        super.onDestroy()
    }
}
