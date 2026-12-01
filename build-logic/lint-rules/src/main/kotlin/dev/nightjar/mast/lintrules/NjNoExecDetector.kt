package dev.nightjar.mast.lintrules

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.ULiteralExpression

/** Reports command execution outside the one class that starts the root bridge. */
class NjNoExecDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UCallExpression::class.java, ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler = object : UElementHandler() {
        override fun visitCallExpression(node: UCallExpression) {
            val method = node.resolve() ?: return
            val owner = method.containingClass?.qualifiedName
            val isExec = method.name == "exec" && owner == "java.lang.Runtime"
            val isProcessBuilder = method.isConstructor && owner == "java.lang.ProcessBuilder"
            if ((isExec || isProcessBuilder) && !isAllowed(node)) {
                report(context, node, if (isExec) "Runtime.exec" else "ProcessBuilder")
            }
        }

        override fun visitLiteralExpression(node: ULiteralExpression) {
            val text = node.value as? String ?: return
            if (SU_COMMAND.matches(text) && !isAllowed(node)) {
                report(context, node, "The su command")
            }
        }
    }

    private fun isAllowed(node: UElement): Boolean = ModulePaths.outermostClassName(node) == ALLOWED_CLASS

    private fun report(context: JavaContext, node: UElement, what: String) {
        context.report(
            ISSUE,
            node,
            context.getLocation(node),
            "$what starts a process. Only BridgeLauncher may do this.",
        )
    }

    companion object {
        const val ALLOWED_CLASS = "dev.nightjar.mast.bridge.launcher.BridgeLauncher"

        // "su", "/system/xbin/su", "su -c ..." and the same with arguments.
        private val SU_COMMAND = Regex("""(?:/[\w./-]*/)?su(?:\s.*)?""")

        val ISSUE: Issue = Issue.create(
            id = "NjNoExec",
            briefDescription = "Command execution outside the bridge launcher",
            explanation = "No code may start a process or run a shell command, " +
                "except the class dev.nightjar.mast.bridge.launcher.BridgeLauncher in :bridge. " +
                "It starts the root bridge and nothing else.\n\n" +
                "This rule reports Runtime.exec, ProcessBuilder and the string su in any other class. " +
                "A generic way to run commands would turn the app into a root shell for any caller.",
            category = Category.SECURITY,
            priority = 10,
            severity = Severity.ERROR,
            implementation = Implementation(NjNoExecDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
