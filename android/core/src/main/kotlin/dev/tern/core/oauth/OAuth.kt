package dev.tern.core.oauth

import dev.tern.core.jmap.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Port of `tern_auth::oauth`: OAuth 2.0 / OpenID Connect for native apps (RFC 8252): the
 * system browser, a loopback redirect on a random port, PKCE S256, `state` and RFC 9207 `iss`
 * checks, refresh tokens. Stalwart's built-in OAuth registers the client dynamically.
 */
class OAuthException(message: String) : Exception(message)

data class Metadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String?,
    val revocationEndpoint: String?,
    val scopesSupported: List<String> = emptyList(),
)

data class Tokens(val access: String, val refresh: String?, val expiresAt: Long?)

const val MAIL_SCOPE = "urn:ietf:params:oauth:scope:mail"
/**
 * Everything Tern uses: Stalwart limits a token's session to its scopes (with mail only, the
 * session lists no calendars, contacts or files). Only those the server offers are asked.
 */
val TERN_SCOPES = listOf(
    MAIL_SCOPE, "urn:ietf:params:oauth:scope:contacts", "urn:ietf:params:oauth:scope:calendars",
    "urn:ietf:params:oauth:scope:files", "urn:stalwart:oauth:scope:security", "urn:stalwart:oauth:scope:settings",
)

/** The scopes to ask for: Tern's, limited to what the server says it supports (mail if it says nothing). */
fun scopesFor(m: Metadata): List<String> = if (m.scopesSupported.isEmpty()) listOf(MAIL_SCOPE) else TERN_SCOPES.filter { it in m.scopesSupported }
private const val REDIRECT_PATH = "/callback"
private const val REGISTERED_REDIRECT = "http://127.0.0.1/callback"

private val http = JmapClient.defaultHttp.newBuilder().followRedirects(false).followSslRedirects(false).build()

/** https only; http only to this device. */
private fun checkEndpoint(what: String, url: String): String {
    val u = runCatching { url.toHttpUrl() }.getOrNull() ?: throw OAuthException("the sign-in server's configuration is invalid: $what")
    val loopback = u.host == "127.0.0.1" || u.host == "localhost" || u.host == "::1"
    if (!u.isHttps && !loopback) throw OAuthException("the sign-in server's configuration is invalid: $what must use https")
    return url
}

private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun random(n: Int) = b64(ByteArray(n).also { SecureRandom().nextBytes(it) })
fun pkceChallenge(verifier: String) = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

/** Stalwart: `/.well-known/oauth-authorization-server` on the mail server (then openid-configuration). */
suspend fun discoverStalwart(server: String): Metadata = withContext(Dispatchers.IO) {
    var last: Exception = OAuthException("the sign-in server's configuration is invalid: no discovery document")
    for (path in listOf("/.well-known/oauth-authorization-server", "/.well-known/openid-configuration")) {
        try {
            http.newCall(Request.Builder().url(server.trimEnd('/') + path).get().build()).execute().use { r ->
                if (!r.isSuccessful) { last = OAuthException("sign-in failed: HTTP ${r.code}"); return@use }
                val o = TernJson.parseToJsonElement(r.body.string()).obj() ?: throw OAuthException("the sign-in server's configuration is invalid: not JSON")
                val methods = o.a("code_challenge_methods_supported")?.mapNotNull { it.str() }.orEmpty()
                if (methods.isNotEmpty() && "S256" !in methods) throw OAuthException("the sign-in server's configuration is invalid: no PKCE (S256)")
                return@withContext Metadata(
                    issuer = o.s("issuer") ?: server,
                    authorizationEndpoint = checkEndpoint("the authorization endpoint", o.s("authorization_endpoint") ?: ""),
                    tokenEndpoint = checkEndpoint("the token endpoint", o.s("token_endpoint") ?: ""),
                    registrationEndpoint = o.s("registration_endpoint"),
                    revocationEndpoint = o.s("revocation_endpoint"),
                    scopesSupported = o.a("scopes_supported")?.mapNotNull { it.str() }.orEmpty(),
                )
            }
        } catch (e: OAuthException) { throw e } catch (e: Exception) { last = e }
    }
    throw if (last is OAuthException) last else OAuthException("could not reach the sign-in server: ${last.message}")
}

