package io.legado.app.help.sourceapi

import com.script.rhino.rhinoContext
import io.legado.app.data.entities.BaseSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import org.htmlunit.corejs.javascript.NativeArray
import org.htmlunit.corejs.javascript.Scriptable
import java.io.IOException
import java.io.InterruptedIOException

internal const val MAX_REQUESTS = 32
internal const val MAX_CONCURRENCY = 8
internal const val MAX_BATCH_BYTES = 16L * 1024 * 1024

private class BatchLimitExceeded(limit: Long) : IllegalStateException("Batch response exceeds maxTotalBytes ($limit)")

/** Shared by OkHttp callbacks. Content-Length is only a preflight check; charge actual bytes once. */
internal class BatchResponseBudget(private val limit: Long) {
    private var consumed = 0L
    private var exceeded = false

    @Synchronized fun checkFits(count: Long) {
        if (exceeded || count > limit - consumed) {
            exceeded = true
            throw BatchLimitExceeded(limit)
        }
    }

    @Synchronized fun consume(count: Long) {
        checkFits(count)
        consumed += count
    }
}

private sealed interface Item<out T> {
    class Ok<T>(val value: T) : Item<T>
    class Failed(val code: String, val message: String) : Item<Nothing>
}

internal fun SourceHttp.requestAll(source: BaseSource?, key: String?, requests: Any?, opts: Any?): Scriptable {
    val input = requests.plain() as? NativeArray ?: throw IllegalArgumentException("requests must be a JS array")
    val size = input.length
    require(size <= MAX_REQUESTS) { "At most $MAX_REQUESTS requests per batch" }
    val defaults = opts.fields()
    val concurrency = defaults["concurrency"]?.integer(1L..MAX_CONCURRENCY, "concurrency")?.toInt() ?: 4
    val budget = BatchResponseBudget(defaults["maxTotalBytes"]?.integer(1L..MAX_BATCH_BYTES, "maxTotalBytes") ?: MAX_BATCH_BYTES)
    val httpDefaults = HttpOptions.parse(defaults)
    if (size == 0L) return jsArray(emptyList())

    val gate = Semaphore(minOf(concurrency, threadLimit().coerceAtLeast(1)))
    // Snapshot everything, including header rules and item getters, before starting any batch transport.
    var uploadBytes = 0L
    val plans = List(size.toInt()) { index ->
        rhinoContext.ensureActive()
        val plan = try {
            when (val entry = input.get(index, input).plain()) {
                is String -> prepare(source, key, "GET", entry, null, null, httpDefaults)
                else -> {
                    val fields = entry.fields()
                    val overrides = fields["opts"].fields()
                    val options = if (overrides.isEmpty()) httpDefaults else HttpOptions.parse(defaults + overrides)
                    prepare(source, key, fields["method"]?.string("method") ?: "GET", fields["url"].string("url"),
                        fields["headers"], fields["body"], options)
                }
            }
        } catch (e: CancellationException) {
            rhinoContext.ensureActive()
            throw e
        } catch (e: Exception) {
            return@List Item.Failed("invalid_request", e.message ?: "Invalid request")
        }
        uploadBytes += plan.uploadBytes
        require(uploadBytes <= MAX_BATCH_BYTES) { "Batch request bodies exceed 16 MiB" }
        Item.Ok(plan)
    }

    val results = runRuleHttp {
        plans.map { item -> async {
            when (item) {
                is Item.Failed -> item
                is Item.Ok -> executeItem(item.value, gate, budget)
            }
        } }.awaitAll() // Same order as the input, independent of socket completion order.
    }
    budget.checkFits(0)
    return jsArray(results.map { item ->
        rhinoContext.ensureActive()
        when (item) {
            is Item.Ok -> item.value.toJs().apply { field("error", null) }
            is Item.Failed -> jsObject().apply {
                field("status", 0); field("headers", jsObject())
                field("error", jsObject().apply { field("code", item.code); field("message", item.message) })
            }
        }
    })
}

private suspend fun executeItem(plan: SourceHttpPlan, gate: Semaphore, budget: BatchResponseBudget): Item<HttpResult> = try {
    Item.Ok(plan.execute(gate, budget))
} catch (e: CancellationException) {
    throw e
} catch (e: BatchLimitExceeded) {
    throw e // Fail the coroutine scope, including sibling calls and semaphore waiters.
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    val code = when (e) {
        is InterruptedIOException -> "timeout"
        is IOException -> "network_error"
        is ResponseTooLarge -> "response_too_large"
        else -> "request_error"
    }
    Item.Failed(code, e.message ?: code)
}
