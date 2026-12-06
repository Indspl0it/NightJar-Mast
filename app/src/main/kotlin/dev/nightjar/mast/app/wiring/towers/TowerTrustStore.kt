package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.store.api.TowerDao
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import dev.nightjar.mast.ui.map.tower.TowerTrustOverrides

/**
 * The tower trust writer: "Mark as trusted" and "Mark as untrusted" on the tower screen store the
 * user stage on the own `towers` row of the cell. The stage holds one choice, so a new mark
 * replaces the old one. A cell with a global ID and no row yet gets one. A cell without a global
 * ID cannot have a tower row, so marking it throws and the screen says that it failed.
 * "Remove my mark" takes the user stage off again and keeps every other stage. NightJar avoids the
 * towers that carry the untrusted mark ([UntrustedTowerMarks] reads them).
 *
 * "Mark as trusted" is the user's decision about a tower that the app marked as untrusted from
 * evidence: it also replaces the app's stored mark by a user decision row (see
 * [TowerStateStore.recordUserDecision]), because only the user removes that mark. The row, not a
 * deletion, keeps the evidence that the user saw from marking the tower again: the recorder reads
 * only evidence that is newer than the decision. The user stage is written first, so a stop between
 * the two writes still leaves the tower trusted. "Mark as untrusted" leaves the app's mark as it is.
 *
 * "Remove the app's mark" ([dismissAppMark]) is the same decision without a trust choice: the app's
 * mark goes, the tower is not marked trusted, and only newer evidence marks it again.
 */
class StoreTowerTrustOverrides(
    private val towers: TowerDao,
    private val states: TowerStateStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : TowerTrustOverrides {

    override suspend fun markTrusted(cellKey: String) {
        mark(cellKey, TowerTrustJson::withUserTrusted)
        states.recordUserDecision(cellKey, clock())
    }

    override suspend fun dismissAppMark(cellKey: String) {
        require(CellKeys.isValid(cellKey)) { "Only a tower with a cell key can be marked." }
        states.recordUserDecision(cellKey, clock())
    }

    override suspend fun markUntrusted(cellKey: String) = mark(cellKey, TowerTrustJson::withUserUntrusted)

    override suspend fun clearTrusted(cellKey: String) = clear(cellKey, TowerTrustJson::userTrusted)

    override suspend fun clearUntrusted(cellKey: String) = clear(cellKey, TowerTrustJson::userUntrusted)

    private suspend fun mark(cellKey: String, with: (String?) -> String) {
        val key = keyOf(cellKey) ?: throw IllegalArgumentException("Only a tower with a global ID can be marked.")
        val existing = towers.find(key.radio, key.mcc, key.mnc, key.area, key.cid, TowerRow.SOURCE_OWN)
        val id = existing?.id ?: towers.upsertTower(
            TowerRow(source = TowerRow.SOURCE_OWN, radio = key.radio, mcc = key.mcc, mnc = key.mnc, area = key.area, cid = key.cid),
        )
        // The row keeps the MNC as a number. A 3-digit MNC with a leading zero (001-004) would read
        // back as 2 digits, so its digit count goes into the trust stages. Any other MNC reads back
        // right from the number alone.
        val staged = with(existing?.trust)
        val trust = if (key.mnc < 100 && CellKeys.toProto(cellKey)?.mnc?.length == 3) TowerTrustJson.withMncDigits(staged, 3) else staged
        check(towers.updateTrust(id, trust)) { "The tower row is gone." }
    }

    private suspend fun clear(cellKey: String, holds: (String?) -> Boolean) {
        val key = keyOf(cellKey) ?: throw IllegalArgumentException("Only a tower with a global ID can be marked.")
        // No row means no choice was stored: there is nothing to remove.
        val existing = towers.find(key.radio, key.mcc, key.mnc, key.area, key.cid, TowerRow.SOURCE_OWN) ?: return
        if (!holds(existing.trust)) return
        check(towers.updateTrust(existing.id, TowerTrustJson.withoutUserTrusted(existing.trust))) { "The tower row is gone." }
    }

    internal companion object {
        /** The tower key of a canonical global cell key, or null for a local key. */
        fun keyOf(cellKey: String): TowerKeyOf? {
            val proto = CellKeys.toProto(cellKey) ?: return null
            val radio = CellKeys.netTypeOf(cellKey) ?: return null
            val mcc = proto.mcc.toIntOrNull() ?: return null
            val mnc = proto.mnc.toIntOrNull() ?: return null
            if (radio !in setOf("gsm", "umts", "lte", "nr")) return null
            return TowerKeyOf(radio, mcc, mnc, proto.tac_or_lac.toLong() and UINT32_MASK, proto.cell_id)
        }

        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
    }
}
