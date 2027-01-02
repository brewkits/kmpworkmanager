package dev.brewkits.kmpworkmanager.sample

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.brewkits.kmpworkmanager.background.data.TaskIds
import dev.brewkits.kmpworkmanager.sample.background.WorkerTypes
import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.TaskEventBus
import dev.brewkits.kmpworkmanager.sample.stats.TaskStatsManager
import dev.brewkits.kmpworkmanager.background.domain.TaskCompletionEvent
import dev.brewkits.kmpworkmanager.background.domain.ScheduleResult
import dev.brewkits.kmpworkmanager.sample.debug.DebugScreen
import dev.brewkits.kmpworkmanager.sample.push.FakePushNotificationHandler
import dev.brewkits.kmpworkmanager.sample.push.PushNotificationHandler
import dev.brewkits.kmpworkmanager.sample.ui.*
import dev.brewkits.kmpworkmanager.sample.debug.DebugSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import org.jetbrains.compose.ui.tooling.preview.Preview
import org.koin.mp.KoinPlatform.getKoin

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * The main entry point of the application.
 * This composable function is responsible for rendering the entire UI, handling dependencies
 * (via parameters or Koin), and managing core states like permissions.
 *
 * @param scheduler The platform-specific background task scheduler instance.
 * @param pushHandler The platform-specific push notification handler instance.
 */
@OptIn(ExperimentalTime::class, ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun App(
    // Dependencies are injected, defaulting to Koin lookup if not provided (for production code)
    scheduler: BackgroundTaskScheduler = getKoin().get(),
    pushHandler: PushNotificationHandler = getKoin().get(),
    debugSource: DebugSource = getKoin().get()
) {
    // State for holding the status text to be displayed on the UI.
    var statusText by remember { mutableStateOf("Requesting permissions...") }

    // Coroutine scope for launching asynchronous operations from UI events (e.g., button clicks).
    val coroutineScope = rememberCoroutineScope()

    // State for managing notification permission using the platform-specific implementation.
    val notificationPermissionState = rememberNotificationPermissionState { isGranted ->
        statusText =
            if (isGranted) "Notification permission granted." else "Notification permission denied."
    }

    // State for managing exact alarm permission on Android (iOS implementation is a no-op/always true).
    val exactAlarmPermissionState = rememberExactAlarmPermissionState()

    // State for managing the horizontal pager (tab view).
    val pagerState = rememberPagerState(pageCount = { 12 })

    // Snackbar host state for showing toast messages
    val snackbarHostState = remember { SnackbarHostState() }

    // Dashboard stats are fed by TaskStatsManager.asTelemetryHook(), installed at
    // initialization by each platform entry point — not from composition, so nothing is
    // missed while this screen is off-screen.

    // Listen for task completion events and show snackbar
    LaunchedEffect(Unit) {
        TaskEventBus.events.collect { event ->
            snackbarHostState.showSnackbar(
                message = event.message,
                duration = SnackbarDuration.Long
            )
        }
    }

    val systemDark = isSystemInDarkTheme()
    var darkThemeOverride by remember { mutableStateOf<Boolean?>(null) }
    val isDark = darkThemeOverride ?: systemDark

    BrewKitsSampleTheme(darkTheme = isDark) {
        Scaffold(
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                text = "KMP WorkManager",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "v3.5.4 · Unified Android & iOS Engine",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        OutlinedButton(
                            onClick = { darkThemeOverride = !isDark },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = if (isDark) "Light" else "Dark",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }
            },
            snackbarHost = {
                SnackbarHost(hostState = snackbarHostState) { data ->
                    Snackbar(
                        action = {
                            TextButton(onClick = { data.dismiss() }) {
                                Text("Close")
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ) {
                        Text(data.visuals.message)
                    }
                }
            }
        ) { paddingValues ->
        Column(
            Modifier.fillMaxSize()
                .padding(paddingValues)
        ) {
            // Tab bar for navigation - Enhanced with new screens
            PrimaryScrollableTabRow(selectedTabIndex = pagerState.currentPage) {
                Tab(selected = pagerState.currentPage == 0, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(0) } }) { Text("Dashboard", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 1, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(1) } }) { Text("Demos", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 2, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(2) } }) { Text("Tasks", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 3, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(3) } }) { Text("Builder", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 4, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(4) } }) { Text("Chains", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 5, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(5) } }) { Text("Monitor", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 6, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(6) } }) { Text("Logs", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 7, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(7) } }) { Text("Timeline", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 8, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(8) } }) { Text("Alarms", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 9, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(9) } }) { Text("Debug", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 10, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(10) } }) { Text("History", modifier = Modifier.padding(12.dp)) }
                Tab(selected = pagerState.currentPage == 11, onClick = { coroutineScope.launch { pagerState.animateScrollToPage(11) } }) { Text("Permissions", modifier = Modifier.padding(12.dp)) }
            }

            // Horizontal pager to host the different tab screens
            HorizontalPager(state = pagerState) {
                when (it) {
                    0 -> DashboardScreen(
                        onNavigateToScenarios = { coroutineScope.launch { pagerState.animateScrollToPage(1) } },
                        onNavigateToBuilder = { coroutineScope.launch { pagerState.animateScrollToPage(3) } },
                        onNavigateToLogs = { coroutineScope.launch { pagerState.animateScrollToPage(6) } }
                    )
                    1 -> DemoScenariosScreen(scheduler)
                    2 -> TasksTab(scheduler, coroutineScope, statusText, snackbarHostState)
                    3 -> TaskBuilderScreen(scheduler)
                    4 -> TaskChainsTab(scheduler, coroutineScope, snackbarHostState)
                    5 -> LiveMonitorScreen(debugSource, scheduler)
                    6 -> LogViewerScreen()
                    7 -> TimelineScreen()
                    8 -> AlarmsAndPushTab(scheduler, coroutineScope, statusText, exactAlarmPermissionState, snackbarHostState)
                    9 -> DebugScreen()
                    10 -> ExecutionHistoryScreen(scheduler)
                    11 -> PermissionsAndInfoTab(notificationPermissionState, exactAlarmPermissionState)
                }
            }
        }
        }
    }
}

