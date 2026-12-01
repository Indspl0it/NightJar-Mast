package dev.nightjar.mast.hook.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiPackage
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UQualifiedReferenceExpression
import org.jetbrains.uast.USimpleNameReferenceExpression
import org.jetbrains.uast.UTypeReferenceExpression
import org.jetbrains.uast.UVariable

/**
 * Reports hook payload and plug-in code that uses Hilt, Compose, `:core:api`, a `:core` runtime
 * module, the app module or another NightJar module. [PayloadIsolationRule] holds the rule itself.
 *
 * A file is checked when its package or its folder is an isolated package, so a file with a wrong
 * package statement in the payload folder is still checked. Test sources are not checked: they
 * never run in the phone process.
 *
 * The detector looks at imports (also star and alias imports), fully qualified names in code (also
 * names that do not resolve), annotations, super types, type references, the classes that own
 * called methods and read fields, and the types that calls and fields give. It reports at most one
 * problem for each source line, so one forbidden name gives one error, not one for each part.
 *
 * No annotation can suppress the issue (`@Suppress`, `@SuppressLint`). Only a change to `lint.xml`
 * or to a lint baseline can disable it. Those files are build configuration, and CI review covers them.
 */
class PayloadIsolationDetector :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(
        UImportStatement::class.java,
        UCallExpression::class.java,
        USimpleNameReferenceExpression::class.java,
        UQualifiedReferenceExpression::class.java,
        UTypeReferenceExpression::class.java,
        UAnnotation::class.java,
        UClass::class.java,
        UMethod::class.java,
        UVariable::class.java,
    )

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        // Lint marks test sources in a Gradle run. The path check also covers runs without a Gradle
        // model, where lint can see a test file as a main source.
        if (context.isTestSource || PayloadIsolationRule.isTestSourcePath(context.file.path)) return null
        val packageName = context.uastFile?.packageName.orEmpty()
        val isolated = PayloadIsolationRule.isIsolatedPackage(packageName) ||
            PayloadIsolationRule.isIsolatedPath(context.file.path)
        return if (isolated) Handler(context) else null
    }

    private class Handler(private val context: JavaContext) : UElementHandler() {
        /** Source lines that already have a report. Bounded by the number of lines in the file. */
        private val reportedLines = HashSet<Int>()

        override fun visitImportStatement(node: UImportStatement) {
            val name = importedName(node) ?: return
            check(node, name)
        }

        override fun visitCallExpression(node: UCallExpression) {
            checkResolved(node, node.resolve())
            checkResolved(node, node.classReference?.resolve())
            node.returnType?.let { checkType(node, it, depth = 0) }
        }

        override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression) {
            checkResolved(node, node.resolve())
        }

        override fun visitQualifiedReferenceExpression(node: UQualifiedReferenceExpression) {
            checkResolved(node, node.resolve())
            // Only the outermost name of a chain is checked as text, so the parts are not reported one by one.
            if ((node.uastParent as? UQualifiedReferenceExpression)?.receiver == node) return
            if (startsWithPackageOrUnknownName(node)) {
                dottedName(node)?.let { check(node, it) }
            }
        }

        override fun visitTypeReferenceExpression(node: UTypeReferenceExpression) {
            checkType(node, node.type, depth = 0)
            // A type alias resolves to the type it names, so every dotted name written in the type
            // (also inside type arguments) is checked as text too.
            val written = node.sourcePsi?.text ?: return
            DOTTED_NAME.findAll(written).forEach { check(node, it.value) }
        }

        override fun visitAnnotation(node: UAnnotation) {
            node.qualifiedName?.let { check(node, it) }
            checkResolved(node, node.resolve())
        }

        // Declarations report at their name, so an annotation line above them keeps its own report.
        override fun visitMethod(node: UMethod) {
            node.returnType?.let { checkType(node, it, depth = 0, atName = true) }
        }

        // Parameters, local variables, fields and properties. An inferred type is checked too, so
        // `val x = allowedCall()` cannot bring a forbidden type in without naming it.
        override fun visitVariable(node: UVariable) {
            checkType(node, node.type, depth = 0, atName = true)
        }

        override fun visitClass(node: UClass) {
            node.javaPsi.superTypes.forEach { checkType(node, it, depth = 0, atName = true) }
        }

        private fun checkResolved(node: UElement, resolved: PsiElement?) {
            when (resolved) {
                is PsiClass -> checkClass(node, resolved)
                is PsiMember -> {
                    resolved.containingClass?.let { checkClass(node, it) }
                    if (resolved is PsiField) checkType(node, resolved.type, depth = 0)
                }
                // A package alone carries no code. The text check of qualified names covers its use.
                is PsiPackage -> Unit
                else -> Unit
            }
        }

        private fun checkClass(node: UElement, psiClass: PsiClass) {
            // Local and anonymous classes have no qualified name. They live in the checked file itself.
            val name = psiClass.qualifiedName ?: return
            check(node, name)
        }

        private fun checkType(node: UElement, type: PsiType, depth: Int, atName: Boolean = false) {
            if (depth > MAX_TYPE_DEPTH) return
            when (type) {
                is PsiArrayType -> checkType(node, type.componentType, depth + 1, atName)
                is PsiWildcardType -> type.bound?.let { checkType(node, it, depth + 1, atName) }
                is PsiClassType -> {
                    // A type parameter resolves to a class without a qualified name. Its text has no dot.
                    val name = type.resolve()?.qualifiedName ?: type.canonicalText
                    check(node, name, atName)
                    type.parameters.forEach { checkType(node, it, depth + 1, atName) }
                }
                else -> Unit
            }
        }

        private fun check(node: UElement, name: String, atName: Boolean = false) {
            val kind = PayloadIsolationRule.violation(name) ?: return
            val location = if (atName) context.getNameLocation(node) else context.getLocation(node)
            val line = location.start?.line
            if (line != null && !reportedLines.add(line)) return
            context.report(ISSUE, node, location, PayloadIsolationRule.message(name, kind))
        }
    }

    companion object {
        /** Deepest nesting of type arguments that the detector follows, so a strange type cannot loop. */
        private const val MAX_TYPE_DEPTH = 8

        /** A name with at least one dot, such as `dagger.Lazy` or `dev.nightjar.mast.detection.Detector`. */
        private val DOTTED_NAME = Regex("""[A-Za-z_][A-Za-z0-9_]*(?:\s*\.\s*[A-Za-z_][A-Za-z0-9_]*)+""")

        /** The name an import statement imports: a class, a member or, for a star import, a package. */
        internal fun importedName(node: UImportStatement): String? {
            node.importReference?.asSourceString()?.let { return it }
            val text = node.sourcePsi?.text ?: return null
            return text
                .removePrefix("import")
                .trim()
                .removePrefix("static ")
                .substringBefore(" as ")
                .removeSuffix(";")
                .trim()
                .takeIf { it.isNotEmpty() }
        }

        /**
         * True when the leftmost part of a qualified chain is a package or does not resolve. Then the
         * chain is a fully qualified name. When it is a variable, a parameter, a class or a call, the
         * resolution checks cover the chain, and the text could match a forbidden name by chance (a
         * parameter named `dagger`).
         */
        private fun startsWithPackageOrUnknownName(node: UQualifiedReferenceExpression): Boolean {
            var head: UExpression = node
            while (head is UQualifiedReferenceExpression) head = head.receiver
            if (head !is USimpleNameReferenceExpression) return false
            val resolved = head.resolve()
            return resolved == null || resolved is PsiPackage
        }

        /**
         * The dotted name of a qualified chain, up to the first part that is not a plain name. For a
         * call at the end, the name of the called function or class is added.
         */
        private fun dottedName(expression: UExpression): String? = when (expression) {
            is USimpleNameReferenceExpression -> expression.identifier
            is UQualifiedReferenceExpression -> {
                val receiver = dottedName(expression.receiver)
                val selector = when (val part = expression.selector) {
                    is USimpleNameReferenceExpression -> part.identifier
                    is UCallExpression -> part.methodName?.takeUnless { '<' in it }
                    else -> null
                }
                when {
                    receiver == null -> null
                    selector == null -> receiver
                    else -> "$receiver.$selector"
                }
            }
            else -> null
        }

        val ISSUE: Issue = Issue.create(
            id = "NjHookPayloadIsolation",
            briefDescription = "Hook payload code uses a module that it must not use",
            explanation = "Hook payload and plug-in code runs inside the phone process and the other scoped " +
                "processes. A fault or a large library in that code can stop telephony.\n\n" +
                "This rule checks every file in the packages dev.nightjar.mast.hook.payload and " +
                "dev.nightjar.mast.hook.plugins, and every file in their source folders. These files may use " +
                "the hook module, :contract with its protobuf classes, the :dal:api constants and the stub " +
                "projects. They must not use Hilt, Compose, :core:api, a :core runtime module, the app module " +
                "or any other NightJar module.\n\n" +
                "The rule checks imports, fully qualified names, annotations, super types, type references, " +
                "called methods, read fields and the types that they give. It does not check test sources.\n\n" +
                "To share code with the app, put it in :contract or :dal:api. To use a value from the app at " +
                "run time, send it to the hook over the binder connection.\n\n" +
                "An annotation in the source cannot suppress this rule. A change to lint.xml or to a lint " +
                "baseline can disable it. Those files are build configuration, and CI review covers them.",
            category = Category.CORRECTNESS,
            priority = 9,
            severity = Severity.ERROR,
            implementation = Implementation(PayloadIsolationDetector::class.java, Scope.JAVA_FILE_SCOPE),
            // An empty list means that no annotation can suppress the issue (@Suppress, @SuppressLint).
            suppressAnnotations = emptyList(),
        )
    }
}
