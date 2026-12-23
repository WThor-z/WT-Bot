package dev.wthor.wtbot

import kotlinx.serialization.json.*
import java.net.URI

private val opaque = Regex("[a-zA-Z0-9_-]{43}")

/** This record lives only inside the encrypted paired-device file. */
@ConsistentCopyVisibility
internal data class RelayRoute private constructor(
    val url: String,
    val route: String,
    private val access: String,
    val pin: String?,
) {
    override fun toString() = "RelayRoute"

    fun connect() = buildJsonObject {
        put("op", "connect")
        put("route", route)
        put("access", access)
    }.toString()

    fun encode() = buildJsonObject {
        put("url", url)
        put("route", route)
        put("access", access)
        pin?.let { put("pin", it) }
    }

    fun paired(reply: JsonObject): RelayRoute {
        val next = reply.string("relayAccess")?.takeIf(opaque::matches) ?: throw RemoteError("invalid_response")
        if (next == access) throw RemoteError("invalid_response")
        return copy(access = next)
    }

    companion object {
        fun decode(data: JsonElement?, error: String): RelayRoute {
            fun invalid(): Nothing = throw RemoteError(error)
            val obj = data as? JsonObject ?: invalid()
            if (!setOf("url", "route", "access", "pin").containsAll(obj.keys)) invalid()
            val url = obj.string("url")?.takeIf { it.length <= 512 && it.startsWith("wss://") } ?: invalid()
            val uri = try { URI(url) } catch (_: Exception) { invalid() }
            if (uri.host.isNullOrBlank() || uri.rawAuthority.endsWith(':') || uri.rawUserInfo != null || uri.rawQuery != null ||
                uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)) invalid()
            val pin = if ("pin" in obj) obj.pin() ?: invalid() else null
            return RelayRoute(url, obj.string("route")?.takeIf(opaque::matches) ?: invalid(),
                obj.string("access")?.takeIf(opaque::matches) ?: invalid(), pin)
        }
    }
}
