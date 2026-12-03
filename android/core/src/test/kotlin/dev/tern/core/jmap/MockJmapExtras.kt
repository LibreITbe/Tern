package dev.tern.core.jmap

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.TimeUnit

/**
 * A JMAP server on MockWebServer for the extension-function tests: answers are
 * queued in the order the client asks (the session document first).
 */
class MockJmapExtras(
    /** Session-level capabilities besides core and mail. */
    private val capabilities: String = "",
    /** Extra account capabilities (JSON members). */
    private val accountCapabilities: String = "",
) : AutoCloseable {
    val server = MockWebServer().apply { start() }
    val base: String = server.url("/").toString().trimEnd('/')
    val client = JmapClient(base, BasicCredentials("alice@tern.test", "pw"))

    init {
        session()
    }

    fun sessionJson(): String {
        val caps = listOf("\"urn:ietf:params:jmap:core\": {\"maxConcurrentRequests\": 4}", "\"urn:ietf:params:jmap:mail\": {}") +
            listOfNotNull(capabilities.ifBlank { null })
        val acc = listOf("\"urn:ietf:params:jmap:mail\": {}") + listOfNotNull(accountCapabilities.ifBlank { null })
        return """{"username": "alice@tern.test", "apiUrl": "$base/jmap/",
            "downloadUrl": "$base/download/{accountId}/{blobId}/{name}?accept={type}",
            "uploadUrl": "$base/upload/{accountId}/", "eventSourceUrl": "$base/events",
            "state": "s1", "capabilities": {${caps.joinToString(", ")}},
            "accounts": {"a": {"name": "alice@tern.test", "isPersonal": true, "isReadOnly": false,
                "accountCapabilities": {${acc.joinToString(", ")}}}},
            "primaryAccounts": {"urn:ietf:params:jmap:mail": "a", "urn:ietf:params:jmap:calendars": "a"}}"""
    }

    /** Queue the session document (for every `connect()`). */
    fun session() = json(sessionJson())

    /** Queue a JSON answer. */
    fun json(body: String, code: Int = 200) =
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build())

    /** Queue `methodResponses` (JSON array text: `[["Name", {...}, "c0"], …]`). */
    fun reply(methodResponses: String) = json("""{"methodResponses": $methodResponses, "sessionState": "s1"}""")

    fun raw(body: String, code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    /** The next request. */
    fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("no request")

    /** The next JMAP API request's `methodCalls` (session fetches skipped). */
    fun calls(): JsonArray {
        while (true) {
            val r = take()
            if (r.method == "POST" && r.url.encodedPath == "/jmap/") {
                return TernJson.parseToJsonElement(r.body!!.utf8()).jsonObject["methodCalls"]!!.jsonArray
            }
        }
    }

    /** Arguments of call `i` of the next API request (after checking its name). */
    fun args(name: String, i: Int = 0, calls: JsonArray = calls()): JsonObject {
        val c = calls[i].jsonArray
        check(c[0].str() == name) { "expected $name, got ${c[0]}" }
        return c[1].jsonObject
    }

    override fun close() = server.close()
}
