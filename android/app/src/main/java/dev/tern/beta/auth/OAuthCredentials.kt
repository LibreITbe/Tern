package dev.tern.beta.sync

import dev.tern.core.jmap.Credentials
import dev.tern.core.jmap.JmapException
import dev.tern.core.jmap.TernJson
import dev.tern.core.jmap.l
import dev.tern.core.jmap.obj
import dev.tern.core.jmap.s
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request

/** Access tokens from a (rotating) refresh token; the new refresh token is stored on every rotation. */
class OAuthCredentials(
    private val method: AuthMethod.OAuth,
    private var refresh: String,
    private val onRotate: (String) -> Unit,
) : Credentials {
    private val mutex = Mutex()
    private var access: String? = null
    private var expires: Long = 0

    fun currentRefresh() = refresh

    override suspend fun header(): String = mutex.withLock {
        if (access == null || System.currentTimeMillis() / 1000 > expires - 60) renew()
        "Bearer $access"
    }

    override suspend fun refresh(): Boolean = mutex.withLock { runCatching { renew() }.isSuccess }

    private suspend fun renew() = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .add("client_id", method.clientId)
            .build()
        val http = dev.tern.core.jmap.JmapClient.defaultHttp.newBuilder().followRedirects(false).build()
        val resp = try {
            http.newCall(Request.Builder().url(method.tokenEndpoint).post(body).build()).execute()
        } catch (e: java.io.IOException) {
            throw JmapException.Network(e.message ?: "no connection", e)
        }
        val o = resp.use {
            val text = it.body.string()
            val json = runCatching { TernJson.parseToJsonElement(text).obj() }.getOrNull()
            if (!it.isSuccessful) {
                if (json?.s("error") == "invalid_grant") throw JmapException.Unauthorized("your sign-in has expired; please sign in again")
                throw JmapException.Network("the sign-in server answered ${it.code}")
            }
            json ?: throw JmapException.Protocol("the token answer isn't JSON")
        }
        access = o.s("access_token") ?: throw JmapException.Protocol("no access token")
        expires = System.currentTimeMillis() / 1000 + (o.l("expires_in") ?: 3600)
        o.s("refresh_token")?.let { refresh = it; onRotate(it) }
    }
}
