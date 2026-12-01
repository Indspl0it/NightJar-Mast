package dev.nightjar.mast.core.api.model.detection

/**
 * Returns null when this contract enum value is null or its `*_UNSPECIFIED` value, otherwise the
 * value itself.
 *
 * In the contract, `*_UNSPECIFIED` means "not known". The domain model writes "not known" as null,
 * so mappers call this function before they fill a nullable enum field.
 *
 * Wire enums have no `UNRECOGNIZED` constant. A message decoder keeps an enum number that this
 * build does not know in the message's unknown fields and sets the field to `*_UNSPECIFIED`, so
 * this function also maps an unknown number to null.
 *
 * @since apiLevel 1
 */
public fun <E : Enum<E>> E?.knownOrNull(): E? = if (this == null || isUnspecified()) null else this

private fun Enum<*>.isUnspecified(): Boolean = name.endsWith(UNSPECIFIED_SUFFIX)

/** Rejects the `*_UNSPECIFIED` value: the domain model writes "not known" as null. */
internal fun requireKnown(value: Enum<*>?, field: String) {
    require(value == null || !value.isUnspecified()) {
        "Write an unknown $field as null, not as ${value?.name}."
    }
}

private const val UNSPECIFIED_SUFFIX: String = "_UNSPECIFIED"
