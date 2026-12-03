package dev.tern.core.jmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Port of `tern_jmap::feeds`: fetching a calendar feed (a subscribed .ics URL).
 * Not JMAP, but the same care as remote images: no cookies, no Referer, short
 * timeouts, a size cap, https only (plain http only to this computer, for tests),
 * redirects only to allowed addresses (at most 5), and the body must really be
 * iCalendar.
 */

/** Largest feed Tern accepts. */
const val MAX_FEED = 5 * 1024 * 1024

private fun feedAllowed(url: HttpUrl): Boolean = when (url.scheme) {
    "https" -> true
    "http" -> url.host in setOf("localhost", "127.0.0.1", "::1")
    else -> false
}

private fun feedRefused(msg: String) = JRaw.refused("refused", msg)

val defaultFeedHttp: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(15, TimeUnit.SECONDS)
    .connectTimeout(8, TimeUnit.SECONDS)
    .cookieJar(CookieJar.NO_COOKIES)
    .build()

/**
 * Download a feed (`url` already checked by the calendar's `feed_url`). Errors:
 * [JmapException.Network] (try again later) or [JmapException.Rejected] (not a
 * calendar, too big, not allowed).
 */
suspend fun fetchFeed(url: String, http: OkHttpClient = defaultFeedHttp): ByteArray = withContext(Dispatchers.IO) {
    // Only the schemes OkHttp knows parse; anything else (file:, ftp:) is refused below too.
    val parsed = url.toHttpUrlOrNull()
        ?: throw feedRefused(if (url.contains("://") && !url.startsWith("http")) "use an https:// or webcal:// address" else "that address isn't valid")
    if (!feedAllowed(parsed) || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
        throw feedRefused("use an https:// or webcal:// address")
    }
    val client = http.newBuilder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES).build()
    var current = parsed
    var redirects = 0
    while (true) {
        val req = Request.Builder().url(current)
            .header("Accept", "text/calendar, */*;q=0.5")
            .header("User-Agent", "Tern calendar")
            .get().build()
        val resp = try {
            client.newCall(req).execute()
        } catch (e: IOException) {
            throw JmapException.Network(e.message ?: "no connection", e)
        }
        resp.use { r ->
            if (r.isRedirect) {
                val next = r.header("Location")?.let { current.resolve(it) }
                if (next == null || redirects >= 5 || !feedAllowed(next)) {
                    throw feedRefused("the calendar address redirects somewhere Tern won't go")
                }
                redirects++
                current = next
                return@use
            }
            if (r.code == 404 || r.code == 410) throw feedRefused("there's no calendar at that address (any more)")
            if (!r.isSuccessful) throw JmapException.Network("the calendar's server answered: ${r.code}")
            val length = r.body.contentLength()
            if (length > MAX_FEED) throw feedRefused("that calendar is too big (more than 5 MB)")
            val data = java.io.ByteArrayOutputStream()
            try {
                r.body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (data.size() + n > MAX_FEED) throw feedRefused("that calendar is too big (more than 5 MB)")
                        data.write(buf, 0, n)
                    }
                }
            } catch (e: IOException) {
                throw JmapException.Network(e.message ?: "the connection broke", e)
            }
            val bytes = data.toByteArray()
            // Whatever the Content-Type says, the body must be iCalendar.
            val head = String(bytes, 0, minOf(bytes.size, 1024), Charsets.UTF_8).trimStart('﻿').trimStart()
            if (!(head.length >= 15 && head.substring(0, 15).equals("BEGIN:VCALENDAR", ignoreCase = true))) {
                throw feedRefused("that address doesn't give a calendar (iCalendar)")
            }
            return@withContext bytes
        }
    }
    @Suppress("UNREACHABLE_CODE")
    error("unreachable")
}
