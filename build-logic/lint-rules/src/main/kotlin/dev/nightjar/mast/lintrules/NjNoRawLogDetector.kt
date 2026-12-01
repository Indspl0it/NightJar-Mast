package dev.nightjar.mast.lintrules

import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiMethod
import org.jetbrains.uast.UCallExpression

/** Reports logging that bypasses the redacting logger. */
class NjNoRawLogDetector : Detector(), SourceCodeScanner {
    override fun getApplicableMethodNames(): List<String> =
        listOf("v", "d", "i", "w", "e", "wtf", "println", "print")

    override fun visitMethodCall(context: JavaContext, node: UCallExpression, method: PsiMethod) {
        val owner = method.containingClass?.qualifiedName
        val isLog = owner == "android.util.Log" && method.name in LOG_METHODS
        val isConsole = method.name in CONSOLE_METHODS &&
            (owner == "kotlin.io.ConsoleKt" || owner == "java.io.PrintStream")
        if (!isLog && !isConsole) return
        if (isExempt(context, node)) return
        context.report(
            ISSUE,
            node,
            context.getLocation(node),
            "${method.name} writes to the log without redaction. Use NjLog.",
        )
    }

    /**
     * The redacting logger, the Android log sink, and the two JVM tool modules (the replay command
     * line and the static checks) may write. Those modules print on purpose.
     */
    private fun isExempt(context: JavaContext, node: UCallExpression): Boolean {
        if (ModulePaths.isInModule(context, ModulePaths.REPLAY)) return true
        if (ModulePaths.isInModule(context, ModulePaths.QUALITY_STATIC)) return true
        val outer = ModulePaths.outermostClassName(node) ?: return false
        return outer == ALLOWED_CLASS || outer.substringAfterLast('.').endsWith(ANDROID_SINK_SUFFIX)
    }

    companion object {
        private const val ANDROID_SINK_SUFFIX = "AndroidLogSink"
        const val ALLOWED_CLASS = "dev.nightjar.mast.core.api.security.NjLog"

        private val LOG_METHODS = setOf("v", "d", "i", "w", "e", "wtf", "println")
        private val CONSOLE_METHODS = setOf("println", "print")

        val ISSUE: Issue = Issue.create(
            id = "NjNoRawLog",
            briefDescription = "Raw logging outside NjLog",
            explanation = "Identifiers must reach logs only through the redacting logger " +
                "dev.nightjar.mast.core.api.security.NjLog.\n\n" +
                "This rule reports android.util.Log calls, println and print in any other class. " +
                "These stay exempt: the modules :replay and :quality:static, and any class " +
                "whose name ends with AndroidLogSink.",
            category = Category.SECURITY,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(NjNoRawLogDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
