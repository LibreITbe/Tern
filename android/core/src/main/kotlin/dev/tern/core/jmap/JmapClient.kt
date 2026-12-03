package dev.tern.core.jmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** How requests prove who we are. */
interface Credentials {
    /** The `Authorization` header value. */
    suspend fun header(): String

    /** Called after a 401 on a healthy session: get a fresh token if possible. */
    suspend fun refresh(): Boolean = false
}

class BasicCredentials(private val user: String, private val password: String) : Credentials {
    override suspend fun header() = okhttp3.Credentials.basic(user, password, Charsets.UTF_8)
}

/** A call in a request; its id is used for back-references. */
class Call(val name: String, val args: JsonObject, val id: String) {
    fun ref(path: String, name: String = this.name) = resultOf(id, name, path)
}

class RequestBuilder {
    internal val calls = mutableListOf<Call>()
    fun call(name: String, args: JsonObject): Call = Call(name, args, "c${calls.size}").also { calls += it }
}

/** Responses of one request, by call id. */
class Responses(private val byId: Map<String, List<Pair<String, JsonObject>>>, val sessionState: String?) {
    /** The call's own response; a method error throws [JmapException.Rejected]. */
    operator fun get(call: Call): JsonObject {
        val list = byId[call.id] ?: throw JmapException.Protocol("no response for ${call.name}")
        val (name, args) = list.firstOrNull { it.first == call.name || it.first == "error" } ?: list.first()
        if (name == "error") throw JmapException.Rejected(args.s("type") ?: "error", args.s("description"))
        return args
    }

    /** Every response sharing the call's id (implicit calls such as `onSuccessUpdateEmail`). */
    fun all(call: Call): List<Pair<String, JsonObject>> = byId[call.id].orEmpty()
}

