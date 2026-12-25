package dev.brewkits.kmpworkmanager.background.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.brewkits.kmpworkmanager.KmpWorkManagerAndroid
import dev.brewkits.kmpworkmanager.R
import dev.brewkits.kmpworkmanager.background.domain.*
import dev.brewkits.kmpworkmanager.utils.Logger
import dev.brewkits.kmpworkmanager.utils.LogTags
import kotlinx.coroutines.CancellationException

/**
 * Android implementation for "heavy" tasks that run as a foreground service.
 *
 * Difference from [KmpWorker]: calls [setForeground] before starting work, which posts a
 * persistent notification and elevates the process priority. Use this for long-running or
 * network-intensive tasks that must not be deferred by the OS.
 *
 * On API 29+ the foreground service type is explicitly declared in [ForegroundInfo].
 * Android 14 (API 34) made the type mandatory — using the wrong type causes a runtime
 * [android.app.ForegroundServiceStartNotAllowedException]. Override [foregroundServiceType]
 * in your subclass to match your workload. See `docs/ANDROID_FGS_GUIDE.md` for manifest
 * snippets per type.
 */
open class KmpHeavyWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    workerFactory: AndroidWorkerFactory
) : BaseKmpWorker(appContext, workerParams, workerFactory) {

    @Deprecated(
        "Use the constructor that accepts a workerFactory parameter for proper DI support.",
        level = DeprecationLevel.WARNING
    )
    constructor(appContext: Context, workerParams: WorkerParameters) : this(
        appContext,
        workerParams,
        try {
            KmpWorkManagerAndroid.requireRegistry().androidWorkerFactory
        } catch (e: IllegalStateException) {
            throw IllegalStateException(
                "KmpWorkManager not initialized — KmpHeavyWorker cannot start. " +
                "Call KmpWorkManager.initialize() in Application.onCreate() before WorkManager runs, " +
                "or migrate to KmpWorkerFactory for proper constructor injection (see KmpWorkerFactory KDoc).",
                e
            )
        }
    )

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "kmp_heavy_worker_channel"

        /**
         * Base for this worker's foreground-service notification id.
         *
         * It used to be the id itself, shared by every heavy worker in the process. Two
         * concurrent heavy workers therefore posted under the same id: the second replaced
         * the first's notification, and when either finished, `stopForeground` took down the
         * single notification both were relying on — leaving the still-running worker as a
         * foreground service with no visible notification, which is exactly what Android's
         * FGS watchdog kills the process for. WorkManager runs heavy workers concurrently by
         * default, so this needed no unusual configuration to hit.
         */
        private const val NOTIFICATION_ID_BASE = 1001

        /** Keeps derived ids inside a small, predictable band above [NOTIFICATION_ID_BASE]. */
        private const val NOTIFICATION_ID_SPAN = 10_000

        /**
         * The service `androidx.work` declares in its own AAR manifest — every app depending
         * on `work-runtime` merges this into its final manifest automatically, so it's always
         * present with SOME `foregroundServiceType`, never a component the host app authored
         * itself. Used to read the app's actual merged FGS type declaration for diagnostics.
         */
        private const val SYSTEM_FOREGROUND_SERVICE_CLASS = "androidx.work.impl.foreground.SystemForegroundService"

        /**
         * Convenience aliases for the most common FGS types. These are the same integer
         * constants as [ServiceInfo.FOREGROUND_SERVICE_TYPE_*] but exposed here so
         * subclasses do not need a separate `android.content.pm.ServiceInfo` import.
         *
         * Pass one of these to [foregroundServiceType] in your subclass:
         * ```kotlin
         * class VideoUploadWorker(...) : KmpHeavyWorker(...) {
         *     override val foregroundServiceType = FGS_DATA_SYNC   // upload / sync
         * }
         * class ImageProcessingWorker(...) : KmpHeavyWorker(...) {
         *     override val foregroundServiceType = FGS_MEDIA_PROCESSING  // requires API 35
         * }
         * ```
         * **Manifest:** each type requires a matching `<uses-permission>` and
         * `android:foregroundServiceType` on `SystemForegroundService`. See
         * `docs/ANDROID_FGS_GUIDE.md`.
         */
        @JvmField val FGS_DATA_SYNC: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        @JvmField val FGS_MEDIA_PLAYBACK: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        @JvmField val FGS_CAMERA: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA          // API 29+
        @JvmField val FGS_LOCATION: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION       // API 29+
        @JvmField val FGS_CONNECTED_DEVICE: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE // API 29+

        /**
         * [ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING] — Android 15 / API 35.
         *
         * Use for on-device image/video compression, transcoding, or format conversion.
         * Requires `android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING` and
         * `android:foregroundServiceType="mediaProcessing"` in the host manifest. Guard
         * usage with `Build.VERSION.SDK_INT >= 35` to avoid crashes on older devices.
         *
         * **v3.5.0 correctness fix.** This was previously a hand-written `0x1000` (4096)
         * literal, on the rationale that `ServiceInfo` did not expose the constant at the
         * then-current `compileSdk = 34`. The literal was simply the wrong number — the real
         * `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` is `0x2000` (8192), and 4096 is not any
         * publicly-declarable FGS type — so on API 35 `setForeground` threw
         * `ForegroundServiceTypeException` for every worker that used this alias, which
         * [doWork] then reported as a retryable failure, looping until `maxRetries`. The
         * project now builds at `compileSdk = 36`, so the constant is referenced directly
         * and cannot drift again.
         *
         * Deliberately `@JvmField val`, not `const val`, and not only for consistency with
         * the aliases above: a `const val` is inlined into consumer bytecode at *their*
         * compile time, so an app that merely bumped the dependency would have kept using
         * the stale 4096 until it recompiled. A field read picks up the corrected value on
         * a version bump alone. The ABI shape is unchanged either way — both emit
         * `public static final field FGS_MEDIA_PROCESSING I`, so `apiCheck` stays green.
         */
        @JvmField val FGS_MEDIA_PROCESSING: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
    }

    /**
     * Foreground service type passed to [ForegroundInfo] on API 29+.
     *
     * Defaults to [FGS_DATA_SYNC] ([ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC]),
     * which covers HTTP uploads, downloads, and sync workloads.
     *
     * Override in your subclass for camera-specific workloads:
     *
     * | Use case | Type constant | Min API | Permission needed |
     * |---|---|---|---|
     * | Upload / download / sync | `FGS_DATA_SYNC` | 29 | `FOREGROUND_SERVICE_DATA_SYNC` |
     * | Image / video transcoding | `FGS_MEDIA_PROCESSING` | 35 | `FOREGROUND_SERVICE_MEDIA_PROCESSING` |
     * | Audio / video playback | `FGS_MEDIA_PLAYBACK` | 29 | `FOREGROUND_SERVICE_MEDIA_PLAYBACK` |
     * | Camera capture | `FGS_CAMERA` | 29 | `FOREGROUND_SERVICE_CAMERA` |
     * | GPS / geofence | `FGS_LOCATION` | 29 | `FOREGROUND_SERVICE_LOCATION` |
     *
     * See `docs/ANDROID_FGS_GUIDE.md` for ready-to-paste manifest snippets.
     */
    protected open val foregroundServiceType: Int get() = FGS_DATA_SYNC

    override val workerLogTag: String get() = "KmpHeavyWorker"

    override suspend fun doWork(): Result {
        // Diagnostic-only, best-effort read of the manifest's actual declared FGS type(s) for
        // this app. Never throws and never affects control flow on its own — a
        // getServiceInfo() failure (component genuinely absent, PackageManager quirk on a
        // given OEM, …) must not turn a worker that would otherwise succeed into a failure.
        // See docs/ROADMAP.md "Android FGS-type diagnosability" (#82) for why this exists:
        // the pre-fix exception message below named only what THIS worker declared, not
        // what the manifest actually has, and on API 29-33 a mismatch doesn't throw at all
        // (ForegroundServiceTypeException is API 34+) — proactively warn there since
        // nothing else will.
        //
        // `foregroundServiceType` on <service> is an OR-bitmask of possibly several types
        // (docs/ANDROID_FGS_GUIDE.md's own examples declare e.g. "dataSync|camera" so one
        // service backs workers of different types) — so this worker's single declared type
        // must be present as a BIT in the manifest value, not equal to it. `!=` here would
        // false-positive on every multi-type manifest, which is the guide's own recommended
        // pattern, and API < 29 or a manifest that omits foregroundServiceType entirely reads
        // back as `0` (FOREGROUND_SERVICE_TYPE_NONE / "manifest" default) — `0 != anything`
        // would also false-positive on every app that hasn't set a type at all, which is
        // common and not itself a mismatch worth warning about (only a positive, wrong bit is).
        val manifestFgsType = readManifestForegroundServiceType()
        if (manifestFgsType != null && manifestFgsType != 0 && (manifestFgsType and foregroundServiceType) == 0 &&
            Build.VERSION.SDK_INT in Build.VERSION_CODES.Q until Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Logger.w(
                LogTags.WORKER,
                "foregroundServiceType mismatch: worker declares $foregroundServiceType but the " +
                    "manifest's <service android:foregroundServiceType=…> declares $manifestFgsType " +
                    "(a bitmask — this worker's type is not one of the bits set there). " +
                    "On this OS version (API ${Build.VERSION.SDK_INT}, below Android 14) a mismatch " +
                    "does NOT throw — the FGS silently starts with the manifest's type instead of the " +
                    "one this worker expects. See docs/ANDROID_FGS_GUIDE.md.",
            )
        }

        // Handle Android 14+ FGS exceptions gracefully to prevent WorkManager crashes.
        //
        // Both exceptions are treated as RETRYABLE (Result.retry(), honoring
        // Constraints.maxRetries/backoff like any other transient failure) rather than a
        // permanent Result.failure(). A SecurityException from a missing manifest permission
        // IS often permanent (a config problem, not a transient OS condition) — but
        // ForegroundServiceStartNotAllowedException (API 31+), which also surfaces here as
        // an IllegalStateException, is frequently transient: it fires when the app is not in
        // a state allowed to start a foreground service (e.g. backgrounded, Doze), a
        // condition that commonly clears within minutes. Treating either as a permanent
        // Result.failure() — as this used to — killed the rest of the chain on what is often
        // just bad timing, contradicting BaseKmpWorker's own "data loss is the worse failure
        // mode, err on retry" policy for its other catch branches. If the underlying cause
        // truly is a permanent manifest misconfiguration, Constraints.maxRetries still bounds
        // how many times this repeats before the chain gives up.
        try {
            setForeground(createForegroundInfo())
        } catch (e: CancellationException) {
            throw e // Is an IllegalStateException too.
        } catch (e: SecurityException) {
            if (isPeriodic) return doPeriodicWorkInBackground(e)
            Logger.e(
                LogTags.WORKER,
                "Foreground service start denied (SecurityException). " +
                    "Type=$foregroundServiceType requires a matching FOREGROUND_SERVICE_<TYPE> " +
                    "permission in AndroidManifest.xml.${manifestTypeSuffix(manifestFgsType)} " +
                    "Retrying (per Constraints.maxRetries/backoff) in case this is a transient " +
                    "OS-level denial; if the manifest is genuinely missing the permission, " +
                    "retries will exhaust and the task will fail permanently. " +
                    "See docs/ANDROID_FGS_GUIDE.md.",
                e,
            )
            return retryUnlessExhausted(e)
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) and
            // ForegroundServiceTypeException (API 34+) both extend IllegalStateException.
            if (isPeriodic) return doPeriodicWorkInBackground(e)
            Logger.e(
                LogTags.WORKER,
                "Foreground service start not allowed: ${e::class.simpleName} — ${e.message}. " +
                    "This typically means: (a) the host app is in a state where it cannot start " +
                    "an FGS (background-without-special-permission) — often transient — OR (b) the " +
                    "FGS type $foregroundServiceType is not declared on " +
                    "<service android:foregroundServiceType=…> in the manifest — permanent until " +
                    "fixed.${manifestTypeSuffix(manifestFgsType)} Retrying (per " +
                    "Constraints.maxRetries/backoff) since (a) is the more common cause in practice. " +
                    "See docs/ANDROID_FGS_GUIDE.md for type-by-type setup.",
                e,
            )
            return retryUnlessExhausted(e)
        }
        return doWorkInternal()
    }

    private val isPeriodic: Boolean get() = "type-periodic" in tags

    /**
     * A periodic task is due mostly when the app is in the background, from where Android 12 and later
     * rarely allow a foreground service. Without one it still gets the ten minutes of any other worker.
     */
    private suspend fun doPeriodicWorkInBackground(cause: Exception): Result {
        Logger.w(LogTags.WORKER, "No foreground service (${cause.message}): running the periodic task without it")
        return doWorkInternal()
    }

    /**
     * Enforces `maxRetries` for a foreground service that never starts. The worker's own cap is
     * checked in [doWorkInternal], which such a run does not reach, so a manifest mistake used to
     * retry forever whatever the caller had set.
     */
    private suspend fun retryUnlessExhausted(cause: Exception): Result {
        val cap = attemptCapFor(inputData.getInt(NativeTaskScheduler.KEY_MAX_RETRIES, -1))
        if (cap == null || failedAttempts() + 1 < cap) return Result.retry()
        val workerClassName = inputData.getString("workerClassName") ?: this::class.java.simpleName
        Logger.e(LogTags.WORKER, "$workerLogTag retry cap reached for $workerClassName (cap=$cap). Giving up.")
        TaskEventManager.emit(
            TaskCompletionEvent(
                taskName = workerClassName,
                success = false,
                message = "Foreground service could not start: ${cause.message}"
            )
        )
        FreeAttempts.clear(applicationContext, id)
        return Result.failure()
    }

    override suspend fun performWork(workerClassName: String, inputJson: String?): WorkerResult =
        runWorker(workerClassName, inputJson)

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return createForegroundInfo()
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val title = configNotificationTitle
            ?: applicationContext.getString(R.string.kmp_heavy_worker_notification_default_title)
        val content = applicationContext.getString(R.string.kmp_heavy_worker_notification_default_text)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = applicationContext.getString(R.string.kmp_heavy_worker_notification_channel_name)
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(NOTIFICATION_CHANNEL_ID, name, importance)
            val notificationManager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setTicker(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()

        // Derived from the WorkManager work id so concurrent heavy workers do not share one
        // notification. Masking off the sign keeps it positive (Int.MIN_VALUE has no positive
        // absolute value); collisions are possible in principle but need a hash clash between
        // two workers alive at the same moment, rather than being guaranteed as before.
        val notificationId = NOTIFICATION_ID_BASE + ((id.hashCode() and 0x7FFFFFFF) % NOTIFICATION_ID_SPAN)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, foregroundServiceType)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    /**
     * Reads the `android:foregroundServiceType` this app's manifest actually declares for
     * WorkManager's `SystemForegroundService` — via [PackageManager.getServiceInfo], which
     * returns the fully merged manifest, not the source `AndroidManifest.xml` fragment this
     * library or the host app authored in isolation.
     *
     * Best-effort and diagnostic-only: returns `null` on ANY failure (component genuinely
     * absent — shouldn't happen since `androidx.work` declares it, but a `NameNotFoundException`
     * or OEM `PackageManager` quirk must not throw out of `doWork()`) or below API 29, where
     * `ServiceInfo.foregroundServiceType` doesn't exist. Callers must treat `null` as
     * "unknown," never as "zero" or "mismatch."
     */
    private fun readManifestForegroundServiceType(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val component = ComponentName(applicationContext, SYSTEM_FOREGROUND_SERVICE_CLASS)
            val info = applicationContext.packageManager.getServiceInfo(component, PackageManager.GET_SERVICES)
            info.foregroundServiceType
        } catch (e: Exception) {
            Logger.d(LogTags.WORKER, "Could not read manifest foregroundServiceType (non-fatal, diagnostics only): ${e.message}")
            null
        }
    }

    /**
     * Appends the manifest's actual declared type bitmask to a diagnostic message, when
     * known. Note this is a bitmask (possibly several `FOREGROUND_SERVICE_TYPE_*` bits
     * OR'd together on a shared `<service>` — see docs/ANDROID_FGS_GUIDE.md), not
     * necessarily equal to this worker's single [foregroundServiceType].
     */
    private fun manifestTypeSuffix(manifestFgsType: Int?): String =
        if (manifestFgsType != null) " Manifest currently declares type bitmask=$manifestFgsType." else ""
}
