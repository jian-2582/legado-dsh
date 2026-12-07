package io.legado.app.web.dsh

import java.net.URI
import java.security.SecureRandom

/** Short-lived handoff tickets; the DSH launch token never leaves the phone. */
internal class DshWebAccess(private val now: () -> Long = System::currentTimeMillis) {
    data class Access(val parentOrigin: String, val policy: String, val expiresAt: Long)
    private val random = SecureRandom()
    private val tickets = LinkedHashMap<String, Access>()
    private val sessions = LinkedHashMap<String, Access>()

    @Synchronized fun issue(parentOrigin: String, policy: String): String {
        prune()
        require(origin(parentOrigin) == parentOrigin) { "网页来源地址无效" }
        while (tickets.size >= 32) tickets.remove(tickets.keys.first())
        return key().also { tickets[it] = Access(parentOrigin, policy, now() + 60_000) }
    }

    @Synchronized fun redeem(ticket: String, policy: String): String? {
        prune()
        val access = tickets.remove(ticket)?.takeIf { it.policy == policy } ?: return null
        while (sessions.size >= 32) sessions.remove(sessions.keys.first())
        return key().also { sessions[it] = access.copy(expiresAt = now() + SESSION_MILLIS) }
    }

    @Synchronized fun find(cookie: String?, policy: String): Access? {
        prune()
        val key = cookie?.split(';')?.map(String::trim)
            ?.firstOrNull { it.startsWith("$COOKIE=") }?.substringAfter('=') ?: return null
        return sessions[key]?.takeIf { it.policy == policy }
    }

    private fun prune() {
        val time = now()
        tickets.entries.removeAll { it.value.expiresAt <= time }
        sessions.entries.removeAll { it.value.expiresAt <= time }
    }
    private fun key(): String = ByteArray(32).also(random::nextBytes)
        .joinToString("") { "%02x".format(it) }

    companion object {
        const val COOKIE = "legado_dsh_web"
        const val SESSION_MILLIS = 8 * 60 * 60 * 1000L
        fun origin(value: String?): String? = runCatching {
            val uri = URI(value ?: return null)
            if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
                !uri.rawPath.isNullOrEmpty()) return null
            "${uri.scheme}://${uri.rawAuthority}"
        }.getOrNull()
    }
}
