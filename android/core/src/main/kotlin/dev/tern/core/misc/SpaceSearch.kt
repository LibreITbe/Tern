package dev.tern.core.misc

import dev.tern.core.mail.SearchQuery
import dev.tern.core.model.Address

/*
 * `space:"Name"` in search (`SearchQuery::resolve_spaces`) with the spaces as the
 * settings keep them (dev.tern.core.settings.Space), plus the offline check of the
 * resolved terms (the desktop's `instr(sender || recipients)`).
 */

/** The search's view of a space (domains + addresses). */
fun dev.tern.core.settings.Space.forSearch(): dev.tern.core.mail.Space =
    dev.tern.core.mail.Space(id = id, name = name, color = color, domains = domains, addresses = addresses, created = created, cadenceDays = cadenceDays)

/** `space:` names → the spaces' people ([SearchQuery.anyParty]); unknown names match nothing. */
fun SearchQuery.resolveSettingSpaces(spaces: List<dev.tern.core.settings.Space>): SearchQuery =
    resolveSpaces(spaces.map { it.forSearch() })

/** Offline: does a message with these people match the query's resolved spaces? */
fun SearchQuery.matchesParties(people: List<Address>): Boolean =
    anyParty.isEmpty() || people.any { a -> val e = a.email.lowercase(); anyParty.any { e.contains(it.lowercase()) } }
