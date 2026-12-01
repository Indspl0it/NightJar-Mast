package dev.nightjar.mast.lintrules

import com.android.tools.lint.detector.api.Context
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.getContainingUClass

/**
 * Tells which module a source file belongs to. Lint runs once for each module, so the rules read
 * the module from the project folder. The match uses the end of the project folder path, so a
 * checkout that sits in a folder with a module-like name does not confuse it.
 */
internal object ModulePaths {
    const val DOWNLOADER = "net/downloader"
    const val DESIGN = "ui/design"
    const val BACKEND = "backend"
    const val REPLAY = "replay"
    const val QUALITY_STATIC = "quality/static"

    private fun projectSegments(context: Context): List<String> =
        context.project.dir.path.replace('\\', '/').split('/').filter { it.isNotEmpty() }

    /**
     * Folders of the repository that hold modules. A folder path that ends with a module folder
     * belongs to that module only when the folder in front of it is not one of these: `core/replay`
     * is not the top-level `replay` module.
     */
    private val moduleGroupFolders = setOf("backend", "core", "dal", "hook", "net", "oem", "quality", "ui")

    /**
     * True when the project is the module in the module folder, for example `net/downloader`.
     *
     * A Gradle lint run knows the Gradle path of the module (`:net:downloader`), and that path
     * decides. Without a Gradle model (lint unit tests) the end of the project folder path decides,
     * and a module group folder in front of it means a different, nested module.
     */
    fun isInModule(context: Context, moduleFolder: String): Boolean {
        val gradlePath = context.project.buildModule?.modulePath
        if (gradlePath != null) {
            return gradlePath == ":" + moduleFolder.replace('/', ':')
        }
        val wanted = moduleFolder.split('/')
        val actual = projectSegments(context)
        if (actual.size < wanted.size || actual.takeLast(wanted.size) != wanted) return false
        val before = actual.getOrNull(actual.size - wanted.size - 1)
        return before == null || before !in moduleGroupFolders
    }

    /** True when the project folder is a direct child of the `backend` folder. */
    fun isInBackend(context: Context): Boolean {
        val actual = projectSegments(context)
        return actual.size >= 2 && actual[actual.size - 2] == BACKEND
    }

    /** The qualified name of the outermost class that holds this element, or null at file level. */
    fun outermostClassName(element: UElement): String? {
        var current: UClass? = element.getContainingUClass()
        while (current != null) {
            val outer = current.getContainingUClass() ?: break
            current = outer
        }
        return current?.qualifiedName
    }
}
