package dev.tern.core.misc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Updates for the Tern phone app (like src-tauri updates.rs `newest_apk`; app id be.libreit.tern):
 * the newest GitHub release (drafts left out) with an APK asset named
 * `Tern_<version>_android….apk`, from 0.2.0 on. Older APKs with that name are the Tauri phone
 * app's (dev.tern.app), never offered here; that app's own update check does find these, which
 * is how its users learn about this one.
 */

const val RELEASES_API = "https://api.github.com/repos/LibreITbe/Tern/releases?per_page=30"
const val RELEASE_DOWNLOADS = "https://github.com/LibreITbe/Tern/releases/download/"

data class BetaRelease(val version: String, val apk: String, val notes: String?, val date: String?)

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

/** The first version of this app (earlier `Tern_…_android` APKs are the Tauri app's). */
const val FIRST_NATIVE_VERSION = "0.2.0"

/** The version in this app's APK file name, or null for any other asset. */
fun betaApkVersion(name: String): String? {
    if (!name.startsWith("Tern_") || !name.endsWith(".apk") || !name.contains("_android")) return null
    val v = name.removePrefix("Tern_").substringBefore('_')
    if (v.isEmpty() || !v[0].isDigit()) return null
    return v.takeIf { compareVersions(it, FIRST_NATIVE_VERSION) >= 0 }
}

/** The newest release that carries a beta APK, or null (no update channel yet). */
fun newestBetaApk(releases: JsonElement): BetaRelease? {
    val list = releases as? JsonArray ?: return null
    return list.mapNotNull { it as? JsonObject }
        .filter { (it["draft"] as? JsonPrimitive)?.booleanOrNull != true }
        .mapNotNull { r ->
            val asset = (r["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.firstNotNullOfOrNull { a ->
                val name = a["name"].text() ?: return@firstNotNullOfOrNull null
                val url = a["browser_download_url"].text() ?: return@firstNotNullOfOrNull null
                val v = betaApkVersion(name) ?: return@firstNotNullOfOrNull null
                if (url.startsWith(RELEASE_DOWNLOADS)) v to url else null
            } ?: return@mapNotNull null
            BetaRelease(asset.first, asset.second, r["body"].text(), r["published_at"].text())
        }
        .reduceOrNull { a, b -> if (newerVersion(b.version, a.version)) b else a }
}

/**
 * Whether [a] is newer than [b]: numeric parts compared in order ("0.1.10" > "0.1.9"); a
 * version without a suffix beats the same one with a suffix ("0.2.0" > "0.2.0-beta4"), and
 * suffixes compare by their numbers ("beta5" > "beta4").
 */
fun newerVersion(a: String, b: String): Boolean = compareVersions(a, b) > 0

fun compareVersions(a: String, b: String): Int {
    fun split(v: String): Pair<List<Int>, String?> {
        val s = v.trim().removePrefix("v")
        val core = s.substringBefore('-')
        val suffix = if ('-' in s) s.substringAfter('-') else null
        return core.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 } to suffix
    }
    val (x, xs) = split(a)
    val (y, ys) = split(b)
    for (i in 0 until maxOf(x.size, y.size)) {
        val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
        if (c != 0) return c
    }
    if (xs == ys) return 0
    if (xs == null) return 1
    if (ys == null) return -1
    val nx = Regex("\\d+").findAll(xs).map { it.value.toLong() }.toList()
    val ny = Regex("\\d+").findAll(ys).map { it.value.toLong() }.toList()
    for (i in 0 until maxOf(nx.size, ny.size)) {
        val c = (nx.getOrElse(i) { 0 }).compareTo(ny.getOrElse(i) { 0 })
        if (c != 0) return c
    }
    return xs.compareTo(ys)
}
