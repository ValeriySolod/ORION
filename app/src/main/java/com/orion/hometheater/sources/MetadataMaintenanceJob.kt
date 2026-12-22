package com.orion.hometheater.sources

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun scheduleMetadataMaintenance(context: Context) {
    val scheduler = context.getSystemService(JobScheduler::class.java)
    val jobId = 31100
    if (scheduler.getPendingJob(jobId) != null) return
    val job = JobInfo.Builder(jobId, ComponentName(context, MetadataMaintenanceJob::class.java))
        .setPeriodic(15 * 60_000L)
        .setPersisted(true)
        .build()
    runCatching { scheduler.schedule(job) }
}

class MetadataMaintenanceJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Main).launch {
            val library = MetadataLibrary.get(applicationContext)
            withTimeoutOrNull(20_000L) { library.central.status.first { it != StorageStatus.CONNECTING } }
            library.maintainTmdb()
            work = null
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        return false
    }

    override fun onDestroy() {
        work?.cancel()
        super.onDestroy()
    }
}
