package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [CheckDetailReader].
 *
 * A family with no stored detail reads as not seen, with no detectors. [setMute] changes only the
 * mute of a family and keeps the rest of its detail.
 */
public class FakeCheckDetailReader(
    details: List<CheckDetail> = emptyList(),
) : CheckDetailReader {
    private val state = MutableStateFlow(details.associateBy { it.kind })

    init {
        require(details.size == state.value.size) { "Each check family has one detail." }
    }

    override fun check(kind: CheckKind): Flow<CheckDetail> =
        state.map { it[kind] ?: CheckDetail(kind, CheckState.NOT_SEEN, emptyList()) }.distinctUntilChanged()

    /** Adds [detail], or replaces the stored detail of the same family. */
    public fun setDetail(detail: CheckDetail) {
        state.update { it + (detail.kind to detail) }
    }

    /** Mutes the family, or unmutes it when [mute] is null. */
    public fun setMute(kind: CheckKind, mute: CheckMute?) {
        state.update { map ->
            val detail = map[kind] ?: CheckDetail(kind, CheckState.NOT_SEEN, emptyList())
            map + (kind to detail.copy(mute = mute))
        }
    }

    public companion object {
        /** A reader seeded with the detail of the identity check: 4 of 6 detectors run. */
        public fun seeded(): FakeCheckDetailReader = FakeCheckDetailReader(listOf(ReadModelSeed.identityCheck()))
    }
}
