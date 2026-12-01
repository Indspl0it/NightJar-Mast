package dev.nightjar.mast.core.api.feature

/**
 * Supplies every feature descriptor that the installed modules ship.
 *
 * The implementation finds descriptors by asset discovery: it reads every file that matches
 * [ASSET_GLOB] in every module and decodes it with [FeatureDescriptorYaml]. There is no central
 * list of features. A module adds a feature by adding one file named [fileNameFor] its ID.
 *
 * @since apiLevel 1
 */
public interface FeatureDescriptorSource {
    /**
     * Returns every valid descriptor, at most one for each [FeatureDescriptor.id].
     * A file that is not valid is left out and reported by the implementation.
     *
     * @since apiLevel 1
     */
    public suspend fun descriptors(): List<FeatureDescriptor>

    /** @since apiLevel 1 */
    public companion object {
        /**
         * The asset folder that holds feature descriptors.
         *
         * @since apiLevel 1
         */
        public const val ASSET_DIRECTORY: String = "features"

        /**
         * The pattern of the asset paths that hold feature descriptors.
         *
         * @since apiLevel 1
         */
        public const val ASSET_GLOB: String = "assets/features/*.yaml"

        /**
         * Returns the descriptor file name for [id]: the ID with dashes in place of underscores,
         * then `.yaml`. For example `block_2g` gives `block-2g.yaml`.
         *
         * @since apiLevel 1
         */
        public fun fileNameFor(id: String): String = id.replace('_', '-') + ".yaml"
    }
}