/** Dynamic client registration (RFC 7591) as a public native client. */
suspend fun register(m: Metadata, clientName: String, redirectUri: String = REGISTERED_REDIRECT): String = withContext(Dispatchers.IO) {
    val endpoint = checkEndpoint("the registration endpoint", m.registrationEndpoint ?: throw OAuthException("the server doesn't support app registration"))
    val body = jsonOf(
        "client_name" to clientName, "redirect_uris" to listOf(redirectUri),
        "grant_types" to listOf("authorization_code", "refresh_token"), "response_types" to listOf("code"),
        "token_endpoint_auth_method" to "none", "scope" to scopesFor(m).joinToString(" "),
    ).toString()
    http.newCall(Request.Builder().url(endpoint).post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
        val o = runCatching { TernJson.parseToJsonElement(r.body.string()).obj() }.getOrNull()
        if (!r.isSuccessful) throw OAuthException("sign-in failed: " + (o?.s("error_description") ?: o?.s("error") ?: "app registration failed (HTTP ${r.code})"))
        o?.s("client_id") ?: throw OAuthException("sign-in failed: no client id")
    }
}

/** A sign-in in progress: the URL to open and the loopback listener waiting for the redirect. */
class PendingSignIn internal constructor(
    val authorizeUrl: String,
    private val socket: ServerSocket,
    private val redirectUri: String,
    private val state: String,
    private val verifier: String,
    private val issuer: String,
    private val tokenEndpoint: String,
    private val clientId: String,
) {
    fun cancel() = runCatching { socket.close() }

    /** Waits for the browser to come back (5 minutes), checks it and exchanges the code. */
    suspend fun complete(timeoutMs: Long = 5 * 60_000L): Tokens {
        val params = try {
            withTimeout(timeoutMs) { waitForCallback() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            cancel(); throw OAuthException("sign-in timed out; please try again")
        }
        fun get(k: String) = params[k]
        if (get("state") != state) throw OAuthException("the sign-in response didn't match this request (possible interference); please try again")
        get("iss")?.let { if (it.trimEnd('/') != issuer.trimEnd('/')) throw OAuthException("the sign-in response didn't match this request (possible interference); please try again") }
        get("error")?.let { throw OAuthException(if (it == "access_denied") "sign-in was cancelled in the browser" else "sign-in failed: ${get("error_description") ?: it}") }
        val code = get("code") ?: throw OAuthException("sign-in failed: no authorization code")
        return tokenRequest(tokenEndpoint, mapOf(
            "grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri,
            "client_id" to clientId, "code_verifier" to verifier,
        ))
    }

    private suspend fun waitForCallback(): Map<String, String> = runInterruptible(Dispatchers.IO) {
        socket.use { server ->
            while (true) {
                val s = server.accept()
                s.use { c ->
                    c.soTimeout = 5000
                    val head = StringBuilder()
                    val input = c.getInputStream()
                    val buf = ByteArray(8192)
                    runCatching {
                        while (head.length < 8192 && !head.contains("\r\n\r\n")) {
                            val n = input.read(buf); if (n <= 0) break
                            head.append(String(buf, 0, n, Charsets.ISO_8859_1))
                        }
                    }
                    val line = head.lineSequence().firstOrNull().orEmpty().split(' ')
                    val target = line.getOrNull(1)
                    val url = if (line.firstOrNull() == "GET" && target != null) runCatching { "http://127.0.0.1$target".toHttpUrl() }.getOrNull() else null
                    if (url != null && url.encodedPath == REDIRECT_PATH) {
                        val params = (0 until url.querySize).associate { url.queryParameterName(it) to (url.queryParameterValue(it) ?: "") }
                        respond(c, "200 OK", if ("code" in params) DONE_PAGE else FAIL_PAGE)
                        return@runInterruptible params
                    }
                    respond(c, "404 Not Found", "")
                }
            }
            @Suppress("UNREACHABLE_CODE") emptyMap<String, String>()
        }
    }

    private fun respond(c: java.net.Socket, status: String, body: String) = runCatching {
        val bytes = body.toByteArray()
        c.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").toByteArray() + bytes)
        c.getOutputStream().flush()
    }

    private companion object {
        const val DONE_PAGE = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Tern</title></head><body style=\"font-family:system-ui,sans-serif;text-align:center;padding-top:4rem\"><h1>You're signed in</h1><p>You can close this tab and return to Tern.</p></body></html>"
        const val FAIL_PAGE = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Tern</title></head><body style=\"font-family:system-ui,sans-serif;text-align:center;padding-top:4rem\"><h1>Sign-in didn't complete</h1><p>Return to Tern for details.</p></body></html>"
    }
}

/** Binds the loopback listener and builds the authorize URL. */
suspend fun begin(m: Metadata, clientId: String, scopes: List<String> = listOf(MAIL_SCOPE)): PendingSignIn = withContext(Dispatchers.IO) {
    val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val redirect = "http://127.0.0.1:${socket.localPort}$REDIRECT_PATH"
    val verifier = random(48)
    val state = random(24)
    val url = checkEndpoint("the authorization endpoint", m.authorizationEndpoint).toHttpUrl().newBuilder()
        .addQueryParameter("response_type", "code").addQueryParameter("client_id", clientId)
        .addQueryParameter("redirect_uri", redirect).addQueryParameter("state", state)
        .addQueryParameter("code_challenge", pkceChallenge(verifier)).addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("scope", scopes.joinToString(" ")).build().toString()
    PendingSignIn(url, socket, redirect, state, verifier, m.issuer, m.tokenEndpoint, clientId)
}

suspend fun tokenRequest(endpoint: String, form: Map<String, String>): Tokens = withContext(Dispatchers.IO) {
    val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
    http.newCall(Request.Builder().url(endpoint).post(body).build()).execute().use { r ->
        val o = runCatching { TernJson.parseToJsonElement(r.body.string()).obj() }.getOrNull()
        if (!r.isSuccessful) {
            if (o?.s("error") == "invalid_grant") throw OAuthException("your sign-in has expired; please sign in again")
            throw OAuthException("sign-in failed: " + (o?.s("error_description") ?: o?.s("error") ?: "HTTP ${r.code}"))
        }
        Tokens(
            access = o?.s("access_token") ?: throw OAuthException("sign-in failed: no access token"),
            refresh = o.s("refresh_token"),
            expiresAt = o.l("expires_in")?.let { System.currentTimeMillis() / 1000 + it },
        )
    }
}

/** RFC 7009, best effort (sign-out). */
suspend fun revoke(endpoint: String?, clientId: String, token: String) = withContext(Dispatchers.IO) {
    endpoint ?: return@withContext
    runCatching {
        http.newCall(Request.Builder().url(endpoint).post(FormBody.Builder().add("token", token).add("token_type_hint", "refresh_token").add("client_id", clientId).build()).build()).execute().close()
    }
}

/**
 * A sign-in through an app redirect (Android: `dev.tern.beta:/oauth/callback`, a private-use
 * URI scheme per RFC 8252 §7.1). Phones freeze background apps, so a loopback listener can't
 * answer the browser there; the system hands the redirect to the app instead.
 */
class RedirectSignIn(
    val authorizeUrl: String,
    private val redirectUri: String,
    private val state: String,
    private val verifier: String,
    private val issuer: String,
    private val tokenEndpoint: String,
    private val clientId: String,
) {
    /** Checks the callback (its query parameters) and exchanges the code. */
    suspend fun complete(params: Map<String, String>): Tokens {
        if (params["state"] != state) throw OAuthException("the sign-in response didn't match this request (possible interference); please try again")
        params["iss"]?.let { if (it.trimEnd('/') != issuer.trimEnd('/')) throw OAuthException("the sign-in response didn't match this request (possible interference); please try again") }
        params["error"]?.let { throw OAuthException(if (it == "access_denied") "sign-in was cancelled in the browser" else "sign-in failed: ${params["error_description"] ?: it}") }
        val code = params["code"] ?: throw OAuthException("sign-in failed: no authorization code")
        return tokenRequest(tokenEndpoint, mapOf(
            "grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri,
            "client_id" to clientId, "code_verifier" to verifier,
        ))
    }
}

fun beginRedirect(m: Metadata, clientId: String, redirectUri: String, scopes: List<String> = scopesFor(m)): RedirectSignIn {
    val verifier = random(48)
    val state = random(24)
    val url = checkEndpoint("the authorization endpoint", m.authorizationEndpoint).toHttpUrl().newBuilder()
        .addQueryParameter("response_type", "code").addQueryParameter("client_id", clientId)
        .addQueryParameter("redirect_uri", redirectUri).addQueryParameter("state", state)
        .addQueryParameter("code_challenge", pkceChallenge(verifier)).addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("scope", scopes.joinToString(" ")).build().toString()
    return RedirectSignIn(url, redirectUri, state, verifier, m.issuer, m.tokenEndpoint, clientId)
}
