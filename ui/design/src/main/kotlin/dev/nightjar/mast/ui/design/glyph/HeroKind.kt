package dev.nightjar.mast.ui.design.glyph

/** The verdict state that the budget and the status models map a hero to. */
enum class HeroKind {
    /** Secure: shown in the ok hue. */
    Ok,

    /** Suspicious: shown in the warn hue. */
    Warn,

    /** Threat: shown in the bad hue. */
    Bad,

    /** Health screen: shown in `primary`. */
    Health,
}
