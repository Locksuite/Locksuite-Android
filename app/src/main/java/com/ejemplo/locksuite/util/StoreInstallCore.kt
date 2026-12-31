package com.ejemplo.locksuite.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 19/11/2026 (B.125, T4) — NÚCLEO DE INSTALACIONES DE LA TIENDA FUERA DE LA PANTALLA.
 *
 * Sin Android, para probarlo con JUnit (`StoreInstallCoreTest`) con un descargador falso.
 * Lo usa [StoreInstallManager], que le pasa un scope DE PROCESO.
 *
 * Reglas:
 *  • Ejecuta UNA descarga/instalación activa a la vez en el proceso.
 *  • `start(...)` conserva exclusividad estricta (rechaza si ya hay tarea activa o en cola).
 *  • `enqueue(...)` admite cola FIFO deduplicada (máx. [MAX_QUEUE_SIZE]) con cancelación
 *    instantánea tanto del elemento activo como de cualquiera en espera.
 *  • Quien MIRA la instalación (la pantalla) no es dueño de ella: cerrar la pantalla no
 *    cancela nada.
 */
class StoreInstallCore(private val scope: CoroutineScope) {

    companion object {
        const val MAX_QUEUE_SIZE = 30
    }

    enum class Phase { IDLE, DOWNLOADING, INSTALLING }

    enum class EnqueueResult { STARTED, QUEUED, ALREADY_ACTIVE_OR_QUEUED, REJECTED }

    /** `key == null` = no hay ninguna instalación en curso ni en cola. */
    data class State(
        val key: String? = null,
        val progress: Int = 0,
        val phase: Phase = Phase.IDLE,
        val queuedKeys: List<String> = emptyList()
    )

