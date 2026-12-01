package dev.nightjar.mast.quality.static.structure

/**
 * Analyzer descriptors that had no positive and negative fixture when the fixture gate was added.
 * The gate skips them for now. A new descriptor is not on this list, so it fails without its
 * fixtures.
 *
 * The list only shrinks: when a detector gets both fixtures, the gate test fails until its entry
 * is removed here. Never add an entry for a new descriptor.
 */
internal val KNOWN_FIXTURE_GAPS: Set<String> = setOf()
