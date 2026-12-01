package dev.nightjar.mast.lintrules

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.ConstantEvaluator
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
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.UVariable

/** Reports modem socket and diagnostic device access outside the backend modules. */
class NjNoQipcrtrDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(
        UCallExpression::class.java,
        ULiteralExpression::class.java,
        UVariable::class.java,
        USimpleNameReferenceExpression::class.java,
    )

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (ModulePaths.isInBackend(context)) return null
        return object : UElementHandler() {
            override fun visitCallExpression(node: UCallExpression) {
                val method = node.resolve() ?: return
                if (method.name == "socket" && method.containingClass?.qualifiedName == "android.system.Os") {
                    val domain = node.valueArguments.firstOrNull()?.let { ConstantEvaluator.evaluate(context, it) }
                    if ((domain as? Number)?.toInt() == AF_QIPCRTR) {
                        report(context, node, "An AF_QIPCRTR socket")
                    }
                }
            }

            override fun visitLiteralExpression(node: ULiteralExpression) {
                val text = node.value as? String ?: return
                if (text == DIAG_DEVICE || text.startsWith("$DIAG_DEVICE/")) {
                    report(context, node, "The path $DIAG_DEVICE")
                }
            }

            override fun visitVariable(node: UVariable) {
                if (node.name == QIPCRTR_NAME) report(context, node, QIPCRTR_NAME)
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression) {
                if (node.identifier == QIPCRTR_NAME) report(context, node, QIPCRTR_NAME)
            }
        }
    }

    private fun report(context: JavaContext, node: UElement, what: String) {
        context.report(
            ISSUE,
            node,
            context.getLocation(node),
            "$what is modem access. Only the :backend modules may use it. Ask the bridge instead.",
        )
    }

    companion object {
        private const val AF_QIPCRTR = 42
        private const val QIPCRTR_NAME = "AF_QIPCRTR"
        private const val DIAG_DEVICE = "/dev/diag"

        val ISSUE: Issue = Issue.create(
            id = "NjNoQipcrtr",
            briefDescription = "Modem socket or diagnostic device outside the backend modules",
            explanation = "The root bridge owns all modem sockets. " +
                "Code outside the :backend modules must not open a QRTR socket or the diagnostic device.\n\n" +
                "This rule reports a socket call with the domain number 42, the name AF_QIPCRTR " +
                "and the path /dev/diag. The backend modules talk to the bridge through its client.",
            category = Category.SECURITY,
            priority = 9,
            severity = Severity.ERROR,
            implementation = Implementation(NjNoQipcrtrDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
