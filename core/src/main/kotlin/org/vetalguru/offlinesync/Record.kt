package org.vetalguru.offlinesync

import kotlinx.serialization.json.JsonObject

/** When a version was made (ms since 1970) and on which device. The later wins, on a tie the larger device id. */
data class Stamp(val at: Long, val by: String) : Comparable<Stamp> {
    override fun compareTo(other: Stamp): Int = compareValuesBy(this, other, { it.at }, { it.by })
}

/** The name of a record: its id is unique only inside a space and a kind. */
data class Key(val space: String, val kind: String, val id: String)

/** One version of a record. The library does not look into the [body]. */
data class Record(
    val space: String,
    val kind: String,
    val id: String,
    val body: JsonObject,
    val stamp: Stamp,
    val deleted: Boolean = false,
    /** The version this one was made from, when that is known. */
    val base: Stamp? = null,
    /** For linked kinds: all spaces that the same change wrote to, when there is more than one. */
    val parts: List<String> = emptyList(),
) : Comparable<Record> {
    val key get() = Key(space, kind, id)

    /**
     * The order of the versions of one record. Equal stamps with different
     * content are rare (starting records with fixed stamps); what is there
     * wins over what is deleted, then the larger text.
     */
    override fun compareTo(other: Record): Int = compareValuesBy(this, other, { it.stamp }, { !it.deleted }, { it.body.toString() })
}

/** A record to save; the store gives it its stamp. */
data class Draft(val space: String, val kind: String, val id: String, val body: JsonObject, val deleted: Boolean = false) {
    val key get() = Key(space, kind, id)
}

/** A set of records with its own key. An app opens each [role] once: babylog has one, moneylog "personal" and "family". */
data class Space(val id: String, val role: String)