/**
 * Composable for scheduling and managing background tasks (WorkManager/BGTaskScheduler).
 */
@Composable
fun TasksTab(scheduler: BackgroundTaskScheduler, coroutineScope: CoroutineScope, statusText: String, snackbarHostState: SnackbarHostState) {
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("WorkManager / BGTaskScheduler", style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Run a task once", style = MaterialTheme.typography.titleLarge)
                InfoBox("Schedule a task to run once in the future.")
                Spacer(modifier = Modifier.height(16.dp))
                // Button to schedule a regular one-time task
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = TaskIds.ONE_TIME_UPLOAD,
                            trigger = TaskTrigger.OneTime(initialDelayMs = 10.seconds.inWholeMilliseconds),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.UPLOAD_WORKER
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("✅ Background task scheduled! Will run in 10s"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run BG Task in 10s")
                }
                Text("⚙️ Run a one-time background task after 10 seconds.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(16.dp))

                // Button to schedule a heavy/processing task
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = TaskIds.HEAVY_TASK_1,
                            trigger = TaskTrigger.OneTime(initialDelayMs = 5.seconds.inWholeMilliseconds),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.HEAVY_PROCESSING_WORKER,
                            constraints = Constraints(isHeavyTask = true) // Mark as a heavy task for platform
                        )
                        val message = when (result) {
                            ScheduleResult.ACCEPTED -> "⚡ Heavy task scheduled! Will run in 5s"
                            ScheduleResult.DEADLINE_ALREADY_PASSED -> "❌ Deadline already passed!"
                            ScheduleResult.REJECTED_OS_POLICY -> "❌ Task rejected by OS policy"
                            ScheduleResult.THROTTLED -> "⏳ Task throttled, will retry later"
                        }
                        snackbarHostState.showSnackbar(
                            message = message,
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Schedule Heavy Task (30s)")
                }
                Text("⚡ Run a heavy background task (Foreground Service / BGProcessingTask).", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                InfoBox("Note: On Android, a heavy task runs in a foreground service with a notification. On iOS, it asks for a processing task. The system decides when that starts and how long it may run, usually a few minutes.")
                Spacer(modifier = Modifier.height(16.dp))

                // Button to schedule a task with network constraints
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = "network-task",
                            trigger = TaskTrigger.OneTime(initialDelayMs = 5.seconds.inWholeMilliseconds),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.UPLOAD_WORKER,
                            constraints = Constraints(requiresNetwork = true)
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("🌐 Network task scheduled! Will run when connected"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Schedule Task with Network Constraint")
                }
                Text("🌐 Schedule a task that requires a network connection.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                InfoBox("Note: On Android, this uses WorkManager's network constraints. The task will only run when the device has a network connection.\n\nNote: On iOS, the library checks the network before the task runs, and tries again later if there is none.")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Run a task repeatedly", style = MaterialTheme.typography.titleLarge)
                InfoBox("Schedule a task to run periodically in the background.")
                Spacer(modifier = Modifier.height(16.dp))
                // Button to schedule a periodic task
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = TaskIds.PERIODIC_SYNC_TASK,
                            trigger = TaskTrigger.Periodic(intervalMs = 15.minutes.inWholeMilliseconds),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("🔄 Periodic sync scheduled! Will run every 15 min"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Schedule Periodic Sync (15 min)")
                }
                Text("🔄 Schedule a recurring task using BGTaskScheduler/WorkManager.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                InfoBox("Note: Periodic tasks on Android are not exact and may be delayed by Doze mode. The minimum interval is 15 minutes.\n\nNote: Periodic tasks on iOS are not guaranteed to run. The system decides when to run them based on app usage, battery, and network conditions. The minimum interval is not guaranteed.")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Advanced Triggers", style = MaterialTheme.typography.titleLarge)
                InfoBox("The content trigger works on Android only and is rejected on iOS. The other two use system constraints.")
                Spacer(modifier = Modifier.height(16.dp))

                // ContentUri trigger
                Button(onClick = {
                    @OptIn(dev.brewkits.kmpworkmanager.background.domain.AndroidOnly::class)
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = "content-uri-task",
                            trigger = TaskTrigger.ContentUri(
                                uriString = "content://media/external/images/media",
                                triggerForDescendants = true
                            ),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER
                        )
                        val message = when (result) {
                            ScheduleResult.ACCEPTED -> "📸 ContentUri trigger scheduled! Will run when images change"
                            ScheduleResult.DEADLINE_ALREADY_PASSED -> "❌ Deadline already passed!"
                            ScheduleResult.REJECTED_OS_POLICY -> "❌ ContentUri not supported on this platform (Android only)"
                            ScheduleResult.THROTTLED -> "⏳ Task throttled, will retry later"
                        }
                        snackbarHostState.showSnackbar(
                            message = message,
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Monitor Image Content Changes")
                }
                Text("📸 Triggers when MediaStore images change.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(8.dp))

                // BatteryOkay trigger
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = "battery-okay-task",
                            trigger = TaskTrigger.OneTime(),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER,
                            constraints = Constraints(
                                systemConstraints = setOf(
                                    dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.REQUIRE_BATTERY_NOT_LOW
                                )
                            )
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("🔋 BatteryOkay trigger scheduled! Will run when battery is not low"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run When Battery Is Okay")
                }
                Text("🔋 Only runs when battery is not low.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(8.dp))

                // DeviceIdle trigger
                Button(onClick = {
                    coroutineScope.launch {
                        val result = scheduler.enqueue(
                            id = "device-idle-task",
                            trigger = TaskTrigger.OneTime(),
                            workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.HEAVY_PROCESSING_WORKER,
                            constraints = Constraints(
                                isHeavyTask = true,
                                systemConstraints = setOf(
                                    dev.brewkits.kmpworkmanager.background.domain.SystemConstraint.DEVICE_IDLE
                                )
                            )
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("💤 DeviceIdle trigger scheduled! Will run when device is idle"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run When Device Is Idle")
                }
                Text("💤 Only runs when device is idle (screen off, not moving).", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(8.dp))

                InfoBox("Note: On Android, the content trigger fires when an image is added or changed. The others are normal tasks that wait for the battery level or an idle device.\n\nNote: On iOS, the content trigger returns REJECTED_OS_POLICY. The battery constraint waits while Low Power Mode is on, and the idle constraint is ignored.")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Task Management", style = MaterialTheme.typography.titleLarge)
                InfoBox("Cancel scheduled tasks or clear all pending work.")
                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Cancel specific task
                    Button(
                        onClick = {
                            coroutineScope.launch {
                                scheduler.cancel(TaskIds.ONE_TIME_UPLOAD)
                                snackbarHostState.showSnackbar(
                                    message = "🚫 Cancelled ONE_TIME_UPLOAD task",
                                    duration = SnackbarDuration.Short
                                )
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel Upload Task", style = MaterialTheme.typography.bodySmall)
                    }

                    // Cancel periodic task
                    Button(
                        onClick = {
                            coroutineScope.launch {
                                scheduler.cancel(TaskIds.PERIODIC_SYNC_TASK)
                                snackbarHostState.showSnackbar(
                                    message = "🚫 Cancelled PERIODIC_SYNC task",
                                    duration = SnackbarDuration.Short
                                )
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel Periodic", style = MaterialTheme.typography.bodySmall)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Cancel all tasks
                Button(
                    onClick = {
                        coroutineScope.launch {
                            scheduler.cancelAll()
                            snackbarHostState.showSnackbar(
                                message = "🚫 All tasks cancelled!",
                                duration = SnackbarDuration.Short
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Cancel All Tasks")
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text("⚠️ Cancel specific tasks by ID or clear all pending work.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

/**
 * Composable for demonstrating task chaining functionality.
 */
@Composable
fun TaskChainsTab(scheduler: BackgroundTaskScheduler, coroutineScope: CoroutineScope, snackbarHostState: SnackbarHostState) {
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Task Chains", style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Sequential & Parallel Task Execution", style = MaterialTheme.typography.titleLarge)
                InfoBox("Task chains allow you to execute multiple tasks in sequence or in parallel. This is useful for complex workflows that require multiple steps.")
                Spacer(modifier = Modifier.height(16.dp))

                // Example 1: Simple Sequential Chain
                Button(onClick = {
                    coroutineScope.launch {
                        scheduler.beginWith(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER))
                            .then(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.UPLOAD_WORKER))
                            .then(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER, inputJson = "{\"status\":\"complete\"}"))
                            .enqueue()
                        snackbarHostState.showSnackbar(
                            message = "🔗 Sequential chain started!",
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run Sequential Chain")
                }
                Text("🔗 Execute: Sync → Upload → Sync", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(16.dp))

                // Example 2: Sequential + Parallel Chain
                Button(onClick = {
                    coroutineScope.launch {
                        scheduler.beginWith(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER))
                            .then(
                                listOf(
                                    TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.UPLOAD_WORKER),
                                    TaskRequest(
                                        workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.HEAVY_PROCESSING_WORKER,
                                        constraints = Constraints(isHeavyTask = true)
                                    )
                                )
                            )
                            .then(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER, inputJson = "{\"status\":\"complete\"}"))
                            .enqueue()
                        snackbarHostState.showSnackbar(
                            message = "🔀 Mixed chain started! Running parallel tasks...",
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run Mixed Chain")
                }
                Text("🔀 Execute: Sync → (Upload ∥ Heavy Processing) → Sync", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                InfoBox("This chain starts with a sync, then runs upload and heavy processing in parallel, and finishes with another sync.")
                Spacer(modifier = Modifier.height(16.dp))

                // Example 3: Parallel Start Chain
                Button(onClick = {
                    coroutineScope.launch {
                        scheduler.beginWith(
                            listOf(
                                TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER),
                                TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.UPLOAD_WORKER)
                            )
                        )
                            .then(TaskRequest(workerClassName = dev.brewkits.kmpworkmanager.sample.background.WorkerTypes.SYNC_WORKER, inputJson = "{\"status\":\"done\"}"))
                            .enqueue()
                        snackbarHostState.showSnackbar(
                            message = "⚡ Parallel start chain launched!",
                            duration = SnackbarDuration.Short
                        )
                    }
                }) {
                    Text("Run Parallel Start Chain")
                }
                Text("⚡ Execute: (Sync ∥ Upload) → Sync", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(modifier = Modifier.height(16.dp))

                InfoBox("Note on Android: Task chains use WorkManager's continuation API. Tasks in parallel groups run concurrently.\n\nNote on iOS: Task chains are stored in files. A special chain executor task processes them step by step. Parallel tasks within a step are executed using coroutines.")
            }
        }
    }
}

/**
 * Composable for scheduling exact alarms/reminders (AlarmManager/UserNotifications) and Push Notifications info.
 */
@OptIn(ExperimentalTime::class)
@Composable
fun AlarmsAndPushTab(scheduler: BackgroundTaskScheduler, coroutineScope: CoroutineScope, statusText: String, exactAlarmPermissionState: ExactAlarmPermissionState, snackbarHostState: SnackbarHostState) {
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("AlarmManager / UserNotifications", style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.height(8.dp))
                // Button to schedule an exact alarm (enabled only if permission is granted)
                Button(onClick = {
                    coroutineScope.launch {
                        // Calculate time 10 seconds from now
                        val reminderTime = Clock.System.now().plus(10.seconds).toEpochMilliseconds()
                        val result = scheduler.enqueue(
                            id = TaskIds.EXACT_REMINDER,
                            trigger = TaskTrigger.Exact(atEpochMillis = reminderTime),
                            workerClassName = "Reminder"
                        )
                        snackbarHostState.showSnackbar(
                            message = result.messageOr("⏰ Reminder set! Will notify in 10s"),
                            duration = SnackbarDuration.Short
                        )
                    }
                }, enabled = exactAlarmPermissionState.hasPermission) {
                    Text("Schedule Reminder in 10s")
                }
                Text("⏰ Set an exact alarm/notification.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                InfoBox("Note: On Android 14+, the user has to grant the permission SCHEDULE_EXACT_ALARM first. Without it the reminder is rejected.\n\nNote: Exact alarms on iOS are scheduled as local notifications. The app is not guaranteed to be woken up to run code at the exact time.")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Push Notifications", style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "When a silent push is received, the app will schedule a background task to run after 5 seconds. " +
                            "When the task is completed, it will show a local notification.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                InfoBox("To test on Android, send a push notification to the app while it's in the background. You need a Firebase project for it. A broadcast from `adb` is refused, as only the system may send one.\n\nTo test on iOS, send a silent push notification to the simulator using the `xcrun simctl push` command. Make sure the `push.apns` file contains `\"content-available\": 1`.")
            }
        }
    }
}

/**
 * Composable for displaying current permission states and providing grant buttons.
 */
@Composable
fun PermissionsAndInfoTab(notificationPermissionState: NotificationPermissionState, exactAlarmPermissionState: ExactAlarmPermissionState) {
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Permissions", style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.height(8.dp))
                // Notification Permission UI
                if (notificationPermissionState.shouldShowRequest) {
                    Button(onClick = notificationPermissionState.requestPermission) {
                        Text("Grant Notification Permission")
                    }
                    Text("Notification permission is required to show notifications.", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                    Spacer(modifier = Modifier.height(8.dp))
                } else {
                    Text("Notification permission has been granted.", style = MaterialTheme.typography.bodyMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                }
                // Exact Alarm Permission UI
                if (exactAlarmPermissionState.shouldShowRequest) {
                    Button(onClick = exactAlarmPermissionState.requestPermission) {
                        Text("Grant Exact Alarm Permission")
                    }
                    Text("Exact reminders require a special permission on Android 12+.", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                } else {
                    Text("Exact alarm permission has been granted.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * A utility composable to display informational notes with a distinct styling.
 */
@OptIn(ExperimentalTime::class)
@Composable
fun InfoBox(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * Preview composable for the App, using fake schedulers for safe rendering.
 */
@Preview
@Composable
fun AppPreview() {
    App(
        scheduler = FakeBackgroundTaskScheduler(),
        pushHandler = FakePushNotificationHandler(),
        debugSource = object : DebugSource {
            override suspend fun getTasks() = emptyList<dev.brewkits.kmpworkmanager.sample.debug.DebugTaskInfo>()
        }
    )
}

/** [accepted], or why the task will not run. */
fun ScheduleResult.messageOr(accepted: String): String = when (this) {
    ScheduleResult.ACCEPTED -> accepted
    ScheduleResult.DEADLINE_ALREADY_PASSED -> "❌ Deadline already passed!"
    ScheduleResult.REJECTED_OS_POLICY -> "❌ Task rejected by OS policy"
    ScheduleResult.THROTTLED -> "❌ Too many pending tasks"
}
