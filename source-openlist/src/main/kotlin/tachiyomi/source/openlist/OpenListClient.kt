package tachiyomi.source.openlist

import android.net.Uri
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** One entry of a directory listing, as `/api/fs/list` returns it. */
data class OpenListEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
)

/** Where the archive reader needs bytes from, resolved against the server once. */
interface OpenListRangeReader {
    /** Reads at most [length] bytes at [offset]; a negative length reads up to the end of the file. */
    suspend fun read(offset: Long, length: Long): ByteArray

    /** Size in bytes, when the server reports it. */
    val size: Long
}

/** The server rejected the token, so the caller may log in again and retry once. */
class OpenListUnauthorized(message: String) : IOException(message)

/**
 * Client for one OpenList server.
 *
 * The token is cached and renewed on the first 401, so a long browsing session survives expiration without
 * re-reading the credentials for every request.
 */
class OpenListClient(
    private val config: OpenListConfig,
    private val client: OkHttpClient,
    private val json: Json,
) {

    private val tokenMutex = Mutex()

    @Volatile
    private var token: String? = null

    private val serverUrl: String
        get() = config.serverUrl.trimEnd('/')

    private val apiUrl: String
        get() = "$serverUrl/api"

    suspend fun login(force: Boolean = false) {
        tokenMutex.withLock {
            if (!force && token != null) return
            val body = buildJsonObject {
                put("username", config.username)
                put("password", config.password)
            }.toString()

            val request = POST("$apiUrl/auth/login", headers = JSON_HEADERS, body = body.toRequestBody(JSON_MEDIA_TYPE))
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                if (!response.isSuccessful) {
                    token = null
                    throw IllegalStateException("OpenList login failed (${response.code}): ${text.take(200)}")
                }
                token = json.parseToJsonElement(text)
                    .jsonObject["data"]
                    ?.jsonObject
                    ?.get("token")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: throw IllegalStateException("OpenList login returned no token")
            }
        }
    }

    suspend fun list(path: String): List<OpenListEntry> = authorized { headers ->
        val body = buildJsonObject {
            put("path", path)
            put("password", "")
            put("page", 1)
            put("per_page", PER_PAGE)
            put("refresh", false)
        }.toString()

        val request = POST("$apiUrl/fs/list", headers = headers, body = body.toRequestBody(JSON_MEDIA_TYPE))
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            val root = json.parseToJsonElement(text).jsonObject
            if (response.code == 401) throw OpenListUnauthorized("OpenList list $path was rejected")
            if (!response.isSuccessful || root.code() != 200) {
                throw IllegalStateException("OpenList list $path failed: ${root.message()}")
            }
            root["data"]
                ?.jsonObject
                ?.get("content")
                ?.jsonArray
                ?.mapNotNull { element ->
                    val item = element.jsonObject
                    val name = item["name"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null
                    OpenListEntry(
                        name = name,
                        isDirectory = item["is_dir"]?.jsonPrimitive?.contentOrNull?.toBoolean() == true,
                        size = item["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                        modified = item["modified"]?.jsonPrimitive?.contentOrNull
                            ?.let { parseTimestamp(it) }
                            ?: 0L,
                    )
                }
                .orEmpty()
        }
    }

    /** Authenticated read-only access to a file, so no extra password or share handling is needed. */
    fun rangeReader(path: String, knownSize: Long): OpenListRangeReader {
        val url = encodePath("$serverUrl/p", path)
        return object : OpenListRangeReader {
            override val size: Long = knownSize

            override suspend fun read(offset: Long, length: Long): ByteArray = authorized { headers ->
                val range = if (length < 0) "bytes=$offset-" else "bytes=$offset-${offset + length - 1}"
                val request = GET(url, headers.newBuilder().add("Range", range).build())
                client.newCall(request).execute().use { response ->
                    if (response.code == 401) throw OpenListUnauthorized("OpenList read of $path was rejected")
                    // Without Range support the server answers the whole file or an HTML error page, and either
                    // would silently corrupt the offsets the caller asked for
                    if (response.code != 206) {
                        throw IllegalStateException(
                            "OpenList range request to $path returned ${response.code}; " +
                                "HTTP Range must be supported",
                        )
                    }
                    response.body.bytes()
                }
            }
        }
    }

    /**
     * Runs [block] with a token, logging in again and retrying once when the server rejects it. Accounts also
     * expire their token on the server when the password changes, which this handles the same way.
     */
    private suspend inline fun <T> authorized(crossinline block: (Headers) -> T): T {
        val first = token?.let { it } ?: run {
            login()
            token
        }
        checkNotNull(first) { "OpenList login did not produce a token" }

        return try {
            block(authHeaders(first))
        } catch (e: OpenListUnauthorized) {
            login(force = true)
            block(authHeaders(checkNotNull(token)))
        }
    }

    private fun authHeaders(token: String): Headers = Headers.Builder()
        .add("Authorization", token)
        .build()

    private fun JsonObject.code(): Int = this["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1

    private fun JsonObject.message(): String = this["message"]?.jsonPrimitive?.contentOrNull.orEmpty()

    /**
     * Encodes each path segment on its own, because OpenList expects the separators kept and the segments escaped.
     * Mount paths and file names routinely contain brackets, spaces and CJK characters.
     */
    private fun encodePath(base: String, path: String): String {
        val encoded = path.trim().split('/')
            .filter(String::isNotEmpty)
            .joinToString("/") { Uri.encode(it) }
        return "$base/$encoded"
    }

    private fun parseTimestamp(raw: String): Long = runCatching {
        kotlinx.datetime.Instant.parse(raw).toEpochMilliseconds()
    }.getOrElse { 0L }

    companion object {
        private const val JSON = "application/json; charset=utf-8"
        private val JSON_MEDIA_TYPE = JSON.toMediaType()
        private val JSON_HEADERS = Headers.headersOf("Content-Type", JSON)
        private const val PER_PAGE = 2000

        fun json(): Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
