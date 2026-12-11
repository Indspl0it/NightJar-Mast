package dev.nightjar.mast.hook.ksp

import com.google.devtools.ksp.KSApiFeatures
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getConstructors
import com.google.devtools.ksp.isAbstract
import com.google.devtools.ksp.isLocal
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.validate

/** Registers [HookIndexProcessor] with KSP (see `META-INF/services`). */
class HookIndexProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        HookIndexProcessor(environment.codeGenerator, environment.logger)
}

/**
 * Collects every class marked with the NjHook annotation and writes the plug-in index once, after
 * the last round. A marked class that is not a usable plug-in fails the build with a message that
 * names it, so a broken plug-in can never be skipped in silence.
 */
class HookIndexProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {
    private val entries = LinkedHashMap<String, HookIndexSource.Entry>()
    private val sources = LinkedHashSet<KSFile>()
    private var written = false

    /** Symbols the last round could not resolve. KSP offers them again in the next round. */
    private var deferred: List<KSAnnotated> = emptyList()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val pending = ArrayList<KSAnnotated>()
        for (symbol in resolver.getSymbolsWithAnnotation(HookIndexSource.ANNOTATION)) {
            if (!symbol.validate(apiFeatures = KSApiFeatures.DEFAULT)) {
                pending += symbol
                continue
            }
            val declaration = symbol as? KSClassDeclaration
            if (declaration == null) {
                logger.error("NjHook goes on a class or an object only", symbol)
                continue
            }
            val entry = check(declaration) ?: continue
            entries[entry.qualifiedName] = entry
            declaration.containingFile?.let { sources += it }
        }
        deferred = pending
        return pending
    }

    override fun finish() {
        if (written) return
        written = true
        // A marked class that never resolved would be left out of the index in silence.
        for (symbol in deferred) {
            val name = (symbol as? KSClassDeclaration)?.qualifiedName?.asString() ?: symbol.toString()
            logger.error("NjHook class has types that do not resolve: $name", symbol)
        }
        val dependencies = Dependencies(aggregating = true, *sources.toTypedArray())
        codeGenerator.createNewFile(dependencies, HookIndexSource.PACKAGE, HookIndexSource.CLASS_NAME)
            .bufferedWriter(Charsets.UTF_8)
            .use { it.write(HookIndexSource.render(entries.values)) }
    }

    /** Returns the index entry, or logs an error and returns null when the class is not usable. */
    private fun check(declaration: KSClassDeclaration): HookIndexSource.Entry? {
        val name = declaration.qualifiedName?.asString()
        if (name == null || declaration.isLocal()) {
            logger.error("NjHook class must be a top-level or nested class with a name", declaration)
            return null
        }
        val isObject = declaration.classKind == ClassKind.OBJECT
        if (declaration.classKind != ClassKind.CLASS && !isObject) {
            logger.error("NjHook goes on a class or an object only: $name", declaration)
            return null
        }
        if (declaration.isAbstract()) {
            logger.error("NjHook class must not be abstract: $name", declaration)
            return null
        }
        if (Modifier.INNER in declaration.modifiers) {
            logger.error("NjHook class must not be an inner class: $name", declaration)
            return null
        }
        if (isNotVisible(declaration)) {
            logger.error("NjHook class and its outer classes must be public or internal: $name", declaration)
            return null
        }
        val implementsPlugin = declaration.getAllSuperTypes().any {
            it.declaration.qualifiedName?.asString() == HookIndexSource.PLUGIN_INTERFACE
        }
        if (!implementsPlugin) {
            logger.error("NjHook class must implement HookPlugin: $name", declaration)
            return null
        }
        if (!isObject) {
            val hasNoArgConstructor = declaration.getConstructors().any { constructor ->
                constructor.parameters.isEmpty() &&
                    !constructor.isPrivate() &&
                    Modifier.PROTECTED !in constructor.modifiers
            }
            if (!hasNoArgConstructor) {
                logger.error("NjHook class needs a public no-argument constructor: $name", declaration)
                return null
            }
        }
        return HookIndexSource.Entry(name, isObject)
    }

    private fun isNotVisible(declaration: KSClassDeclaration): Boolean {
        var current: KSClassDeclaration? = declaration
        while (current != null) {
            if (current.isPrivate() || Modifier.PROTECTED in current.modifiers) return true
            current = current.parentDeclaration as? KSClassDeclaration
        }
        return false
    }
}
