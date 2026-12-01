package dev.nightjar.mast.ui.surface.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The last widget model that the trigger published. The widget shows it. */
internal object WidgetModels {
    private val state = MutableStateFlow<WidgetModel?>(null)

    /** The published model, or null before the first one in this process. */
    val latest: StateFlow<WidgetModel?> = state.asStateFlow()

    fun publish(model: WidgetModel) {
        state.value = model
    }
}

/**
 * Updates the home screen widget after each change of what it shows (verdict, network type, band,
 * monitoring chip, level, minute of the last check), without polling. Equal models give nothing,
 * and nothing is drawn while no widget exists. There is no timer and no wait.
 *
 * The app shell starts it once in the app process with the surface state.
 *
 * @param update redraws every widget with the model. The default updates all widgets of the app.
 */
class WidgetUpdateTrigger internal constructor(
    private val update: suspend (WidgetModel) -> Unit,
    private val hasWidgets: suspend () -> Boolean = { true },
) {
    /**
     * A trigger that updates the widgets of the app with [context]. With no widget on any home
     * screen it redraws nothing. The model is still published, so a widget added later shows it.
     */
    constructor(context: Context) : this(
        update = { _ -> NightJarWidget().updateAll(context.applicationContext) },
        hasWidgets = {
            GlanceAppWidgetManager(context.applicationContext)
                .getGlanceIds(NightJarWidget::class.java)
                .isNotEmpty()
        },
    )

    private val failed = AtomicLong(0)

    /** The number of redraws that the widget host refused. */
    val failedUpdates: Long
        get() = failed.get()

    /**
     * Follows [states] until the flow ends or the caller is cancelled. A failing state flow
     * publishes the "not known" model. A failed redraw is skipped; the next change tries again.
     */
    suspend fun follow(states: Flow<SurfaceProtection>) {
        val models = states.map { WidgetModel.from(it) }.catch { emit(WidgetModel.UNKNOWN) }.distinctUntilChanged()
        models.collect { model ->
            WidgetModels.publish(model)
            try {
                if (hasWidgets()) update(model)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // The widget host can refuse an update, for example while the launcher restarts.
                failed.incrementAndGet()
            }
        }
    }

    /** Starts [follow] in [scope]. Cancel the returned job to stop. */
    fun launchIn(scope: CoroutineScope, states: Flow<SurfaceProtection>): Job = scope.launch { follow(states) }
}
