package dev.brewkits.kmpworkmanager.sample.debug

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.kind

/** The tasks and chains that the library knows of. It does not tell their type or worker. */
class IosDebugSource(private val scheduler: BackgroundTaskScheduler) : DebugSource {
    override suspend fun getTasks(): List<DebugTaskInfo> = scheduler.queryTasks().map {
        DebugTaskInfo(id = it.id, type = "Task", status = it.state.kind.name, workerClassName = "N/A")
    }
}
