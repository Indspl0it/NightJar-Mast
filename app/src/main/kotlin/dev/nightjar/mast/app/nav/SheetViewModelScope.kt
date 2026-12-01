package dev.nightjar.mast.app.nav

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.enableSavedStateHandles
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import dev.nightjar.mast.core.api.security.NjLog

private const val TAG = "NjSheetScope"

/**
 * The view model owner of one sheet opening. A sheet is drawn outside the navigation graph, so
 * without this owner its view models would live on the activity and keep their state for the next
 * opening. This owner has its own store and its own saved state, like a back stack entry. It uses
 * the factory and the extras of [parent], so Hilt still builds the view models.
 *
 * The owner starts in the resumed state. [destroy] moves it to the destroyed state and clears the
 * store, which cancels the view model scopes.
 */
internal class SheetViewModelOwner(
    parent: ViewModelStoreOwner?,
) : ViewModelStoreOwner, HasDefaultViewModelProviderFactory, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val parentFactory: ViewModelProvider.Factory? =
        (parent as? HasDefaultViewModelProviderFactory)?.defaultViewModelProviderFactory
    private val parentExtras: CreationExtras =
        (parent as? HasDefaultViewModelProviderFactory)?.defaultViewModelCreationExtras ?: CreationExtras.Empty

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    override val defaultViewModelProviderFactory: ViewModelProvider.Factory
        get() = checkNotNull(parentFactory) { "The parent view model owner has no factory." }

    override val defaultViewModelCreationExtras: CreationExtras
        get() = MutableCreationExtras(parentExtras).apply {
            this[SAVED_STATE_REGISTRY_OWNER_KEY] = this@SheetViewModelOwner
            this[VIEW_MODEL_STORE_OWNER_KEY] = this@SheetViewModelOwner
            this[DEFAULT_ARGS_KEY] = Bundle.EMPTY
        }

    init {
        controller.performAttach()
        enableSavedStateHandles()
        controller.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    /** Destroys the owner and clears its store. Safe to call again. */
    fun destroy() {
        if (registry.currentState != Lifecycle.State.DESTROYED) {
            registry.currentState = Lifecycle.State.DESTROYED
        }
        store.clear()
    }
}

/**
 * Gives [content] a fresh [ViewModelStoreOwner] that lives for one opening of a sheet. When
 * [content] leaves the composition (the sheet closes), the store is cleared. Open the sheet again
 * and [content] gets new view models.
 */
@Composable
internal fun SheetViewModelScope(content: @Composable () -> Unit) {
    val parent = LocalViewModelStoreOwner.current
    val owner = remember { SheetViewModelOwner(parent) }
    DisposableEffect(owner) {
        NjLog.i(TAG, "sheet scope: created")
        onDispose {
            owner.destroy()
            NjLog.i(TAG, "sheet scope: cleared")
        }
    }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
}
