package com.nayem.liveagent.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.nayem.liveagent.LiveAgentApp
import com.nayem.liveagent.MainActivity
import com.nayem.liveagent.data.PlanStep
import com.nayem.liveagent.service.AgentForegroundService
import com.nayem.liveagent.service.FloatingBubbleService
import com.nayem.liveagent.service.OverlayState
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Worker task lifecycle (v1.3.0). WAITING_CONFIRMATION = paused on a risky step. */
enum class WorkerTaskStatus { QUEUED, RUNNING, WAITING_CONFIRMATION, DONE, FAILED, CANCELLED }

/** One executed step: which path ran, did it work, how long it took (ms). */
data class WorkerStepLog(
    val description: String,
    val path: String, // tool / path taken, e.g. "fast-parse", "intent_app", "a11y_tap"
    val success: Boolean?,
    val durationMs: Long,
    val detail: String,
    val time: Long = System.currentTimeMillis()
)

data class WorkerTask(
    val id: String,
    val instruction: String,
    val source: String, // "voice" | "typed" | "tasks" | "retry"
    val status: WorkerTaskStatus,
    val needsScreen: Boolean,
    val createdAt: Long,
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
    val currentStep: String = "",
    val result: String = "",
    val steps: List<WorkerStepLog> = emptyList()
) {
    val isActive: Boolean
        get() = status == WorkerTaskStatus.QUEUED ||
            status == WorkerTaskStatus.RUNNING ||
            status == WorkerTaskStatus.WAITING_CONFIRMATION

    /** Elapsed run time in ms (0 while queued). */
    fun elapsedMs(now: Long = System.currentTimeMillis()): Long = when {
        startedAt == 0L -> 0L
        finishedAt > 0L -> finishedAt - startedAt
        else -> now - startedAt
    }
}

/** A risky step paused in the queue, waiting for the user's explicit yes/no. */
data class PendingConfirmation(val taskId: String, val instruction: String, val stepDescription: String)

/**
 * TaskEngine — the Worker Agent queue (v1.3.0).
 *
 * "Work fast, answer later": instructions are enqueued and acknowledged
 * immediately; execution happens here, in the background, kept alive by
 * the foreground service while the user uses other apps.
 *
 * Scheduling: screen-control tasks run SERIALLY through one screen worker
 * (there is only one screen — never two screen tasks at once, FIFO).
 * Non-screen tasks (research, file notes, timers) run in parallel with a
 * cap of 3. Fast paths first: FastParser rule plans skip the planner
 * model; intents before accessibility taps; node match before vision
 * (inside ScreenControl). Every step logs its path and duration in ms.
 *
 * Safety: risky steps (send / delete / shell / payment / call) pause the
 * task in WAITING_CONFIRMATION and ask via dialog + notification actions.
 * Nothing risky runs without an explicit yes, every time.
 *
 * Queue + history persist to a JSON file and survive app restart: queued
 * tasks resume; a task that was running when the process died is marked
 * FAILED (interrupted), never silently reported as done.
 */
