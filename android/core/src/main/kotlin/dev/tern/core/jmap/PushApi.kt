package dev.tern.core.jmap

import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.Base64

/**
 * Push through a relay speaking the Bulwark relay protocol (push/firebase in this repo, or a
 * self-hosted Bulwark relay): the relay gets the phone's Firebase token, the mail server gets a
 * JMAP PushSubscription pointing at the relay. No mail content passes through the relay.
 */
object Relay {
    /** base64url(SHA-256("bulwark-relay-push-key-v1:" + secret)), unpadded. */
    fun pushKey(secret: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest("bulwark-relay-push-key-v1:$secret".toByteArray()))

    fun jmapUrl(relay: String, subscriptionId: String, secret: String) =
        "${relay.trimEnd('/')}/api/push/jmap/$subscriptionId?k=${pushKey(secret)}"

    private val http get() = JmapClient.defaultHttp

    fun register(relay: String, subscriptionId: String, fcmToken: String, label: String, secret: String) {
        val body = jsonOf("subscriptionId" to subscriptionId, "fcmToken" to fcmToken, "accountLabel" to label.take(120), "secret" to secret).toString()
        val req = Request.Builder().url("${relay.trimEnd('/')}/api/push/register").post(body.toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use {
            if (!it.isSuccessful) throw JmapException.Network("the push relay refused the registration (${it.code})")
        }
    }

    fun verificationCode(relay: String, subscriptionId: String, secret: String): String? {
        val req = Request.Builder().url("${relay.trimEnd('/')}/api/push/verify/$subscriptionId").header("Authorization", "Bearer $secret").get().build()
        return http.newCall(req).execute().use { r -> if (!r.isSuccessful) null else TernJson.parseToJsonElement(r.body.string()).obj()?.s("verificationCode") }
    }

    fun active(relay: String, subscriptionId: String): Boolean = runCatching {
        val req = Request.Builder().url("${relay.trimEnd('/')}/api/push/active/$subscriptionId").get().build()
        http.newCall(req).execute().use { r -> r.isSuccessful && TernJson.parseToJsonElement(r.body.string()).obj()?.b("active") == true }
    }.getOrDefault(false)

    fun unregister(relay: String, subscriptionId: String, secret: String) {
        runCatching {
            val req = Request.Builder().url("${relay.trimEnd('/')}/api/push/register/$subscriptionId").header("Authorization", "Bearer $secret").delete().build()
            http.newCall(req).execute().close()
        }
    }
}

/** RFC 8620 §7.2 PushSubscription (not per account; the core capability only). */
suspend fun JmapClient.createPushSubscription(deviceClientId: String, url: String, types: List<String>?): String {
    val r = call("PushSubscription/set", jsonOf("create" to mapOf("p" to mapOf("deviceClientId" to deviceClientId, "url" to url, "types" to types))), emptyList())
    r.o("created")?.o("p")?.s("id")?.let { return it }
    val err = r.o("notCreated")?.o("p")
    throw JmapException.Rejected(err?.s("type") ?: "notCreated", err?.s("description") ?: "the push subscription couldn't be created")
}

suspend fun JmapClient.verifyPushSubscription(id: String, code: String) {
    val r = call("PushSubscription/set", jsonOf("update" to mapOf(id to mapOf("verificationCode" to code))), emptyList())
    r.o("notUpdated")?.o(id)?.let { throw JmapException.Rejected(it.s("type") ?: "notUpdated", it.s("description")) }
}

suspend fun JmapClient.pushSubscriptions(): List<JsonObject> =
    call("PushSubscription/get", jsonOf("ids" to null), emptyList()).a("list").orEmpty().mapNotNull { it.obj() }

suspend fun JmapClient.destroyPushSubscriptions(ids: List<String>) {
    if (ids.isNotEmpty()) call("PushSubscription/set", jsonOf("destroy" to ids), emptyList())
}

/** Moves a subscription's expiry forward (RFC 8620 §7.2: the server may shorten it). */
suspend fun JmapClient.renewPushSubscription(id: String, expires: String) {
    val r = call("PushSubscription/set", jsonOf("update" to mapOf(id to mapOf("expires" to expires))), emptyList())
    r.o("notUpdated")?.o(id)?.let { throw JmapException.Rejected(it.s("type") ?: "notUpdated", it.s("description")) }
}
