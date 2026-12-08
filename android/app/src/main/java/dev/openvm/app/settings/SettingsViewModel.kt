package dev.openvm.app.settings

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.openvm.app.config.OpenVmConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Immutable snapshot of the settings screen state.
 *
 * @property draft   the editable config the user sees right now
 * @property persisted the last config successfully written to the store
 * @property errors  validation messages for the current draft (inline text)
 * @property saved   true right after a successful save (drives the "Tersimpan" chip)
 */
data class SettingsUiState(
    val draft: OpenVmConfig = OpenVmConfig.DEFAULT,
    val persisted: OpenVmConfig = OpenVmConfig.DEFAULT,
    val errors: List<String> = emptyList(),
    val saved: Boolean = false,
) {
    /** The draft differs from what is persisted. */
    val dirty: Boolean get() = draft != persisted

    /** Saving is allowed only when there is something to save and the draft validates. */
    val canSave: Boolean get() = dirty && errors.isEmpty()

    /** The inline "Tersimpan" chip shows after a successful save and hides on the next edit. */
    val showSaved: Boolean get() = saved && !dirty
}

/**
 * Holds the editable draft of [OpenVmConfig], re-validates every change inline
 * and persists through [SettingsRepository]. Android-free apart from the
 * [Application] that reaches it through [Factory].
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    /** Fresh repository over the same prefs file (any Context resolves it identically). */
    private fun repository(context: Context = getApplication()): SettingsRepository =
        SettingsRepository(SharedPreferencesPrefsStore(context))

    private val initial: OpenVmConfig = repository().load()

    private val _state = MutableStateFlow(
        SettingsUiState(draft = initial, persisted = initial, errors = initial.validate()),
    )

    /** Observable screen state. */
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    /** Apply a pure transformation to the draft and re-validate inline. */
    fun update(transform: (OpenVmConfig) -> OpenVmConfig) {
        _state.update { current ->
            val next = transform(current.draft)
            current.copy(draft = next, errors = next.validate())
        }
    }

    /** Persist the draft using the application context. */
    fun save() {
        save(getApplication())
    }

    /**
     * Persist the draft through the given context. Validation errors come back
     * inline in [state]; the store is untouched when the draft is invalid.
     */
    fun save(context: Context) {
        val errors = repository(context).save(_state.value.draft)
        _state.update { current ->
            if (errors.isEmpty()) {
                current.copy(persisted = current.draft, errors = emptyList(), saved = true)
            } else {
                current.copy(errors = errors, saved = false)
            }
        }
    }

    companion object {
        /**
         * Factory for `viewModel(factory = SettingsViewModel.Factory)`. Reads the
         * Application from the owner's creation extras
         * ([ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]).
         */
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                create(modelClass, CreationExtras.Empty)

            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
                    "SettingsViewModel.Factory cannot create $modelClass"
                }
                val application = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
                    ?: error("SettingsViewModel requires the APPLICATION_KEY creation extras")
                return SettingsViewModel(application) as T
            }
        }
    }
}