class JmapClient(
    val serverUrl: String,
    private val credentials: Credentials,
    http: OkHttpClient = defaultHttp,
    /** Shared accounts: the parent's client, whose request limiter this one shares (one user, one limit). */
    private val limiterOf: JmapClient? = null,
) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    @Volatile var session: Session? = null
        private set
    private var limiter = Semaphore(4)

    /**
     * Port of `use_shared`: work on another user's account shared with this one (its JMAP
     * account id) instead of the user's own. Mail only (no identities, contacts, files…),
     * plus calendars when [sharedCalendars].
     */
    @Volatile var sharedAccount: String? = null
    @Volatile var sharedMail: Boolean = true
    @Volatile var sharedCalendars: Boolean = false
    val isShared: Boolean get() = sharedAccount != null

    val accountId: String get() = sharedAccount ?: session?.mailAccountId ?: throw JmapException.Protocol("not connected")

    /** Fetches the session document (`/.well-known/jmap`, same-host redirects only). */
    suspend fun connect(): Session = withContext(Dispatchers.IO) {
        val start = serverUrl.trimEnd('/') + "/.well-known/jmap"
        val body = getFollowing(start)
        val s = Session.parse(TernJson.parseToJsonElement(body).obj() ?: throw JmapException.Protocol("the session isn't JSON"))
        if (s.maxConcurrentRequests != 4 && limiterOf == null) limiter = Semaphore(s.maxConcurrentRequests.coerceIn(1, 8))
        session = s
        s
    }

    private suspend fun getFollowing(url: String): String {
        var current = url.toHttpUrl()
        val host = current.host
        repeat(4) {
            val resp = execute(Request.Builder().url(current).get().header("Authorization", credentials.header()).build())
            resp.use { r ->
                when {
                    r.isRedirect -> {
                        val next = r.header("Location")?.let { current.resolve(it) }
                            ?: throw JmapException.Protocol("a redirect without a target")
                        if (next.host != host) throw JmapException.Protocol("the server sent us to another host: ${next.host}")
                        if (current.isHttps && !next.isHttps) throw JmapException.Protocol("the server sent us to plain http")
                        current = next
                    }
                    else -> { check(r); return r.body.string() }
                }
            }
        }
        throw JmapException.Protocol("too many redirects")
    }

    private fun check(r: Response) {
        when {
            r.isSuccessful -> Unit
            r.code == 401 || r.code == 403 -> throw JmapException.Unauthorized()
            r.code == 402 -> throw JmapException.TwoFactorRequired()
            r.code == 404 -> throw JmapException.Protocol("not found (404)")
            r.code == 429 || r.code >= 500 -> throw JmapException.Network("the server is busy (${r.code})")
            else -> {
                val detail = runCatching { TernJson.parseToJsonElement(r.body.string()).obj()?.s("detail") }.getOrNull()
                throw JmapException.Rejected("http ${r.code}", detail)
            }
        }
    }

    private suspend fun execute(req: Request): Response = withContext(Dispatchers.IO) {
        try {
            (limiterOf?.limiter ?: limiter).withPermit { http.newCall(req).execute() }
        } catch (e: IOException) {
            throw JmapException.Network(e.message ?: "no connection", e)
        }
    }

    /** One JMAP request; a 401 gets one credential refresh and retry. */
    suspend fun request(using: Collection<String>, build: RequestBuilder.() -> Unit): Responses {
        val b = RequestBuilder().apply(build)
        return send(b.calls, using)
    }

    suspend fun send(calls: List<Call>, using: Collection<String>): Responses = withContext(Dispatchers.IO) {
        val s = session ?: connect()
        val body = buildJsonObject {
            put("using", JsonArray((listOf(Cap.CORE) + using).distinct().map(::JsonPrimitive)))
            put("methodCalls", JsonArray(calls.map { c -> JsonArray(listOf(JsonPrimitive(c.name), c.args, JsonPrimitive(c.id))) }))
        }.toString()
        suspend fun attempt(): Response = execute(
            Request.Builder().url(s.apiUrl)
                .header("Authorization", credentials.header())
                .post(body.toRequestBody(JSON))
                .build()
        )
        var resp = attempt()
        if (resp.code == 401 && credentials.refresh()) { resp.close(); resp = attempt() }
        val text = resp.use { check(it); it.body.string() }
        val root = TernJson.parseToJsonElement(text).obj() ?: throw JmapException.Protocol("the response isn't JSON")
        val map = LinkedHashMap<String, MutableList<Pair<String, JsonObject>>>()
        root.a("methodResponses")?.forEach { inv ->
            val a = inv.arr() ?: return@forEach
            val name = a.getOrNull(0).str() ?: return@forEach
            val args = a.getOrNull(1).obj() ?: JsonObject(emptyMap())
            val id = a.getOrNull(2).str() ?: return@forEach
            map.getOrPut(id) { mutableListOf() } += name to args
        }
        Responses(map, root.s("sessionState"))
    }

    /** One method call with no back-references. */
    suspend fun call(name: String, args: JsonObject, using: Collection<String>): JsonObject {
        var c: Call? = null
        val r = request(using) { c = call(name, args) }
        return r[c!!]
    }

    suspend fun download(blobId: String, name: String = "file", type: String = "application/octet-stream", accountId: String = this.accountId): ByteArray = withContext(Dispatchers.IO) {
        val s = session ?: connect()
        val url = s.downloadUrl
            .replace("{accountId}", enc(accountId)).replace("{blobId}", enc(blobId))
            .replace("{name}", enc(name)).replace("{type}", enc(type))
        val resp = execute(Request.Builder().url(url).header("Authorization", credentials.header()).get().build())
        resp.use {
            if (it.code == 404) throw JmapException.BlobNotFound()
            check(it)
            it.body.bytes()
        }
    }

    data class Uploaded(val blobId: String, val type: String, val size: Long)

    suspend fun upload(bytes: ByteArray, type: String, accountId: String = this.accountId): Uploaded = withContext(Dispatchers.IO) {
        val s = session ?: connect()
        val url = s.uploadUrl.replace("{accountId}", enc(accountId))
        val resp = execute(
            Request.Builder().url(url).header("Authorization", credentials.header())
                .post(bytes.toRequestBody(type.toMediaType())).build()
        )
        val o = resp.use { check(it); TernJson.parseToJsonElement(it.body.string()).obj() }
            ?: throw JmapException.Protocol("the upload answer isn't JSON")
        Uploaded(o.s("blobId") ?: throw JmapException.Protocol("no blobId"), o.s("type") ?: type, o.l("size") ?: bytes.size.toLong())
    }

    /** Opens the EventSource push stream (caller reads lines until cancelled). */
    suspend fun openEventSource(types: String = "*", ping: Int = 60): Response {
        val s = session ?: connect()
        val url = s.eventSourceUrl.replace("{types}", types).replace("{closeafter}", "no").replace("{ping}", ping.toString())
        val streaming = http.newBuilder().readTimeout(ping * 2L + 30, TimeUnit.SECONDS).build()
        val req = Request.Builder().url(url).header("Authorization", credentials.header()).header("Accept", "text/event-stream").build()
        return withContext(Dispatchers.IO) {
            try {
                streaming.newCall(req).execute().also { check(it) }
            } catch (e: IOException) {
                throw JmapException.Network(e.message ?: "no connection", e)
            }
        }
    }

    suspend fun authHeader(): String = credentials.header()

    companion object {
        val JSON = "application/json".toMediaType()
        val defaultHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()

        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
