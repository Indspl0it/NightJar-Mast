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
import com.android.tools.lint.detector.api.XmlContext
import com.android.tools.lint.detector.api.XmlScanner
import com.android.tools.lint.detector.api.XmlScannerConstants
import com.intellij.psi.PsiMember
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.w3c.dom.Attr
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Reports colour values outside the design module. Colours come only from the theme in `:ui:design`.
 * The rule covers Kotlin and Java code (`Color(0x..)`, `Color.Red`, `Color.parseColor`) and
 * resource files (`#RRGGBB` values).
 */
class NjColorLiteralDetector : Detector(), SourceCodeScanner, XmlScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UCallExpression::class.java, USimpleNameReferenceExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (ModulePaths.isInModule(context, ModulePaths.DESIGN)) return null
        // Test stand-ins for the colour classes live in these packages. Real code never does.
        if (context.uastFile?.packageName in COLOR_LIBRARY_PACKAGES) return null
        return object : UElementHandler() {
            override fun visitCallExpression(node: UCallExpression) {
                val method = node.resolve() ?: return
                val owner = method.containingClass?.qualifiedName ?: return
                val isComposeColor = owner == COMPOSE_COLOR_FILE || (method.isConstructor && owner == COMPOSE_COLOR)
                val isFrameworkColor = owner == FRAMEWORK_COLOR && method.name in FRAMEWORK_FACTORIES
                if (!isComposeColor && !isFrameworkColor) return
                if (isComposeColor && method.name != "Color" && !method.isConstructor) return
                val hasConstant = node.valueArguments.any { ConstantEvaluator.evaluate(context, it) != null }
                if (isComposeColor && !hasConstant) return
                report(context, node, "Color(...)")
            }

            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression) {
                val member = node.resolve() as? PsiMember ?: return
                val owner = member.containingClass?.qualifiedName ?: return
                if (owner != COMPOSE_COLOR && owner != COMPOSE_COLOR_COMPANION && owner != FRAMEWORK_COLOR) return
                // Compose property getters look like "getRed-0d7_KjU". Java fields look like "RED".
                val name = member.name?.removePrefix("get")?.substringBefore('-') ?: return
                if (name in COMPOSE_CONSTANTS || name in FRAMEWORK_CONSTANTS) {
                    report(context, node, "Color.$name")
                }
            }
        }
    }

    private fun report(context: JavaContext, node: UElement, what: String) {
        context.report(
            CODE_ISSUE,
            node,
            context.getLocation(node),
            "$what is a colour value in code. Use a colour from the NjMastTheme in :ui:design.",
        )
    }

    override fun getApplicableElements(): Collection<String> = XmlScannerConstants.ALL

    override fun getApplicableAttributes(): Collection<String> = XmlScannerConstants.ALL

    override fun visitAttribute(context: XmlContext, attribute: Attr) {
        if (ModulePaths.isInModule(context, ModulePaths.DESIGN)) return
        if (attribute.namespaceURI == TOOLS_NAMESPACE) return
        if (HEX_COLOR.matches(attribute.value.trim())) {
            reportResource(context, attribute, attribute.value.trim())
        }
    }

    override fun visitElement(context: XmlContext, element: Element) {
        if (ModulePaths.isInModule(context, ModulePaths.DESIGN)) return
        if (element.tagName != "color" && element.tagName != "item") return
        val text = element.childNodes.let { nodes ->
            (0 until nodes.length).map { nodes.item(it) }
                .filter { it.nodeType == Node.TEXT_NODE }
                .joinToString("") { it.nodeValue.orEmpty() }
                .trim()
        }
        if (HEX_COLOR.matches(text)) reportResource(context, element, text)
    }

    private fun reportResource(context: XmlContext, node: Node, value: String) {
        context.report(
            RESOURCE_ISSUE,
            node,
            context.getLocation(node),
            "The value $value is a colour literal. Use a colour from the NjMastTheme in :ui:design.",
        )
    }

    companion object {
        private const val COMPOSE_COLOR = "androidx.compose.ui.graphics.Color"
        private const val COMPOSE_COLOR_COMPANION = "androidx.compose.ui.graphics.Color.Companion"
        private const val COMPOSE_COLOR_FILE = "androidx.compose.ui.graphics.ColorKt"
        private const val FRAMEWORK_COLOR = "android.graphics.Color"
        private const val TOOLS_NAMESPACE = "http://schemas.android.com/tools"

        private val COLOR_LIBRARY_PACKAGES = setOf("androidx.compose.ui.graphics", "android.graphics")

        private val FRAMEWORK_FACTORIES = setOf("parseColor", "rgb", "argb", "valueOf")

        private val COMPOSE_CONSTANTS = setOf(
            "Black", "DarkGray", "Gray", "LightGray", "White", "Red", "Green", "Blue",
            "Yellow", "Cyan", "Magenta",
        )

        private val FRAMEWORK_CONSTANTS = setOf(
            "BLACK", "DKGRAY", "GRAY", "LTGRAY", "WHITE", "RED", "GREEN", "BLUE",
            "YELLOW", "CYAN", "MAGENTA",
        )

        // #RGB, #ARGB, #RRGGBB and #AARRGGBB.
        private val HEX_COLOR = Regex("#(?:[0-9a-fA-F]{3,4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})")

        private const val EXPLANATION = "Colours, type, spacing and shapes come only from NjMastTheme in :ui:design. " +
            "No other module may name a colour value. This keeps one palette and one severity mark on each screen."

        val CODE_ISSUE: Issue = Issue.create(
            id = "NjColorLiteral",
            briefDescription = "Colour literal in code outside :ui:design",
            explanation = EXPLANATION + "\n\nThis rule reports Color(0x...), Color.Red and the other " +
                "named colours (but not Transparent), Color.parseColor, Color.rgb and Color.argb in code.",
            category = Category.CORRECTNESS,
            priority = 7,
            severity = Severity.ERROR,
            implementation = Implementation(NjColorLiteralDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )

        val RESOURCE_ISSUE: Issue = Issue.create(
            id = "NjColorLiteralResource",
            briefDescription = "Colour literal in a resource file outside :ui:design",
            explanation = EXPLANATION + "\n\nThis rule reports a #RRGGBB value in a resource file. " +
                "Refer to a theme colour instead.",
            category = Category.CORRECTNESS,
            priority = 7,
            severity = Severity.ERROR,
            implementation = Implementation(NjColorLiteralDetector::class.java, Scope.RESOURCE_FILE_SCOPE),
        )
    }
}
