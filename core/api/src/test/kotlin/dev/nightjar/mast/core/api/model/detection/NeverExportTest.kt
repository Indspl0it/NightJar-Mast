package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class NeverExportTest {

    @Test
    fun annotationIsKeptAtRunTime() {
        val retention = NeverExport::class.java.getAnnotation(java.lang.annotation.Retention::class.java)
        assertThat(retention.value).isEqualTo(java.lang.annotation.RetentionPolicy.RUNTIME)
    }

    @Test
    fun homeNetworkIsNeverExported() {
        val field = SimContext::class.java.getDeclaredField("homePlmn")
        assertThat(field.isAnnotationPresent(NeverExport::class.java)).isTrue()
    }

    @Test
    fun onlyTheHomeNetworkIsMarkedInTheSimContext() {
        val marked = SimContext::class.java.declaredFields
            .filter { it.isAnnotationPresent(NeverExport::class.java) }
            .map { it.name }
        assertThat(marked).containsExactly("homePlmn")
    }
}
