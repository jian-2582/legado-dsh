package com.script.rhino

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Function
import org.htmlunit.corejs.javascript.JavaScriptException
import org.htmlunit.corejs.javascript.LambdaFunction
import org.htmlunit.corejs.javascript.ScriptRuntime
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import org.htmlunit.corejs.javascript.Undefined
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** One invocation owns one JS thread. Workers exchange Kotlin values, never execute JS. */
class RhinoAsyncRuntime private constructor(
    val scope: TopLevel,
    private val context: CoroutineContext?,
    timeoutMs: Long,
) : AutoCloseable {
    private val owner = Thread.currentThread()
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    private val workers = CoroutineScope(Dispatchers.IO + SupervisorJob(context?.get(Job)))
    private val gate = Semaphore(MAX_CONCURRENCY)
    private val completions = LinkedBlockingQueue<() -> Unit>()
    private val timers = linkedMapOf<Int, Timer>()
    private var nextTimer = 0
    private var pending = 0
    private var submitted = 0
    private var callbacks = 0
    @Volatile private var closed = false
    private val resources = java.util.concurrent.CopyOnWriteArrayList<AutoCloseable>()
    private var operations = 0

    fun own(resource: AutoCloseable) {
        if (closed) resource.close() else {
            resources.add(resource)
            if (closed && resources.remove(resource)) resource.close()
        }
    }

    fun release(resource: AutoCloseable) { resources.remove(resource) }

    private data class Timer(val callback: Function, val args: Array<out Any?>, val delay: Long,
                             val interval: Boolean, var due: Long)

    private fun cx() = Context.getCurrentContext() as RhinoContext

    internal fun checkDeadline() {
        if (closed) throw RhinoInterruptError(IllegalStateException("Modern JS invocation is closed"))
        if (System.nanoTime() >= deadline) {
            throw RhinoInterruptError(IllegalStateException("Modern JS execution exceeded its time budget"))
        }
    }

    fun checkOwner() {
        check(Thread.currentThread() === owner && cx().currentEvaluationScope === scope) {
            "Async API belongs to another rule invocation"
        }
        checkDeadline()
        cx().ensureActive()
    }

    fun <T> enter(block: () -> T): T = RhinoScriptEngine.inScope(scope, context) {
        checkOwner()
        block()
    }

    private fun invoke(fn: Function, args: Array<out Any?> = emptyArray()): Any? {
        checkOwner()
        return fn.call(cx(), scope, scope.globalThis, args)
    }

    private fun promise(executor: (Function, Function) -> Unit): Scriptable =
        (ScriptableObject.getProperty(scope, "Promise") as Function).construct(cx(), scope, arrayOf(LambdaFunction(scope, "", 2) { _, _, _, args ->
            executor(args[0] as Function, args[1] as Function)
            Undefined.instance
        }))

    /** Preparation/snapshotting must happen on the owner before calling submit. */
    fun <T> submit(
        task: suspend () -> T, toJs: (T) -> Any?, request: Boolean = true,
        cancelTask: () -> Unit = {}, discard: (T) -> Unit = {},
    ): Scriptable {
        checkOwner()
        if ((request && ++submitted > MAX_TASKS) || ++operations > 4096)
            throw ScriptRuntime.rangeError("Async operation budget exceeded")
        lateinit var job: Job
        val result = promise { resolve, reject ->
            pending++
            val delivered = java.util.concurrent.atomic.AtomicBoolean()
            job = workers.launch(start = CoroutineStart.LAZY) {
                try {
                    val value = gate.withPermit { task() }
                    if (closed) discard(value) else if (delivered.compareAndSet(false, true)) completions.offer {
                        pending--
                        try { invoke(resolve, arrayOf(toJs(value))) }
                        catch (e: Exception) { discard(value); reject(reject, e) }
                    } else discard(value)
                } catch (e: CancellationException) {
                    if (!closed && delivered.compareAndSet(false, true)) completions.offer {
                        pending--
                        // Cancellation of an individual operation is catchable; cancellation of the
                        // enclosing App task is checked by checkOwner before processing completions.
                        reject(reject, IllegalStateException("Operation aborted"))
                    }
                } catch (e: Exception) {
                    if (!closed && delivered.compareAndSet(false, true)) completions.offer { pending--; reject(reject, e) }
                }
            }
            job.invokeOnCompletion { cause ->
                if (cause is CancellationException && !closed && delivered.compareAndSet(false, true))
                    completions.offer { pending--; reject(reject, IllegalStateException("Operation aborted")) }
            }
            job.start()
        }
        (result as ScriptableObject).defineProperty("cancel", LambdaFunction(scope, "cancel", 0) { _, _, _, _ ->
            checkOwner(); cancelTask(); job.cancel(); Undefined.instance
        }, ScriptableObject.DONTENUM)
        return result
    }

    private fun reject(reject: Function, e: Exception) {
        invoke(reject, arrayOf(cx().newObject(scope, "Error", arrayOf(e.message ?: e.javaClass.simpleName))))
    }

    /** Resolve thenables and run only this invocation's timers/completions until its result settles. */
    fun await(value: Any?): Any? = enter {
        var settled = false
        var rejected = false
        var result: Any? = null
        val observed = promise { resolve, _ -> invoke(resolve, arrayOf(value)) }
        val then = ScriptableObject.getProperty(observed, "then") as Function
        then.call(cx(), scope, observed, arrayOf(
            LambdaFunction(scope, "fulfilled", 1) { _, _, _, a ->
                result = a.getOrElse(0) { Undefined.instance }; settled = true; Undefined.instance
            },
            LambdaFunction(scope, "rejected", 1) { _, _, _, a ->
                result = a.getOrElse(0) { Undefined.instance }; rejected = true; settled = true; Undefined.instance
            },
        ))
        while (!settled) {
            checkOwner()
            cx().processMicrotasks()
            if (settled) break
            val complete = completions.poll()
            if (complete != null) { complete(); continue }
            val timer = timers.minByOrNull { it.value.due }
            val now = System.nanoTime()
            if (timer != null && timer.value.due <= now) {
                if (++callbacks > MAX_CALLBACKS) throw ScriptRuntime.rangeError("Timer callback budget exceeded")
                val t = timer.value
                if (t.interval) t.due = now + TimeUnit.MILLISECONDS.toNanos(t.delay) else timers.remove(timer.key)
                invoke(t.callback, t.args)
                continue
            }
            if (pending == 0 && timer == null) {
                throw ScriptRuntime.typeError("Promise is pending without an active request or timer")
            }
            val waitNanos = minOf(TimeUnit.MILLISECONDS.toNanos(25),
                (timer?.value?.due ?: deadline) - now, deadline - now).coerceAtLeast(1)
            completions.poll(waitNanos, TimeUnit.NANOSECONDS)?.invoke()
        }
        if (rejected) throw JavaScriptException(result, "<modern promise>", 1)
        RhinoScriptEngine.unwrapReturnValue(result)
    }

    fun flushRejections() = enter {
        cx().processMicrotasks()
        (ScriptableObject.getProperty(scope, "__legadoFlushRejections") as? Function)?.let { invoke(it) }
        Unit
    }

    private fun installGlobals() {
        fun bind(name: String, arity: Int, body: (Array<out Any?>) -> Any?) {
            scope.defineProperty(name, LambdaFunction(scope, name, arity) { _, _, _, args ->
                checkOwner(); body(args)
            }, ScriptableObject.DONTENUM)
        }
        fun schedule(args: Array<out Any?>, interval: Boolean): Int {
            val fn = args.getOrNull(0) as? Function ?: throw ScriptRuntime.typeError("Timer callback must be a function")
            val delay = if (args.size < 2 || Undefined.isUndefined(args[1])) 0.0 else Context.toNumber(args[1])
            if (!delay.isFinite() || delay < 0 || delay > MAX_DELAY_MS) {
                throw ScriptRuntime.rangeError("Timer delay must be between 0 and $MAX_DELAY_MS ms")
            }
            if (timers.size >= MAX_TIMERS) throw ScriptRuntime.rangeError("Too many active timers")
            val ms = delay.toLong().coerceAtLeast(if (interval) 1 else 0)
            val id = ++nextTimer
            timers[id] = Timer(fn, args.drop(2).toTypedArray(), ms, interval,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms))
            return id
        }
        bind("setTimeout", 2) { schedule(it, false) }
        bind("setInterval", 2) { schedule(it, true) }
        bind("clearTimeout", 1) { timers.remove(Context.toNumber(it.getOrNull(0)).toInt()); Undefined.instance }
        bind("clearInterval", 1) { timers.remove(Context.toNumber(it.getOrNull(0)).toInt()); Undefined.instance }
        bind("queueMicrotask", 1) {
            val fn = it.getOrNull(0) as? Function ?: throw ScriptRuntime.typeError("Expected a function")
            cx().enqueueMicrotask { invoke(fn) }
            Undefined.instance
        }
    }

    override fun close() {
        closed = true
        workers.cancel()
        resources.forEach { runCatching { it.close() } }
        resources.clear()
        timers.clear()
        completions.clear()
    }

    companion object {
        const val MAX_TASKS = 32
        const val MAX_CONCURRENCY = 8
        const val MAX_TIMERS = 64
        const val MAX_CALLBACKS = 1024
        const val MAX_DELAY_MS = 30_000L
        const val TIMEOUT_MS = 30_000L
        private val token = Any()
        fun current(scope: TopLevel): RhinoAsyncRuntime? = scope.globalThis.getAssociatedValue(token) as? RhinoAsyncRuntime
        fun install(scope: TopLevel, context: CoroutineContext? = null, timeoutMs: Long = TIMEOUT_MS): RhinoAsyncRuntime {
            require(timeoutMs in 1..TIMEOUT_MS)
            check(current(scope) == null) { "Modern runtime already installed" }
            val runtime = RhinoAsyncRuntime(scope, context, timeoutMs)
            scope.globalThis.associateValue(token, runtime)
            runtime.enter { runtime.installGlobals() }
            return runtime
        }
    }
}