class TaskEngine(
    private val context: Context,
    private val orchestrator: AgentOrchestrator
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val parallelGate = Semaphore(3)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val confirmDeferreds = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val persistLock = Any()
    private var screenWorkerJob: Job? = null

    private val _tasks = MutableStateFlow<List<WorkerTask>>(emptyList())
    val tasks: StateFlow<List<WorkerTask>> = _tasks

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation

    private val _completions = MutableSharedFlow<WorkerTask>(extraBufferCapacity = 16)
    /** Finished tasks, for the Live tab to speak the result in-call. */
    val completions: SharedFlow<WorkerTask> = _completions

    /** Set by the Live tab; when true, results are spoken in-call instead of notified. */
    @Volatile
    var liveCallActive: Boolean = false

    init {
        loadPersisted()
        // Resume anything that was queued when the process last died.
        _tasks.value.filter { it.status == WorkerTaskStatus.QUEUED }
            .forEach { schedule(it) }
    }

    // ------------------------------------------------------------------ API

    /** Enqueue [instruction] and return immediately. The work happens in background. */
    fun enqueue(instruction: String, source: String): WorkerTask {
        val clean = instruction.trim()
        val task = WorkerTask(
            id = UUID.randomUUID().toString(),
            instruction = clean,
            source = source,
            status = WorkerTaskStatus.QUEUED,
            needsScreen = FastParser.instructionNeedsScreen(clean),
            createdAt = System.currentTimeMillis()
        )
        updateTasks { it + task }
        Log.i(TAG, "Queued [${task.id.take(8)}] screen=${task.needsScreen}: $clean")
        schedule(task)
        return task
    }

    /** Cancel a queued or running task. Returns false when not cancellable. */
    fun cancel(id: String): Boolean {
        val task = _tasks.value.firstOrNull { it.id == id } ?: return false
        if (!task.isActive) return false
        // Unblock a confirmation wait first, then cancel the job.
        confirmDeferreds.remove(id)?.complete(false)
        if (_pendingConfirmation.value?.taskId == id) _pendingConfirmation.value = null
        cancelNotification(confirmNotificationId(id))
        jobs[id]?.cancel()
        if (task.status == WorkerTaskStatus.QUEUED) {
            updateTask(id) {
                it.copy(
                    status = WorkerTaskStatus.CANCELLED,
                    finishedAt = System.currentTimeMillis(),
                    result = "Cancelled while queued"
                )
            }
        }
        // Running tasks mark themselves CANCELLED from execute()'s catch.
        return true
    }

    /** Re-queue a failed/cancelled task's instruction as a fresh task. */
    fun retry(id: String): WorkerTask? {
        val task = _tasks.value.firstOrNull { it.id == id } ?: return null
        if (task.status != WorkerTaskStatus.FAILED &&
            task.status != WorkerTaskStatus.CANCELLED
        ) return null
        return enqueue(task.instruction, "retry")
    }

    /** Move a queued task one place earlier in the queue. */
    fun moveUp(id: String) {
        updateTasks { list ->
            val idx = list.indexOfFirst { it.id == id }
            if (idx <= 0 || list[idx].status != WorkerTaskStatus.QUEUED) return@updateTasks list
            val prevIdx = (idx - 1 downTo 0).firstOrNull {
                list[it].status == WorkerTaskStatus.QUEUED &&
                    list[it].needsScreen == list[idx].needsScreen
            } ?: return@updateTasks list
            val copy = list.toMutableList()
            val tmp = copy[prevIdx]; copy[prevIdx] = copy[idx]; copy[idx] = tmp
            copy
        }
    }

    /** Drop finished (done/failed/cancelled) tasks from the dashboard + disk. */
    fun clearCompleted() {
        updateTasks { list -> list.filter { it.isActive } }
    }

    /** Answer a paused risky-step confirmation (dialog or notification action). */
    fun resolveConfirmation(taskId: String, approved: Boolean) {
        confirmDeferreds.remove(taskId)?.complete(approved)
        if (_pendingConfirmation.value?.taskId == taskId) _pendingConfirmation.value = null
        cancelNotification(confirmNotificationId(taskId))
    }

    fun runningTask(): WorkerTask? = _tasks.value.firstOrNull {
        it.status == WorkerTaskStatus.RUNNING ||
            it.status == WorkerTaskStatus.WAITING_CONFIRMATION
    }

    // ------------------------------------------------------------ scheduling

    private fun schedule(task: WorkerTask) {
        if (task.needsScreen) ensureScreenWorker()
        else {
            val job = scope.launch {
                parallelGate.withPermit {
                    val current = _tasks.value.firstOrNull { it.id == task.id }
                    if (current?.status == WorkerTaskStatus.QUEUED) execute(task.id)
                }
            }
            jobs[task.id] = job
        }
    }

    /** Single serial worker for screen tasks: FIFO, one at a time, always. */
    @Synchronized
    private fun ensureScreenWorker() {
        if (screenWorkerJob?.isActive == true) return
        screenWorkerJob = scope.launch {
            while (true) {
                val next = _tasks.value.firstOrNull {
                    it.status == WorkerTaskStatus.QUEUED && it.needsScreen
                } ?: break
                // Child job so cancelling one task never kills the worker loop.
                val child = async { execute(next.id) }
                jobs[next.id] = child
                try {
                    child.await()
                } catch (_: CancellationException) {
                    // Task cancelled; loop continues with the next queued task.
                } finally {
                    jobs.remove(next.id)
                }
            }
        }
    }

    // ------------------------------------------------------------- execution

    private suspend fun execute(taskId: String) {
        val task = _tasks.value.firstOrNull { it.id == taskId } ?: return
        if (task.status != WorkerTaskStatus.QUEUED) return
        updateTask(taskId) {
            it.copy(status = WorkerTaskStatus.RUNNING, startedAt = System.currentTimeMillis())
        }
        syncForegroundAndBubble()
        try {
            // Fast path first: rule parser skips the planner model entirely.
            val planStart = System.currentTimeMillis()
            val fastPlan = FastParser.parse(task.instruction)
            val plan = fastPlan ?: orchestrator.buildPlan(task.instruction)
            val planMs = System.currentTimeMillis() - planStart
            appendStep(
                taskId,
                WorkerStepLog(
                    description = if (fastPlan != null) "Plan (fast-path rule parser)"
                    else "Plan (keyword routing / planner model)",
                    path = if (fastPlan != null) "fast-parse" else "planner",
                    success = true,
                    durationMs = planMs,
                    detail = "${plan.steps.size} step(s)"
                )
            )
            Log.i(TAG, "[${taskId.take(8)}] plan ${planMs}ms fast=${fastPlan != null} steps=${plan.steps.size}")

            var planApproved: Boolean? = null
            val results = orchestrator.executePlan(
                plan,
                onStep = { _, message ->
                    updateTask(taskId) { it.copy(currentStep = message) }
                    syncForegroundAndBubble()
                },
                confirm = { step ->
                    when {
                        step.risky -> awaitConfirmation(task, step)
                        plan.needsConfirmation && planApproved == null -> {
                            val ok = awaitConfirmation(task, step)
                            planApproved = ok
                            ok
                        }
                        else -> planApproved ?: true
                    }
                },
                onStepResult = { step, result, durationMs ->
                    appendStep(
                        taskId,
                        WorkerStepLog(
                            description = step.description,
                            path = step.tool,
                            success = result.success,
                            durationMs = durationMs,
                            detail = result.detail.take(600)
                        )
                    )
                    Log.i(
                        TAG,
                        "[${taskId.take(8)}] ${step.tool} ${durationMs}ms " +
                            if (result.success) "OK" else "FAILED"
                    )
                }
            )

            val okCount = results.count { it.second.success }
            val allOk = results.isNotEmpty() && okCount == results.size
            val totalMs = System.currentTimeMillis() -
                (_tasks.value.firstOrNull { it.id == taskId }?.startedAt ?: System.currentTimeMillis())
            val detail = results.joinToString("\n") { (step, r) ->
                "- ${step.description}: " +
                    if (r.success) "done" else "failed — ${r.detail.take(300)}"
            }
            val summary = "Task ${if (allOk) "finished" else "finished with failures"}: " +
                "$okCount of ${results.size} steps done in ${totalMs}ms.\n$detail"
            finishTask(taskId, if (allOk) WorkerTaskStatus.DONE else WorkerTaskStatus.FAILED, summary)
        } catch (e: CancellationException) {
            finishTask(taskId, WorkerTaskStatus.CANCELLED, "Cancelled by user")
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Task $taskId failed", e)
            finishTask(taskId, WorkerTaskStatus.FAILED, "Task failed: ${e.message}")
        } finally {
            jobs.remove(taskId)
            syncForegroundAndBubble()
        }
    }

    /**
     * Pause on a risky step until the user explicitly approves or rejects,
     * via the in-app dialog (pendingConfirmation flow) or the notification
     * Approve/Reject actions. No answer = the task stays paused, never runs.
     */
    private suspend fun awaitConfirmation(task: WorkerTask, step: PlanStep): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        confirmDeferreds[task.id] = deferred
        updateTask(task.id) {
            it.copy(
                status = WorkerTaskStatus.WAITING_CONFIRMATION,
                currentStep = "Waiting for your confirmation: ${step.description}"
            )
        }
        _pendingConfirmation.value =
            PendingConfirmation(task.id, task.instruction, step.description)
        postConfirmationNotification(task, step)
        syncForegroundAndBubble()
        val approved = try {
            deferred.await()
        } catch (e: CancellationException) {
            confirmDeferreds.remove(task.id)
            if (_pendingConfirmation.value?.taskId == task.id) {
                _pendingConfirmation.value = null
            }
            cancelNotification(confirmNotificationId(task.id))
            throw e
        }
        updateTask(task.id) {
            if (it.status == WorkerTaskStatus.WAITING_CONFIRMATION) {
                it.copy(status = WorkerTaskStatus.RUNNING, currentStep = step.description)
            } else it
        }
        appendStep(
            task.id,
            WorkerStepLog(
                description = "Confirmation: ${step.description}",
                path = "confirmation",
                success = approved,
                durationMs = 0,
                detail = if (approved) "Approved by user" else "Rejected by user"
            )
        )
        syncForegroundAndBubble()
        return approved
    }

    private fun finishTask(taskId: String, status: WorkerTaskStatus, summary: String) {
        updateTask(taskId) {
            it.copy(
                status = status,
                finishedAt = System.currentTimeMillis(),
                currentStep = "",
                result = summary
            )
        }
        val finished = _tasks.value.firstOrNull { it.id == taskId } ?: return
        // Answer later: in-call speech when the call is live (Live tab
        // collects completions), otherwise a notification. Tasks tab always
        // shows the full result with step timings.
        if (!liveCallActive && status != WorkerTaskStatus.CANCELLED) {
            postResultNotification(finished)
        }
        _completions.tryEmit(finished)
    }

    // ------------------------------------------------- foreground + overlay

    private fun syncForegroundAndBubble() {
        try {
            val active = _tasks.value.filter { it.isActive }
            val running = runningTask()
            if (active.isNotEmpty()) {
                val label = running?.let {
                    "Worker: ${it.currentStep.ifBlank { it.instruction }.take(60)}"
                } ?: "Worker: ${active.size} task(s) queued"
                AgentForegroundService.startWorker(context, label)
                if (OverlayState.isOverlayAllowed(context) && OverlayState.overlayEnabled) {
                    val state = running?.let {
                        "Worker: ${it.instruction.take(40)}"
                    } ?: "Worker: ${active.size} queued"
                    if (FloatingBubbleService.isShowing()) {
                        FloatingBubbleService.updateState(context, state)
                    } else {
                        FloatingBubbleService.start(context, state)
                    }
                }
            } else {
                AgentForegroundService.stopWorker(context)
                if (!liveCallActive) FloatingBubbleService.stop(context)
            }
        } catch (e: Exception) {
            // Background FGS start restrictions etc. must never kill a task.
            Log.w(TAG, "syncForegroundAndBubble failed", e)
        }
    }

    // ------------------------------------------------------------ persistence

    private fun storeFile(): File = File(context.filesDir, "worker_tasks.json")

    private fun loadPersisted() {
        try {
            val file = storeFile()
            if (!file.exists()) return
            val array = JSONArray(file.readText())
            val loaded = mutableListOf<WorkerTask>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val status = try {
                    WorkerTaskStatus.valueOf(o.optString("status", "FAILED"))
                } catch (_: Exception) {
                    WorkerTaskStatus.FAILED
                }
                val stepsArray = o.optJSONArray("steps") ?: JSONArray()
                val steps = (0 until stepsArray.length()).mapNotNull { j ->
                    val s = stepsArray.optJSONObject(j) ?: return@mapNotNull null
                    WorkerStepLog(
                        description = s.optString("description"),
                        path = s.optString("path"),
                        success = if (s.isNull("success")) null else s.optBoolean("success"),
                        durationMs = s.optLong("durationMs"),
                        detail = s.optString("detail"),
                        time = s.optLong("time")
                    )
                }
                var task = WorkerTask(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    instruction = o.optString("instruction"),
                    source = o.optString("source", "tasks"),
                    status = status,
                    needsScreen = o.optBoolean("needsScreen", true),
                    createdAt = o.optLong("createdAt"),
                    startedAt = o.optLong("startedAt"),
                    finishedAt = o.optLong("finishedAt"),
                    currentStep = o.optString("currentStep"),
                    result = o.optString("result"),
                    steps = steps
                )
                if (status == WorkerTaskStatus.RUNNING ||
                    status == WorkerTaskStatus.WAITING_CONFIRMATION
                ) {
                    // The process died mid-task: honest failure, never "done".
                    task = task.copy(
                        status = WorkerTaskStatus.FAILED,
                        finishedAt = System.currentTimeMillis(),
                        currentStep = "",
                        result = "Interrupted — the app restarted while this task " +
                            "was running. Retry it from the Tasks tab."
                    )
                }
                if (task.instruction.isNotBlank()) loaded += task
            }
            _tasks.value = loaded.takeLast(MAX_HISTORY)
        } catch (e: Exception) {
            Log.w(TAG, "loadPersisted failed", e)
        }
    }

    private fun persistAsync() {
        val snapshot = _tasks.value.takeLast(MAX_HISTORY)
        scope.launch(Dispatchers.IO) {
            synchronized(persistLock) {
                try {
                    val array = JSONArray()
                    snapshot.forEach { task ->
                        val steps = JSONArray()
                        task.steps.forEach { s ->
                            steps.put(
                                JSONObject()
                                    .put("description", s.description)
                                    .put("path", s.path)
                                    .put("success", s.success ?: JSONObject.NULL)
                                    .put("durationMs", s.durationMs)
                                    .put("detail", s.detail.take(600))
                                    .put("time", s.time)
                            )
                        }
                        array.put(
                            JSONObject()
                                .put("id", task.id)
                                .put("instruction", task.instruction)
                                .put("source", task.source)
                                .put("status", task.status.name)
                                .put("needsScreen", task.needsScreen)
                                .put("createdAt", task.createdAt)
                                .put("startedAt", task.startedAt)
                                .put("finishedAt", task.finishedAt)
                                .put("currentStep", task.currentStep)
                                .put("result", task.result.take(2000))
                                .put("steps", steps)
                        )
                    }
                    storeFile().writeText(array.toString())
                } catch (e: Exception) {
                    Log.w(TAG, "persist failed", e)
                }
            }
        }
    }

    // --------------------------------------------------------------- mutation

    private fun updateTasks(transform: (List<WorkerTask>) -> List<WorkerTask>) {
        _tasks.value = transform(_tasks.value).takeLast(MAX_HISTORY)
        persistAsync()
    }

    private fun updateTask(id: String, transform: (WorkerTask) -> WorkerTask) {
        updateTasks { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    private fun appendStep(taskId: String, step: WorkerStepLog) {
        updateTask(taskId) { it.copy(steps = it.steps + step) }
    }

    // ------------------------------------------------------------ notifications

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Worker Agent", NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Worker task results and confirmations" }
            notificationManager().createNotificationChannel(channel)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun postResultNotification(task: WorkerTask) {
        try {
            ensureChannel()
            val title = if (task.status == WorkerTaskStatus.DONE) {
                "Worker task done"
            } else {
                "Worker task failed"
            }
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(task.instruction.take(80))
                .setStyle(Notification.BigTextStyle().bigText(task.result.take(1000)))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .build()
            notificationManager().notify(resultNotificationId(task.id), notification)
        } catch (e: Exception) {
            Log.w(TAG, "postResultNotification failed", e)
        }
    }

    private fun postConfirmationNotification(task: WorkerTask, step: PlanStep) {
        try {
            ensureChannel()
            fun actionIntent(approved: Boolean): PendingIntent {
                val intent = Intent(context, WorkerConfirmReceiver::class.java).apply {
                    action = ACTION_CONFIRM
                    putExtra(EXTRA_TASK_ID, task.id)
                    putExtra(EXTRA_APPROVED, approved)
                }
                return PendingIntent.getBroadcast(
                    context,
                    (task.id.hashCode() * 2) + if (approved) 1 else 0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle("Worker needs your confirmation")
                .setContentText(step.description.take(100))
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "Task: ${task.instruction}\nStep: ${step.description}\n" +
                            "This step will not run without your explicit approval."
                    )
                )
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(openAppIntent())
                .setOngoing(true)
                .addAction(
                    Notification.Action.Builder(null, "Approve", actionIntent(true)).build()
                )
                .addAction(
                    Notification.Action.Builder(null, "Reject", actionIntent(false)).build()
                )
                .build()
            notificationManager().notify(confirmNotificationId(task.id), notification)
        } catch (e: Exception) {
            Log.w(TAG, "postConfirmationNotification failed", e)
        }
    }

    private fun cancelNotification(id: Int) {
        try {
            notificationManager().cancel(id)
        } catch (_: Exception) {
        }
    }

    private fun resultNotificationId(taskId: String): Int = 2000 + (taskId.hashCode() and 0x3FF)
    private fun confirmNotificationId(taskId: String): Int = 3000 + (taskId.hashCode() and 0x3FF)

    companion object {
        private const val TAG = "TaskEngine"
        private const val CHANNEL_ID = "live_agent_worker"
        private const val MAX_HISTORY = 50
        const val ACTION_CONFIRM = "com.nayem.liveagent.WORKER_CONFIRM"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_APPROVED = "approved"
    }
}

/** Notification Approve/Reject actions for paused risky worker steps. */
class WorkerConfirmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TaskEngine.ACTION_CONFIRM) return
        val taskId = intent.getStringExtra(TaskEngine.EXTRA_TASK_ID) ?: return
        val approved = intent.getBooleanExtra(TaskEngine.EXTRA_APPROVED, false)
        try {
            LiveAgentApp.taskEngine.resolveConfirmation(taskId, approved)
        } catch (e: Exception) {
            Log.w("WorkerConfirmReceiver", "resolve failed", e)
        }
    }
}
