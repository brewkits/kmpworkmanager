package dev.brewkits.kmpworkmanager.sample

import android.app.Application
import android.content.Context
import dev.brewkits.demo.background.data.DemoAlarmReceiver
import dev.brewkits.kmpworkmanager.KmpWorkManager
import dev.brewkits.kmpworkmanager.KmpWorkManagerConfig
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker
import dev.brewkits.kmpworkmanager.background.domain.AndroidWorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.background.data.NativeTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.sample.background.FlakyOnceWorker
import dev.brewkits.kmpworkmanager.sample.background.OutboxWorker
import dev.brewkits.kmpworkmanager.sample.background.WorkerTypes
import dev.brewkits.kmpworkmanager.sample.debug.AndroidDebugSource
import dev.brewkits.kmpworkmanager.sample.debug.DebugSource
import dev.brewkits.kmpworkmanager.sample.di.initKoin
import dev.brewkits.kmpworkmanager.background.domain.TelemetryHook
import dev.brewkits.kmpworkmanager.sample.logs.SampleCustomLogger
import dev.brewkits.kmpworkmanager.sample.stats.TaskStatsManager
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.sample.background.workers.AnalyticsAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.BatchUploadAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.CleanupAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.DatabaseAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.HeavyProcessingAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.ImageProcessingAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.LocationSyncAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.NetworkRetryAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.SyncAndroidWorker
import dev.brewkits.kmpworkmanager.sample.background.workers.UploadAndroidWorker
import dev.brewkits.kmpworkmanager.workers.BuiltinWorkerRegistry
import dev.brewkits.kmpworkmanager.workers.HttpWorkerRegistry
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.dsl.module

/**
 * Wraps a common [Worker] into an [AndroidWorker] to bridge the type gap.
 * Built-in workers implement the common [Worker] interface, while [AndroidWorkerFactory]
 * requires [AndroidWorker] implementations.
 */
private class WrapperWorker(private val delegate: Worker) : AndroidWorker {
    override suspend fun doWork(input: String?, env: WorkerEnvironment): WorkerResult = delegate.doWork(input, env)

    override fun close() = delegate.close()
}

/** Shows a notification for an exact alarm. The default receiver runs the worker of the task instead. */
private class DemoTaskScheduler(context: Context) : NativeTaskScheduler(context) {
    override fun getAlarmReceiverClass() = DemoAlarmReceiver::class.java
}

/**
 * Worker factory for the Demo App.
 * Checks built-in workers first, then falls back to sample-specific worker names.
 */
class DemoWorkerFactory : AndroidWorkerFactory {
    override fun createWorker(workerClassName: String): AndroidWorker? {
        // 1. Built-in library workers: Ktor HTTP workers (kmpworker-http) then core built-ins.
        val builtinWorker = HttpWorkerRegistry.createWorker(workerClassName)
            ?: BuiltinWorkerRegistry.createWorker(workerClassName)
        if (builtinWorker != null) return WrapperWorker(builtinWorker)

        // 2. Sample app workers — mapped by FQN (as defined in WorkerTypes)
        when (workerClassName) {
            WorkerTypes.OUTBOX_WORKER -> return WrapperWorker(OutboxWorker())
            WorkerTypes.FLAKY_ONCE_WORKER -> return WrapperWorker(FlakyOnceWorker())
        }

        return when (workerClassName) {
            "dev.brewkits.kmpworkmanager.sample.background.workers.SyncWorker" -> SyncAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.UploadWorker" -> UploadAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.HeavyProcessingWorker" -> HeavyProcessingAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.DatabaseWorker" -> DatabaseAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.NetworkRetryWorker" -> NetworkRetryAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.ImageProcessingWorker" -> ImageProcessingAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.LocationSyncWorker" -> LocationSyncAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.CleanupWorker" -> CleanupAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.BatchUploadWorker" -> BatchUploadAndroidWorker()
            "dev.brewkits.kmpworkmanager.sample.background.workers.AnalyticsWorker" -> AnalyticsAndroidWorker()
            else -> null
        }
    }
}

/**
 * The main Application class for Android.
 * Responsible for initializing the library and Koin.
 */
class KMPWorkManagerApp : Application() {
    override fun onCreate() {
        super.onCreate()

        // Initialize the library's isolated Koin context with a factory that can create
        // both built-in workers (HttpUploadWorker, HttpDownloadWorker, etc.) and sample workers.
        KmpWorkManager.initialize(
            context = this,
            workerFactory = DemoWorkerFactory(),
            config = KmpWorkManagerConfig(
                logLevel = Logger.Level.DEBUG_LEVEL,
                customLogger = SampleCustomLogger,
                telemetryHook = TaskStatsManager.asTelemetryHook(object : TelemetryHook {
                    override fun onTaskScheduled(event: TelemetryHook.TaskScheduledEvent) {
                        Logger.d("DEMO_TELEMETRY", "📅 Task scheduled: ${event.taskName} type=${event.triggerType} initialDelay=${event.initialDelayMs}ms")
                    }
                    override fun onTaskStarted(event: TelemetryHook.TaskStartedEvent) {
                        Logger.d("DEMO_TELEMETRY", "▶ Task started: ${event.taskName} chain=${event.chainId} step=${event.stepIndex}")
                    }
                    override fun onTaskCompleted(event: TelemetryHook.TaskCompletedEvent) {
                        Logger.d("DEMO_TELEMETRY", "✅ Task completed: ${event.taskName} success=${event.success} duration=${event.durationMs}ms")
                    }
                    override fun onTaskFailed(event: TelemetryHook.TaskFailedEvent) {
                        Logger.w("DEMO_TELEMETRY", "❌ Task failed: ${event.taskName} error=${event.error} retry=${event.retryCount}")
                    }
                    override fun onChainCompleted(event: TelemetryHook.ChainCompletedEvent) {
                        Logger.d("DEMO_TELEMETRY", "🏁 Chain completed: ${event.chainId} steps=${event.totalSteps} duration=${event.durationMs}ms")
                    }
                    override fun onChainFailed(event: TelemetryHook.ChainFailedEvent) {
                        Logger.w("DEMO_TELEMETRY", "💥 Chain failed: ${event.chainId} step=${event.failedStep} willRetry=${event.willRetry}")
                    }
                    override fun onChainSkipped(event: TelemetryHook.ChainSkippedEvent) {
                        Logger.d("DEMO_TELEMETRY", "⏭ Chain skipped: ${event.chainId} reason=${event.reason}")
                    }
                })
            )
        )

        val androidModule = module {
            single<BackgroundTaskScheduler> { DemoTaskScheduler(androidContext()) }
            single<DebugSource> { AndroidDebugSource(androidContext()) }
            single<AndroidWorkerFactory> { DemoWorkerFactory() }
        }

        initKoin {
            androidLogger()
            androidContext(this@KMPWorkManagerApp)
            modules(androidModule)
        }
    }
}
