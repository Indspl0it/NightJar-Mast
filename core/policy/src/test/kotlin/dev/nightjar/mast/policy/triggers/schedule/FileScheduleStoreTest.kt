package dev.nightjar.mast.policy.triggers.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.DayOfWeek
import java.time.LocalTime

@OptIn(ExperimentalCoroutinesApi::class)
class FileScheduleStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val night = Schedule(
        "night",
        setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
        LocalTime.of(22, 0),
        LocalTime.of(7, 0),
        ScheduleTarget.ToLevel(Level.LOCKDOWN),
    )
    private val travel = Schedule(
        "travel",
        setOf(DayOfWeek.SATURDAY),
        LocalTime.of(6, 30),
        LocalTime.of(20, 0),
        ScheduleTarget.ToValues(mapOf("block_2g" to PresetValue.On)),
        enabled = false,
    )

    private fun TestScope.store(file: File) = FileScheduleStore(file, StandardTestDispatcher(testScheduler))

    @Test
    fun `schedules survive a restart`() = runTest {
        val file = File(folder.root, "policy/schedules.json")
        val first = store(file)
        assertThat(first.schedules.first()).isEmpty()
        assertThat(first.put(night)).isTrue()
        assertThat(first.put(travel)).isTrue()
        assertThat(store(file).schedules.first()).containsExactly(night, travel).inOrder()
    }

    @Test
    fun `put replaces a schedule with the same ID and remove deletes it`() = runTest {
        val store = store(File(folder.root, "schedules.json"))
        store.put(night)
        store.put(night.copy(enabled = false))
        assertThat(store.schedules.first()).containsExactly(night.copy(enabled = false))
        assertThat(store.remove("night")).isTrue()
        assertThat(store.remove("night")).isFalse()
        assertThat(store.schedules.first()).isEmpty()
    }

    @Test
    fun `a full list takes no new schedule`() = runTest {
        val store = store(File(folder.root, "schedules.json"))
        repeat(Schedule.MAX_SCHEDULES) { store.put(night.copy(id = "s$it")) }
        assertThat(store.put(night.copy(id = "one_more"))).isFalse()
        assertThat(store.schedules.first()).hasSize(Schedule.MAX_SCHEDULES)
    }

    @Test
    fun `records that are not valid are skipped`() = runTest {
        val file = folder.newFile("schedules.json")
        file.writeText(
            """
            [
              {"id": "night", "days": [1, 5], "start": 1320, "end": 420, "level": "lockdown"},
              {"id": "bad_day", "days": [8], "start": 0, "end": 60, "level": "guard"},
              {"id": "same_time", "days": [1], "start": 60, "end": 60, "level": "guard"},
              {"id": "no_target", "days": [1], "start": 0, "end": 60},
              {"id": "both", "days": [1], "start": 0, "end": 60, "level": "guard", "values": {"block_2g": "on"}},
              {"id": "Bad ID", "days": [1], "start": 0, "end": 60, "level": "guard"}
            ]
            """.trimIndent(),
        )
        assertThat(store(file).schedules.first()).containsExactly(night)
    }

    @Test
    fun `a broken or too large file reads as no schedules`() = runTest {
        val broken = folder.newFile("broken.json").apply { writeText("{not json") }
        assertThat(store(broken).schedules.first()).isEmpty()
        val large = folder.newFile("large.json").apply { writeText(" ".repeat(70_000) + "[]") }
        assertThat(store(large).schedules.first()).isEmpty()
    }
}
