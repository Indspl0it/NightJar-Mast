package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Test
import kotlin.test.assertFailsWith

class RecorderStartTaskTest {

    private class LookupCalled : RuntimeException()

    @Test
    fun `the task runs at the recorder position and looks the wiring up only in start`() {
        var lookups = 0
        val task = RecorderStartTask(
            wiring = {
                lookups++
                // The real lookup builds the recorder. Here it stops the call, to show when it runs.
                throw LookupCalled()
            },
            scope = CoroutineScope(Job()),
        )

        assertThat(task.order).isEqualTo(AppStartOrder.RECORDER)
        assertThat(task.name).isEqualTo(RecorderStartModule.TASK_NAME)
        assertThat(lookups).isEqualTo(0)

        assertFailsWith<LookupCalled> { task.start() }
        assertThat(lookups).isEqualTo(1)
    }
}
