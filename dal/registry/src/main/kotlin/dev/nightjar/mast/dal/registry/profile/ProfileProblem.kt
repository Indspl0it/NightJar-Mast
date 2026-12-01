package dev.nightjar.mast.dal.registry.profile

/**
 * One reason why a profile file is not used. The Health screen shows these messages.
 *
 * @property file The asset path of the file, for example `devices/example-phone.json`, or a label
 *   such as `imported profile` for a file that is not an asset.
 * @property pointer The JSON pointer (RFC 6901) of the bad value. An empty string means the whole
 *   file.
 * @property message A short English sentence that says what is wrong. It never contains an
 *   identifier of the user or the phone.
 */
data class ProfileProblem(val file: String, val pointer: String, val message: String) {
    /** The message with the file and the pointer, for logs and the Health screen. */
    override fun toString(): String = if (pointer.isEmpty()) "$file: $message" else "$file $pointer: $message"
}
