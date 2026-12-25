package org.vetalguru.offlinesync

/**
 * An app's own tables, made from the records. Called for every change, the
 * app's own ones too, inside the transaction that makes it.
 */
interface Projection {
    /** These versions are now the current ones, deleted ones among them. */
    fun put(records: List<Record>)

    /** These records are gone as if they had never been: a server dropped them, or their space got another id. */
    fun remove(keys: List<Key>)

    object None : Projection {
        override fun put(records: List<Record>) = Unit
        override fun remove(keys: List<Key>) = Unit
    }
}
