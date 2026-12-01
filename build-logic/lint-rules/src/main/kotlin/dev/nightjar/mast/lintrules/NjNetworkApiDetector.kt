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
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.evaluateString
import org.jetbrains.uast.getQualifiedName

/** Reports network access outside the downloader module. */
class NjNetworkApiDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UCallExpression::class.java, UImportStatement::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (ModulePaths.isInModule(context, ModulePaths.DOWNLOADER)) return null
        return object : UElementHandler() {
            override fun visitCallExpression(node: UCallExpression) {
                // A call into an HTTP client library, also with a fully qualified name and no
                // import. A class with only its default constructor has no method to resolve, so
                // the class reference of the call names it.
                val method = node.resolve()
                val clientOwner = method?.containingClass?.qualifiedName ?: node.classReference?.getQualifiedName()
                if (clientOwner != null && BANNED_IMPORT_PREFIXES.any { clientOwner.startsWith(it) }) {
                    report(context, node, clientOwner)
                    return
                }
                if (method == null) return
                val owner = method.containingClass?.qualifiedName ?: return
                when {
                    method.isConstructor && owner in BANNED_CONSTRUCTORS -> report(context, node, owner)
                    method.name == "openConnection" && owner == "java.net.URL" ->
                        report(context, node, "URL.openConnection")
                    method.name == "loadUrl" && owner == "android.webkit.WebView" && !loadsLocalFile(node) ->
                        report(context, node, "WebView.loadUrl")
                }
            }

            override fun visitImportStatement(node: UImportStatement) {
                val name = node.importReference?.asSourceString() ?: return
                if (name in BANNED_IMPORT_CLASSES || BANNED_IMPORT_PREFIXES.any { name.startsWith(it) }) {
                    report(context, node, name)
                }
            }
        }
    }

    private fun loadsLocalFile(call: UCallExpression): Boolean =
        call.valueArguments.firstOrNull()?.evaluateString()?.startsWith("file:") == true

    private fun report(context: JavaContext, node: UElement, what: String) {
        context.report(
            ISSUE,
            node,
            context.getLocation(node),
            "$what is a network API. Only :net:downloader may use it.",
        )
    }

    companion object {
        private val BANNED_CONSTRUCTORS = setOf(
            "java.net.Socket",
            "java.net.DatagramSocket",
            "java.net.MulticastSocket",
        )

        private val BANNED_IMPORT_CLASSES = setOf(
            "java.net.HttpURLConnection",
            "javax.net.ssl.HttpsURLConnection",
            "javax.net.SocketFactory",
            "javax.net.ssl.SSLSocketFactory",
            "javax.net.ServerSocketFactory",
            "javax.net.ssl.SSLServerSocketFactory",
            "java.net.ServerSocket",
        )

        // Platform HTTP, OkHttp, Ktor client, Retrofit, Cronet, Volley and Apache HttpClient.
        private val BANNED_IMPORT_PREFIXES = listOf(
            "android.net.http.",
            "okhttp3.",
            "io.ktor.client.",
            "retrofit2.",
            "org.chromium.net.",
            "com.android.volley.",
            "org.apache.http.client.",
            "org.apache.hc.client5.",
        )

        val ISSUE: Issue = Issue.create(
            id = "NjNetworkApi",
            briefDescription = "Network API outside the downloader module",
            explanation = "Only :net:downloader may open network connections. All other modules stay offline.\n\n" +
                "This rule reports code outside :net:downloader that names one of these: " +
                "URL.openConnection, HttpURLConnection, HttpsURLConnection, Socket, DatagramSocket, " +
                "a SocketFactory class, android.net.http, WebView.loadUrl with a URL that is not a " +
                "file: URL, or a client class of OkHttp, Ktor, Retrofit, Cronet, Volley or Apache HttpClient.\n\n" +
                "Some libraries bring an HTTP client with them. MapLibre brings OkHttp. " +
                "This rule sees code and does not see the classpath. It reports code that names an " +
                "HTTP client. It does not report a library that only sits on the classpath. " +
                "The map module :ui:feature-map may depend on MapLibre, and MapLibre may keep its OkHttp. " +
                "This is the only exception in checkModuleDependencies. MapLibre itself requests the " +
                "base map tiles from the one allowed tile host. The map module's own code must never " +
                "name OkHttp or any other HTTP client, so this rule reports such code in the map module too. " +
                "The build task checkModuleDependencies looks at the classpath. This rule looks at usage.",
            category = Category.SECURITY,
            priority = 9,
            severity = Severity.ERROR,
            implementation = Implementation(NjNetworkApiDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