    private class QueuedTask(
        val key: String,
        val work: suspend ((Int) -> Unit, (Phase) -> Unit, () -> Boolean) -> String?,
        val onCancel: (() -> Unit)?,
        val onFinished: (String?, Boolean) -> Unit
    ) {
        /**
         * ¿Ya empezó a correr su corrutina? (protegido por [lock]). Una corrutina que se cancela
         * ANTES de empezar no ejecuta ni su `finally`: nadie liberaba el turno y la tienda
         * quedaba "ocupada" hasta reiniciar el proceso. Por eso, si todavía no empezó, solo se
         * levanta la bandera y ella misma se da de baja al arrancar.
         */
        var started = false
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val lock = Any()
    private val queue = ArrayDeque<QueuedTask>()
    private var currentTask: QueuedTask? = null
    private var currentJob: Job? = null
    private var currentCancelFlag: AtomicBoolean? = null
    private var currentProgress: Int = 0
    private var currentPhase: Phase = Phase.IDLE

    fun isBusy(): Boolean = synchronized(lock) {
        currentTask != null || queue.isNotEmpty()
    }

    private fun publishStateLocked() {
        val active = currentTask
        if (active == null) {
            _state.value = State()
        } else {
            _state.value = State(
                key = active.key,
                progress = currentProgress,
                phase = currentPhase,
                queuedKeys = queue.map { it.key }
            )
        }
    }

    private fun launchTaskLocked(task: QueuedTask) {
        val cancelFlag = AtomicBoolean(false)
        currentTask = task
        currentCancelFlag = cancelFlag
        currentProgress = 0
        currentPhase = Phase.DOWNLOADING
        publishStateLocked()

        val job = scope.launch {
            var error: String? = null
            var cancelled = false
            try {
                val cancelledBeforeStart = synchronized(lock) {
                    task.started = true
                    cancelFlag.get()
                }
                if (cancelledBeforeStart) throw CancellationException()
                error = task.work(
                    { p ->
                        synchronized(lock) {
                            if (currentTask === task) {
                                currentProgress = p.coerceIn(0, 100)
                                publishStateLocked()
                            }
                        }
                    },
                    { ph ->
                        synchronized(lock) {
                            if (currentTask === task) {
                                currentPhase = ph
                                publishStateLocked()
                            }
                        }
                    },
                    { cancelFlag.get() }
                )
                if (cancelFlag.get()) {
                    cancelled = true
                }
            } catch (_: CancellationException) {
                cancelled = true
                error = "La instalación se canceló"
            } catch (t: Throwable) {
                if (cancelFlag.get()) {
                    cancelled = true
                }
                error = t.message ?: t.javaClass.simpleName
            } finally {
                synchronized(lock) {
                    if (currentTask === task) {
                        val next = if (queue.isNotEmpty()) queue.removeFirst() else null
                        if (next != null) {
                            launchTaskLocked(next)
                        } else {
                            currentTask = null
                            currentJob = null
                            currentCancelFlag = null
                            currentProgress = 0
                            currentPhase = Phase.IDLE
                            publishStateLocked()
                        }
                    }
                }
                try {
                    task.onFinished(error, cancelled)
                } catch (_: Throwable) {
                }
            }
        }
        currentJob = job
        if (cancelFlag.get() && task.started) {
            job.cancel()
        }
    }

    /**
     * Modo estricto de «una a la vez»: devuelve `false` si ya hay una tarea activa o en cola.
     */
    fun start(
        key: String,
        work: suspend ((Int) -> Unit) -> String?,
        onFinished: (String?) -> Unit
    ): Boolean {
        synchronized(lock) {
            if (currentTask != null || queue.isNotEmpty()) return false
            val task = QueuedTask(
                key = key,
                work = { report, _, _ -> work(report) },
                onCancel = null,
                onFinished = { err, _ -> onFinished(err) }
            )
            launchTaskLocked(task)
            return true
        }
    }

    /**
     * Encola una tarea en orden FIFO evitando duplicados por [key].
     */
    fun enqueue(
        key: String,
        work: suspend (reportProgress: (Int) -> Unit, reportPhase: (Phase) -> Unit, isCancelled: () -> Boolean) -> String?,
        onCancel: (() -> Unit)? = null,
        onFinished: (error: String?, cancelled: Boolean) -> Unit
    ): EnqueueResult {
        synchronized(lock) {
            if (currentTask?.key == key || queue.any { it.key == key }) {
                return EnqueueResult.ALREADY_ACTIVE_OR_QUEUED
            }
            if (queue.size >= MAX_QUEUE_SIZE) {
                return EnqueueResult.REJECTED
            }
            val task = QueuedTask(key, work, onCancel, onFinished)
            if (currentTask == null) {
                launchTaskLocked(task)
                return EnqueueResult.STARTED
            }
            queue.addLast(task)
            publishStateLocked()
            return EnqueueResult.QUEUED
        }
    }

    /**
     * Cancela una tarea activa o en cola por su [key].
     */
    fun cancel(key: String): Boolean {
        var removedQueued: QueuedTask? = null
        var activeToCancel: QueuedTask? = null
        var jobToCancel: Job? = null

        synchronized(lock) {
            val it = queue.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (item.key == key) {
                    it.remove()
                    removedQueued = item
                    publishStateLocked()
                    break
                }
            }
            if (removedQueued == null && currentTask?.key == key) {
                currentCancelFlag?.set(true)
                activeToCancel = currentTask
                jobToCancel = currentJob.takeIf { currentTask?.started == true }
            }
        }

        if (removedQueued != null) {
            try {
                removedQueued!!.onFinished(null, true)
            } catch (_: Throwable) {
            }
            return true
        }
        if (activeToCancel != null) {
            try {
                activeToCancel!!.onCancel?.invoke()
            } catch (_: Throwable) {
            }
            jobToCancel?.cancel()
            return true
        }
        return false
    }

    fun cancelCurrent(): Boolean {
        val activeKey = synchronized(lock) { currentTask?.key } ?: return false
        return cancel(activeKey)
    }

    fun cancelAll(): Int {
        val queuedRemoved = ArrayList<QueuedTask>()
        var activeToCancel: QueuedTask? = null
        var jobToCancel: Job? = null

        synchronized(lock) {
            while (queue.isNotEmpty()) {
                queuedRemoved.add(queue.removeFirst())
            }
            if (currentTask != null) {
                currentCancelFlag?.set(true)
                activeToCancel = currentTask
                jobToCancel = currentJob.takeIf { currentTask?.started == true }
            }
            publishStateLocked()
        }

        for (item in queuedRemoved) {
            try {
                item.onFinished(null, true)
            } catch (_: Throwable) {
            }
        }
        if (activeToCancel != null) {
            try {
                activeToCancel!!.onCancel?.invoke()
            } catch (_: Throwable) {
            }
            jobToCancel?.cancel()
        }
        return queuedRemoved.size + if (activeToCancel != null) 1 else 0
    }
}
