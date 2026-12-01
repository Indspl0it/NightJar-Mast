package dev.nightjar.mast.hook.core

import java.lang.reflect.Method

/** Reads a system property through the hidden `android.os.SystemProperties`. Null on any failure. */
internal fun readSystemProperty(name: String): String? = SystemPropertyReader.read(name)

/**
 * Registers [callback] for the system property change event of this process
 * (`SystemProperties.addChangeCallback`). Android runs it when a root caller sends the property
 * change notice (`service call activity 1599295570`) after it set a property. Returns false when
 * the callback cannot be registered. Nothing polls.
 */
internal fun onSystemPropertiesChanged(callback: Runnable): Boolean = SystemPropertyReader.onChange(callback)

/**
 * Looks up `SystemProperties.get(String, String)` once and keeps the result. A failed lookup is
 * kept too, so a process without the class never repeats the reflection.
 */
private object SystemPropertyReader {
    private val getter: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    fun read(name: String): String? = try {
        getter?.invoke(null, name, "") as? String
    } catch (_: Throwable) {
        null
    }

    fun onChange(callback: Runnable): Boolean = try {
        Class.forName("android.os.SystemProperties")
            .getMethod("addChangeCallback", Runnable::class.java)
            .invoke(null, callback)
        true
    } catch (_: Throwable) {
        false
    }
}
