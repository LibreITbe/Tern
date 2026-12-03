package dev.tern.core.jmap

import kotlinx.serialization.json.JsonElement

/*
 * Port of `JmapClient::availability` (tern_jmap calendars.rs): busy times of another
 * user. Stalwart (verified) answers `Principal/getAvailability` for any user's principal
 * id without sharing (busy periods only); finding the id by address needs directory
 * queries ([findPrincipal]), which are off by default.
 */

/** Does the server answer availability questions (own accounts only)? */
fun JmapClient.supportsAvailability(): Boolean =
    !isShared && session?.capabilities?.containsKey(Cap.AVAILABILITY) == true

/** Busy times of a principal in [utcStart, utcEnd) (RFC 3339 UTC): the server's `list`. */
suspend fun JmapClient.availability(principalId: String, utcStart: String, utcEnd: String): List<JsonElement> {
    val r = JRaw.call(
        this, listOf(Cap.CALENDARS, Cap.PRINCIPALS, Cap.AVAILABILITY), "Principal/getAvailability",
        jsonOf("accountId" to calendarsAccount(), "id" to principalId, "utcStart" to utcStart, "utcEnd" to utcEnd),
    )
    return r.a("list").orEmpty().toList()
}
