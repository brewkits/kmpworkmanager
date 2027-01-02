package dev.brewkits.kmpworkmanager.sample.logs

import dev.brewkits.kmpworkmanager.utils.CustomLogger
import dev.brewkits.kmpworkmanager.utils.Logger as EngineLogger
import dev.brewkits.kmpworkmanager.sample.utils.Logger as SampleLogger

/**
 * Bridges internal [EngineLogger] events from `:kmpworker` and `:kmpworker-http`
 * directly into the sample app's [LogStore] so live engine, queue, and HTTP worker
 * diagnostics appear in the Logs tab on both Android and iOS.
 */
object SampleCustomLogger : CustomLogger {
    override fun log(
        level: EngineLogger.Level,
        tag: String,
        message: String,
        throwable: Throwable?
    ) {
        when (level) {
            EngineLogger.Level.VERBOSE,
            EngineLogger.Level.DEBUG_LEVEL -> SampleLogger.d(tag, message, throwable)
            EngineLogger.Level.INFO -> SampleLogger.i(tag, message, throwable)
            EngineLogger.Level.WARN -> SampleLogger.w(tag, message, throwable)
            EngineLogger.Level.ERROR -> SampleLogger.e(tag, message, throwable)
        }
    }
}
