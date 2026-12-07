package io.legado.app.web.dsh

import androidx.annotation.Keep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** Short-lived, per-browser-tab reader context and command bridge for native MCP tools. */
internal object DshWebReadingContext {
    @Keep
    data class Context(
        val bookUrl: String? = null,
        val name: String? = null,
        val author: String? = null,
        val chapterIndex: Int? = null,
        val chapterTitle: String? = null,
        val position: Int? = null,
        val content: String? = null,
        val origin: String? = null,
        val catalogCount: Int? = null,
    )

    @Keep
    data class Command(
        val id: String,
        val type: String,
        val action: String? = null,
        val index: Int? = null,
        val position: Int? = null,
        val minute: Int? = null,
        val rate: Int? = null,
        val payload: String? = null,
        val maxWidth: Int? = null,
    )

    @Keep
    data class CommandResult(
        val id: String,
        val success: Boolean,
        val message: String = "",
        val value: String? = null,
    )

    @Keep
    data class Update(
        val sessionId: String? = null,
        val context: Context? = null,
        val results: List<CommandResult> = emptyList(),
    )

    @Keep
    data class SyncResult(
        val accepted: Boolean = true,
        val commands: List<Command>,
        val needsContent: Boolean,
    )

    data class Active(val sessionId: String, val context: Context)
    data class QueuedCommand(val sessionId: String, val result: Deferred<CommandResult>)

    private data class Entry(
        val context: Context,
        val updatedAt: Long,
        val commands: MutableList<Command> = mutableListOf(),
        val pending: MutableMap<String, CompletableDeferred<CommandResult>> = mutableMapOf(),
    )

    private val entries = linkedMapOf<String, Entry>()

    @Synchronized
    fun update(update: Update, now: Long = System.currentTimeMillis()): Boolean {
        val id = update.sessionId?.takeIf { SESSION_ID.matches(it) } ?: return false
        removeExpired(now)
        update.results.forEach { result ->
            val bounded = if ((result.value?.length ?: 0) > MAX_RESULT_VALUE_LENGTH) {
                result.copy(success = false, message = "网页阅读工具结果过大，请降低截图宽度后重试。", value = null)
            } else result.copy(message = result.message.boundedText(MAX_RESULT_MESSAGE_LENGTH))
            entries[id]?.let { entry ->
                entry.pending.remove(result.id)?.complete(bounded)
                entry.commands.removeAll { it.id == result.id }
            }
        }
        val context = update.context
        if (context == null) {
            remove(id, "网页阅读页已关闭")
            return true
        }
        val bookUrl = context.bookUrl?.takeIf { it.isNotBlank() && it.length <= MAX_BOOK_URL_LENGTH }
            ?: return false
        val chapterIndex = context.chapterIndex?.takeIf { it >= 0 } ?: return false
        val old = entries[id]?.takeIf { it.context.bookUrl == bookUrl }
        if (old == null) remove(id, "网页阅读书籍已切换，请重新执行操作")
        entries[id] = Entry(
            context = Context(
                bookUrl = bookUrl,
                name = context.name.orEmpty().boundedText(MAX_NAME_LENGTH),
                author = context.author.orEmpty().boundedText(MAX_NAME_LENGTH),
                origin = context.origin?.boundedText(MAX_NAME_LENGTH),
                catalogCount = context.catalogCount?.takeIf { it in 0..MAX_CATALOG_COUNT },
                chapterIndex = chapterIndex,
                chapterTitle = context.chapterTitle.orEmpty().boundedText(MAX_TITLE_LENGTH),
                position = context.position?.coerceAtLeast(0),
                content = (context.content ?: old?.takeIf {
                    it.context.bookUrl == bookUrl && it.context.chapterIndex == chapterIndex
                }?.context?.content)?.boundedText(MAX_CONTENT_LENGTH),
            ),
            updatedAt = now,
            commands = old?.commands ?: mutableListOf(),
            pending = old?.pending ?: mutableMapOf(),
        )
        while (entries.size > MAX_SESSIONS) remove(entries.minByOrNull { it.value.updatedAt }?.key)
        return true
    }

    /** Acknowledge the actual retained body, including after expiry or a server restart. */
    @Synchronized
    fun sync(request: Update, now: Long = System.currentTimeMillis()): SyncResult? {
        if (!update(request, now)) return null
        val entry = entries[request.sessionId]
        return SyncResult(
            commands = takeCommands(request.sessionId.orEmpty(), now),
            needsContent = entry != null && entry.context.content == null,
        )
    }

    @Synchronized
    fun current(now: Long = System.currentTimeMillis()): Context? = active(now)?.context

    @Synchronized
    fun active(now: Long = System.currentTimeMillis()): Active? {
        removeExpired(now)
        return entries.maxByOrNull { it.value.updatedAt }
            ?.let { Active(it.key, it.value.context) }
    }

    @Synchronized
    fun enqueue(sessionId: String, command: Command, now: Long = System.currentTimeMillis()): QueuedCommand? {
        removeExpired(now)
        val entry = entries[sessionId] ?: return null
        if (entry.pending.size >= MAX_QUEUED_COMMANDS || command.id in entry.pending) return null
        val deferred = CompletableDeferred<CommandResult>()
        entry.commands.add(command)
        entry.pending[command.id] = deferred
        return QueuedCommand(sessionId, deferred)
    }

    @Synchronized
    fun takeCommands(sessionId: String, now: Long = System.currentTimeMillis()): List<Command> {
        removeExpired(now)
        return entries[sessionId]?.commands?.toList()?.also { entries[sessionId]?.commands?.clear() }
            ?: emptyList()
    }

    @Synchronized
    fun cancel(sessionId: String, commandId: String) {
        entries[sessionId]?.let { entry ->
            entry.commands.removeAll { it.id == commandId }
            entry.pending.remove(commandId)?.cancel()
        }
    }

    @Synchronized
    internal fun clearForTest() {
        entries.keys.toList().forEach { remove(it) }
    }

    private fun removeExpired(now: Long) {
        entries.keys.toList().forEach { id ->
            if (now - (entries[id]?.updatedAt ?: now) > MAX_AGE_MS) remove(id)
        }
    }

    private fun remove(id: String?, message: String = "网页阅读上下文已过期") {
        if (id == null) return
        entries.remove(id)?.pending?.forEach { (commandId, result) ->
            result.complete(CommandResult(commandId, false, message))
        }
    }

    /** Keep UTF-16 storage limits without cutting a valid surrogate pair in half. */
    private fun String.boundedText(maxLength: Int): String {
        if (length <= maxLength) return this
        val end = if (maxLength > 0 && this[maxLength - 1].isHighSurrogate() &&
            this[maxLength].isLowSurrogate()
        ) maxLength - 1 else maxLength
        return substring(0, end)
    }

    private const val MAX_AGE_MS = 30_000L
    private const val MAX_SESSIONS = 16
    private const val MAX_QUEUED_COMMANDS = 8
    private const val MAX_BOOK_URL_LENGTH = 8192
    private const val MAX_NAME_LENGTH = 256
    private const val MAX_TITLE_LENGTH = 512
    private const val MAX_CONTENT_LENGTH = 50_000
    private const val MAX_RESULT_VALUE_LENGTH = 190_000
    private const val MAX_CATALOG_COUNT = 200_000
    private const val MAX_RESULT_MESSAGE_LENGTH = 2_000
    private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,96}")
}
