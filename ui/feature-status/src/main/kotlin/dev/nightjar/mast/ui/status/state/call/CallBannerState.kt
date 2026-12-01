package dev.nightjar.mast.ui.status.state.call

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.design.component.kit.NjBannerIconAction
import dev.nightjar.mast.ui.status.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The Status banner "A call is active". While a call is active NightJar makes no change, so the
 * banner says it once and says when the changes run. It shows for a normal call and for an
 * emergency call alike, and it ends with the call. The user can fold it to one line.
 *
 * It only reads the call context. It has no control: nothing here changes a setting.
 */
class CallBannerProvider(calls: CallContext) : StateSlotProvider {
    override val id: String = "call"
    override val slot: StateSlotKey = StateSlotKey.STATUS_BANNER
    override val priority: Int = PRIORITY

    override val visible: Flow<Boolean> = calls.state.map { it != CallActivity.IDLE }.distinctUntilChanged()

    @Composable
    override fun Content() {
        // A new call shows the banner open again: the state lives only while the banner shows.
        var expanded by rememberSaveable { mutableStateOf(true) }
        CallBanner(expanded = expanded, onToggle = { expanded = !expanded })
    }

    companion object {
        /** Below the modem banners, above the lockdown chip. */
        const val PRIORITY: Int = 450
    }
}

/**
 * The banner card. [expanded] shows the title and the explanation, folded shows the title only. The
 * whole row is one button, and it tells TalkBack whether it is open.
 */
@Composable
fun CallBanner(expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val state = stringResource(if (expanded) R.string.state_call_expanded else R.string.state_call_folded)
    NjBanner(
        text = stringResource(R.string.state_call_title),
        modifier = modifier.fillMaxWidth().semantics { stateDescription = state },
        icon = "call",
        sub = if (expanded) stringResource(R.string.state_call_body) else null,
        compact = !expanded,
        iconAction = NjBannerIconAction(
            icon = if (expanded) "expand_less" else "expand_more",
            contentDescription = stringResource(if (expanded) R.string.state_call_fold else R.string.state_call_more),
            onClick = onToggle,
        ),
    )
}

@Module
@InstallIn(SingletonComponent::class)
object CallBannerModule {
    @Provides
    @IntoSet
    fun banner(calls: CallContext): StateSlotProvider = CallBannerProvider(calls)
}
