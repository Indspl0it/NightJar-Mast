package dev.nightjar.mast.replay.cli

/** A command line that cannot run. The message says what is wrong, in plain words. */
class UsageException(message: String) : Exception(message)

/**
 * The parsed command line: one command word, then options.
 *
 * Each option is `--name value` or `--name=value`. A flag (a name in [flags]) takes no value.
 * An option given twice, an unknown option or a missing value is a [UsageException].
 */
class CliArgs private constructor(
    val command: String,
    private val values: Map<String, String>,
    private val flags: Set<String>,
) {
    /** The value of [name], or null when it was not given. */
    fun value(name: String): String? = values[name]

    /** The value of [name]. Throws [UsageException] when it was not given. */
    fun required(name: String): String = values[name] ?: throw UsageException("Give --$name.")

    /** True when the flag [name] was given. */
    fun flag(name: String): Boolean = name in flags

    companion object {
        /** The most arguments read. A longer command line is refused. */
        const val MAX_ARGS: Int = 256

        /**
         * Parses [args] for a command that takes the options [options] and the flags [flagNames].
         * [command] is the first argument.
         */
        fun parse(args: List<String>, options: Set<String>, flagNames: Set<String>): CliArgs {
            if (args.size > MAX_ARGS) throw UsageException("The command line has more than $MAX_ARGS arguments.")
            val command = args.firstOrNull() ?: throw UsageException("Give a command: run, diff or suite.")
            val values = LinkedHashMap<String, String>()
            val flags = LinkedHashSet<String>()
            var index = 1
            while (index < args.size) {
                val word = args[index]
                if (!word.startsWith("--") || word.length == 2) throw UsageException("Not an option: $word")
                val body = word.substring(2)
                val equals = body.indexOf('=')
                val name = if (equals >= 0) body.substring(0, equals) else body
                when (name) {
                    in flagNames -> {
                        if (equals >= 0) throw UsageException("The flag --$name takes no value.")
                        if (!flags.add(name)) throw UsageException("The flag --$name is given more than once.")
                        index++
                    }
                    in options -> {
                        val value = if (equals >= 0) {
                            body.substring(equals + 1)
                        } else {
                            args.getOrNull(index + 1)?.takeUnless { it.startsWith("--") }
                                ?: throw UsageException("Give a value for --$name.")
                        }
                        if (value.isBlank()) throw UsageException("The value of --$name is empty.")
                        if (values.put(name, value) != null) throw UsageException("The option --$name is given more than once.")
                        index += if (equals >= 0) 1 else 2
                    }
                    else -> throw UsageException("The command $command has no option --$name.")
                }
            }
            return CliArgs(command, values, flags)
        }
    }
}
