package com.orion.metadata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection

class ProviderHttp(private val intervalMillis: Long, private val userAgent: String, private val cacheResponses: Boolean = true) {
    private val lock = Mutex()
    private var next = 0L
    private val responses = linkedMapOf<String, Pair<Long, Any>>()

    suspend fun get(url: String, parameters: Map<String, String> = emptyMap()): Any? {
        val address = if (parameters.isEmpty()) url else url + "?" + parameters.entries.joinToString("&") {
            encode(it.key) + "=" + encode(it.value)
        }
        return lock.withLock {
            responses[address]?.takeIf { it.first > now() }?.let { return@withLock it.second }
            val wait = (next - now()).coerceAtLeast(0)
            if (wait > 2_000) throw ProviderUnavailable(429)
            delay(wait)
            try {
                withContext(Dispatchers.IO) { request(address) }
            } finally {
                next = maxOf(next, now() + intervalMillis)
            }
        }
    }

    suspend fun clear() = lock.withLock { responses.clear() }

    private fun request(address: String): Any? {
        var target = URL(address)
        val origin = target.host
        repeat(5) {
            if (target.protocol != "https" || !allowed(origin, target.host)) throw IOException()
            val connection = target.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 6_000
                connection.readTimeout = 8_000
                connection.useCaches = false
                if (!cacheResponses) connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", userAgent)
                when (val status = connection.responseCode) {
                    200 -> return connection.inputStream.buffered().use { stream ->
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (count > MAX_BODY - bytes.size()) throw IOException()
                            bytes.write(buffer, 0, count)
                        }
                        val result = JSONTokener(bytes.toByteArray().toString(Charsets.UTF_8)).nextValue()
                        val control = connection.getHeaderField("Cache-Control").orEmpty().lowercase(java.util.Locale.ROOT)
                        if (cacheResponses && "no-store" !in control && "no-cache" !in control) {
                            val seconds = Regex("max-age=([0-9]+)").find(control)?.groupValues?.get(1)
                                ?.toLongOrNull()?.coerceAtMost(600L) ?: 60L
                            val expired = now()
                            responses.entries.removeAll { it.value.first <= expired }
                            while (responses.size >= 8) responses.remove(responses.keys.first())
                            if (result != null && seconds > 0) responses[address] = now() + seconds * 1000 to result
                        }
                        result
                    }
                    404 -> return null
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException()
                        target = URL(target, if (origin == "coverartarchive.org") location.replaceFirst("http://", "https://") else location)
                    }
                    429, in 500..599 -> {
                        val retry = connection.getHeaderField("Retry-After")
                        val seconds = retry?.toLongOrNull() ?: retry?.let {
                            runCatching {
                                ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME)
                                    .toEpochSecond() - System.currentTimeMillis() / 1000
                            }.getOrNull()
                        } ?: 60L
                        next = now() + seconds.coerceIn(1, 86_400) * 1000
                        throw ProviderUnavailable(status)
                    }
                    else -> throw ProviderUnavailable(status)
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException()
    }

    private fun allowed(origin: String, host: String) =
        host == origin || origin == "coverartarchive.org" && (host == "archive.org" || host.endsWith(".archive.org"))

    private fun now() = System.nanoTime() / 1_000_000

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private companion object { const val MAX_BODY = 4 * 1024 * 1024 }
}

class ProviderUnavailable(val status: Int) : IOException()

internal fun JSONObject.value(key: String): String? =
    if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)

internal fun JSONArray?.objects() = if (this == null) emptyList() else
    (0 until length()).mapNotNull(::optJSONObject)

internal fun JSONArray?.values() = if (this == null) emptyList() else
    (0 until length()).filterNot(::isNull).map { optString(it) }

internal fun fields(
    provider: Provider,
    attribution: String,
    language: String? = null,
    vararg values: Pair<String, String?>,
) = values.mapNotNull { (key, value) ->
    value?.takeIf(String::isNotBlank)?.let { key to MetadataField(it.take(12000), provider, language, attribution) }
}.toMap()

internal fun List<String>.joined() = takeIf { it.isNotEmpty() }?.joinToString(", ")

