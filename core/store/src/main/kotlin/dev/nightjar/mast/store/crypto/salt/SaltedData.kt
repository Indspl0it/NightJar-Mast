package dev.nightjar.mast.store.crypto.salt

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Finds out if the store database holds values keyed with the identifier salt.
 *
 * The salt keys every `IdHash` in the event bodies and the Wi-Fi hashes of the familiar networks
 * table. A lost salt is only an error when such rows exist: then a new salt would give other
 * hashes for the same identifiers, and the stored history would no longer match. When no such row
 * exists, a new salt loses nothing, so the salt file can be created again.
 *
 * Rows that count:
 * - any row of `wifi_familiar`,
 * - any row of `events` whose body type carries an `IdHash` ([SALTED_EVENT_TYPES]).
 *
 * The ICCID hash of the `sims` table is keyed with the store hash secret, not with the salt, so it
 * counts only for that secret ([hashedPresent]).
 */
object SaltedData {
    /**
     * The field numbers, in the normalized event message, of the event bodies that carry an
     * `IdHash` (directly or in a nested message): location request, SIM toolkit command, call
     * forwarding state, SIM change, RRC event, call state, SMS, sidelink layer-2 id and IMS status.
     */
    val SALTED_EVENT_TYPES: List<Int> = listOf(18, 19, 20, 22, 33, 35, 36, 45, 46)

    /** One query: 1 when a salted row exists, else 0. */
    val QUERY: String =
        "SELECT EXISTS(SELECT 1 FROM wifi_familiar) OR " +
            "EXISTS(SELECT 1 FROM events WHERE type IN (${SALTED_EVENT_TYPES.joinToString(",")}))"

    /**
     * True when [db] holds at least one salted row. A failed query throws: the caller must then
     * treat the data as salted, so a lost salt is never replaced by mistake.
     */
    fun present(db: SupportSQLiteDatabase): Boolean = exists(db, QUERY)

    /** One query: 1 when a row keyed with the store hash secret exists, else 0. */
    val HASHED_QUERY: String = "SELECT EXISTS(SELECT 1 FROM sims)"

    /**
     * True when [db] holds at least one row keyed with the store hash secret: a `sims` row, whose
     * ICCID hash uses that secret. A failed query throws, as in [present].
     */
    fun hashedPresent(db: SupportSQLiteDatabase): Boolean = exists(db, HASHED_QUERY)

    private fun exists(db: SupportSQLiteDatabase, query: String): Boolean =
        db.query(query).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) != 0 }
}
