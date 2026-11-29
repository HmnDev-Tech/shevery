package moe.shizuku.manager.comput.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.commandium.AiProviderRepository
import moe.shizuku.manager.home.HomeAgentActivity
import moe.shizuku.manager.module.ModuleSettings
import org.json.JSONArray
import org.json.JSONObject

internal enum class AgentPhase { IDLE, THINKING, APPROVAL, RUNNING, DONE }

internal data class AgentRun(
    val id: Long,
    val step: AgentStep,
    val status: AgentStepStatus,
    val output: String = "",
)

internal data class AgentTask(
    val id: String = "",
    val goal: String = "",
    val providerId: String = "",
    val endpoint: String = "",
    val model: String = "",
    val limit: Int = 0,
    val phase: AgentPhase = AgentPhase.IDLE,
    val runs: List<AgentRun> = emptyList(),
    val answer: String = "",
    val error: String? = null,
) {
    val active get() = phase != AgentPhase.IDLE && phase != AgentPhase.DONE
    val token get() = "$id/${runs.lastOrNull()?.id ?: 0}"
}

class AgentTaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var approval: CompletableDeferred<Boolean>? = null
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val saved = restore(this)
        when (intent?.action) {
            START -> if (job?.isCompleted != false && !saved.active) {
                val provider = AiProviderRepository.getActive()
                val goal = intent.getStringExtra(GOAL).orEmpty()
                if (provider == null || goal.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                launchTask(AgentTask(
                    id = UUID.randomUUID().toString(),
                    goal = goal,
                    providerId = provider.id,
                    endpoint = provider.baseUrl,
                    model = provider.model,
                    limit = ModuleSettings.getAgentMaxSteps(),
                    phase = AgentPhase.THINKING,
                ))
            }

            APPROVE, DENY, STOP -> {
                val token = intent.getStringExtra(TOKEN)
                val expected = if (intent.action == STOP) saved.id else saved.token
                if (saved.active && token == expected) {
                    if (intent.action == STOP) {
                        if (job?.isCompleted == false) job?.cancel()
                        else {
                            publish(stopped(saved), notify = false)
                            stopSelf()
                        }
                    } else if (saved.phase == AgentPhase.APPROVAL) {
                        if (job?.isCompleted != false) launchTask(saved)
                        approval?.complete(intent.action == APPROVE)
                    }
                }
                if (job == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }

            null, RESUME -> if (job?.isCompleted != false) {
                if (!saved.active) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                launchTask(saved)
            }
        }
        return START_STICKY
    }

    private fun launchTask(saved: AgentTask) {
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(NotificationChannel(
                CHANNEL, getString(R.string.home_agent_title), NotificationManager.IMPORTANCE_DEFAULT,
            ))
        }
        val initial = if (saved.phase == AgentPhase.RUNNING) {
            saved.replaceLast(AgentStepStatus.FAILED, getString(R.string.agent_interrupted))
                .copy(phase = AgentPhase.THINKING)
        } else saved
        startForeground(NOTIFICATION_ID, notification(initial))
        job = scope.launch {
            try {
                publish(initial)
                val locale = Locale.getDefault()
                while (true) {
                    ensureActive()
                    var task = state.value
                    if (task.phase != AgentPhase.APPROVAL) {
                        val provider = AiProviderRepository.getActive()
                        check(provider != null && provider.id == task.providerId &&
                            provider.baseUrl == task.endpoint && provider.model == task.model) {
                            getString(R.string.agent_provider_changed)
                        }
                        val decision = ComputAgent.decide(
                            goal = task.goal,
                            modules = AgentTools.loadModules(this@AgentTaskService),
                            apps = AgentTools.loadConnectedApps(this@AgentTaskService),
                            executed = task.runs.map {
                                AgentExecutedAction(it.step, it.status, it.output)
                            },
                            localeTag = locale.toLanguageTag(),
                            localeName = locale.getDisplayName(Locale.ENGLISH),
                            provider = provider,
                            canAct = task.limit == 0 || task.runs.size < task.limit,
                        ).getOrThrow()
                        if (decision is AgentDecision.Final) {
                            publish(task.copy(phase = AgentPhase.DONE, answer = decision.answer), notify = false)
                            break
                        }
                        if (task.limit != 0 && task.runs.size >= task.limit) {
                            publish(task.copy(
                                phase = AgentPhase.DONE,
                                answer = getString(R.string.agent_step_limit_reached, task.limit),
                            ), notify = false)
                            break
                        }
                        decision as AgentDecision.Tool
                        val step = try {
                            AgentTools.prepare(this@AgentTaskService, decision.step)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            publish(task.copy(runs = task.runs + AgentRun(
                                task.runs.size.toLong() + 1, decision.step, AgentStepStatus.FAILED,
                                e.message ?: e.javaClass.simpleName,
                            )))
                            continue
                        }
                        task = task.copy(
                            phase = AgentPhase.APPROVAL,
                            runs = task.runs + AgentRun(
                                task.runs.size.toLong() + 1, step, AgentStepStatus.PENDING,
                            ),
                        )
                    }
                    val gate = CompletableDeferred<Boolean>()
                    approval = gate
                    publish(task)
                    val allowed = gate.await()
                    approval = null
                    if (!allowed) {
                        publish(task.replaceLast(AgentStepStatus.DENIED, "Denied by the user.")
                            .copy(phase = AgentPhase.THINKING))
                        continue
                    }
                    task = task.replaceLast(AgentStepStatus.RUNNING).copy(phase = AgentPhase.RUNNING)
                    // Commit the execution marker before dispatch. An interrupted action is never replayed.
                    publish(task)
                    val result = AgentTools.run(this@AgentTaskService, task.runs.last().step)
                    val status = if (result.failed) AgentStepStatus.FAILED else AgentStepStatus.DONE
                    publish(task.replaceLast(status, result.text).copy(phase = AgentPhase.THINKING))
                }
            } catch (e: CancellationException) {
                if (!destroyed) {
                    val stopped = stopped(state.value)
                    runCatching { publish(stopped, notify = false) }
                        .onFailure { mutableState.value = stopped }
                }
                throw e
            } catch (e: Exception) {
                val task = state.value
                val failed = task.copy(phase = AgentPhase.DONE, error = e.message ?: e.javaClass.simpleName)
                runCatching { publish(failed, notify = false) }
                    .onFailure { mutableState.value = failed }
            } finally {
                approval = null
                if (!destroyed) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val finished = state.value
                    if (finished.phase == AgentPhase.DONE && finished.answer != getString(R.string.comput_agent_stopped)) {
                        notifications.notify(NOTIFICATION_ID, notification(finished))
                    }
                    stopSelf()
                }
            }
        }
    }

    private var destroyed = false

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        super.onDestroy()
    }

    private fun stopped(task: AgentTask): AgentTask {
        val updated = if (task.phase == AgentPhase.RUNNING || task.phase == AgentPhase.APPROVAL) {
            task.replaceLast(AgentStepStatus.SKIPPED, getString(R.string.comput_agent_stopped))
        } else task
        return updated.copy(phase = AgentPhase.DONE, answer = getString(R.string.comput_agent_stopped))
    }

    private fun AgentTask.replaceLast(status: AgentStepStatus, output: String = "") =
        copy(runs = runs.dropLast(1) + runs.last().copy(status = status, output = output))

    private fun publish(task: AgentTask, notify: Boolean = true) {
        val saved = getSharedPreferences(STORE, MODE_PRIVATE).edit()
            .putString(SNAPSHOT, encode(task).toString()).commit()
        check(saved) { getString(R.string.agent_save_failed) }
        if (task.phase == AgentPhase.DONE) {
            val now = System.currentTimeMillis()
            val entry = AgentChat(
                task.id, task.goal.take(60), now, now,
                listOf(AgentChatMessage("user", task.goal),
                    AgentChatMessage("assistant", task.error ?: task.answer)),
            )
            AgentChats.save(listOf(entry) + AgentChats.load().filterNot { it.id == task.id })
        }
        mutableState.value = task
        if (notify) notifications.notify(NOTIFICATION_ID, notification(task))
    }

    private fun notification(task: AgentTask): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, HomeAgentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), IMMUTABLE)
        val step = task.runs.lastOrNull()?.step
        val target = step?.let { stepTarget(this, it) }.orEmpty()
        val canApproveHere = step?.kind == AgentStepKind.SHELL &&
            target.length in 1..72 && target.all { it in ' '..'~' }
        val text = when (task.phase) {
            AgentPhase.APPROVAL -> if (canApproveHere) target else getString(R.string.agent_review_full_action)
            AgentPhase.RUNNING -> getString(
                if (step?.kind == AgentStepKind.TERMUX_TYPE) R.string.agent_termux_open_terminal
                else R.string.agent_executing_action,
            )
            AgentPhase.DONE -> if (task.error != null) getString(R.string.agent_action_failed)
                else getString(R.string.agent_action_done)
            else -> getString(R.string.agent_thinking)
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_symbol_stop_24)
            .setContentTitle(getString(
                if (task.phase == AgentPhase.APPROVAL) R.string.comput_agent_approve_title
                else R.string.home_agent_title,
            ))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(task.active)
            .setAutoCancel(!task.active)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(task.phase != AgentPhase.APPROVAL)
            .apply {
                if (task.phase == AgentPhase.APPROVAL) {
                    if (canApproveHere) addAction(0, getString(R.string.comput_agent_allow), action(APPROVE, task))
                    else addAction(0, getString(R.string.agent_review_full_action), open)
                    addAction(0, getString(R.string.comput_agent_deny), action(DENY, task))
                }
                if (task.phase == AgentPhase.RUNNING && step?.kind == AgentStepKind.TERMUX_TYPE) {
                    packageManager.getLaunchIntentForPackage(AgentTermux.PACKAGE)?.let {
                        addAction(0, getString(R.string.agent_termux_open),
                            PendingIntent.getActivity(this@AgentTaskService, 1, it, IMMUTABLE))
                    }
                }
                if (task.active) addAction(0, getString(R.string.comput_agent_stop), action(STOP, task))
            }.build()
    }

    private fun action(action: String, task: AgentTask): PendingIntent {
        val token = if (action == STOP) task.id else task.token
        val intent = Intent(this, AgentTaskService::class.java).setAction(action)
            .setData(android.net.Uri.parse("shevery-agent://task/$token"))
            .putExtra(TOKEN, token)
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(this, 0, intent, IMMUTABLE)
        } else PendingIntent.getService(this, 0, intent, IMMUTABLE)
    }

    companion object {
        private const val START = "start"
        private const val RESUME = "resume"
        private const val STOP = "stop"
        private const val APPROVE = "approve"
        private const val DENY = "deny"
        private const val TOKEN = "token"
        private const val GOAL = "goal"
        private const val STORE = "agent_task"
        private const val SNAPSHOT = "snapshot"
        private const val CHANNEL = "agent_task"
        private const val NOTIFICATION_ID = 29421
        private const val IMMUTABLE = PendingIntent.FLAG_IMMUTABLE
        private val mutableState = MutableStateFlow(AgentTask())
        internal val state = mutableState.asStateFlow()
        private var loaded = false

        internal fun restore(context: Context): AgentTask {
            if (!loaded) {
                loaded = true
                val raw = context.getSharedPreferences(STORE, MODE_PRIVATE).getString(SNAPSHOT, null)
                raw?.let { runCatching { decode(JSONObject(it)) }.getOrNull() }
                    ?.let { mutableState.value = it }
            }
            return state.value
        }

        internal fun start(context: Context, goal: String) = ContextCompat.startForegroundService(
            context, Intent(context, AgentTaskService::class.java).setAction(START).putExtra(GOAL, goal),
        )

        internal fun resume(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, AgentTaskService::class.java).setAction(RESUME),
        )

        internal fun respond(context: Context, task: AgentTask, allowed: Boolean) =
            send(context, task, if (allowed) APPROVE else DENY)

        internal fun stop(context: Context, task: AgentTask) = send(context, task, STOP)

        private fun send(context: Context, task: AgentTask, action: String) = context.startService(
            Intent(context, AgentTaskService::class.java).setAction(action).putExtra(TOKEN, if (action == STOP) task.id else task.token),
        )

        private fun encode(task: AgentTask): JSONObject = JSONObject()
            .put("id", task.id).put("goal", task.goal)
            .put("provider", task.providerId).put("endpoint", task.endpoint).put("model", task.model)
            .put("limit", task.limit).put("phase", task.phase.name)
            .put("answer", task.answer).put("error", task.error)
            .put("runs", JSONArray().apply {
                task.runs.forEach { run ->
                    put(JSONObject().put("id", run.id).put("kind", run.step.kind.name)
                        .put("target", run.step.target).put("comment", run.step.comment)
                        .put("operation", run.step.appOperation).put("script", run.step.script)
                        .put("status", run.status.name).put("output", run.output))
                }
            })

        private fun decode(json: JSONObject): AgentTask {
            val runs = json.getJSONArray("runs")
            return AgentTask(
                id = json.getString("id"), goal = json.getString("goal"),
                providerId = json.getString("provider"), endpoint = json.getString("endpoint"),
                model = json.getString("model"), limit = json.getInt("limit"),
                phase = AgentPhase.valueOf(json.getString("phase")), answer = json.getString("answer"),
                error = json.optString("error").takeIf { it.isNotEmpty() },
                runs = List(runs.length()) { i ->
                    val run = runs.getJSONObject(i)
                    AgentRun(run.getLong("id"), AgentStep(
                        AgentStepKind.valueOf(run.getString("kind")), run.getString("target"),
                        run.getString("comment"), run.optString("operation").takeIf { it.isNotEmpty() },
                        run.optString("script").takeIf { run.has("script") },
                    ), AgentStepStatus.valueOf(run.getString("status")), run.getString("output"))
                },
            )
        }
    }
}
