package com.sheepskip.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** 历史持久一次性兜底与系统事件短重试；不注册周期任务、不抓树。 */
class BootJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                A11yRestore.tryRecover(applicationContext)
            } catch (_: Exception) {
                // 系统尚未就绪时由开机延时复核或后续系统入口继续恢复。
            } finally {
                params?.let { jobFinished(it, false) }
            }
        }.apply { name = "a11y-recovery-job" }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val PERSISTED_ID = 4101
        private const val RETRY_ID = 4102

        // 仅用户明确停用兜底时使用，服务绑定/应用启动都不取消持久任务。
        fun cancel(context: Context) {
            runCatching {
                context.getSystemService(JobScheduler::class.java)?.apply {
                    cancel(PERSISTED_ID)
                    cancel(RETRY_ID)
                }
            }
        }

        fun schedule(context: Context) = scheduleJob(context, PERSISTED_ID, 15_000L, 120_000L, true)
        fun scheduleRetry(context: Context) = scheduleJob(context, RETRY_ID, 8_000L, 30_000L, false)

        private fun scheduleJob(context: Context, id: Int, latency: Long, deadline: Long, persisted: Boolean) {
            runCatching {
                val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
                if (!A11yRestore.shouldRun(context)) return
                if (scheduler.getPendingJob(id) != null) return
                val job = JobInfo.Builder(id, ComponentName(context, BootJobService::class.java))
                    .setPersisted(persisted).setMinimumLatency(latency).setOverrideDeadline(deadline).build()
                scheduler.schedule(job)
            }
        }
    }
}
