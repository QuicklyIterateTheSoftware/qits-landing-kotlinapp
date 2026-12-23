package eu.wohlben.qits.landing.panes

import eu.wohlben.qits.landing.api.ApiResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What a pane shows of one read: the last good [value], whether a read is on its way, and why the
 * last one failed. A failed refresh keeps the value beside its [error].
 */
data class Loaded<out T>(val value: T? = null, val loading: Boolean = false, val error: PaneError? = null)

/** Why a read or a write did not go through. */
sealed interface PaneError {
    data class Refused(val code: Int, val message: String?) : PaneError
    data class Failed(val reason: String) : PaneError
}

/** The error of a result that is none of Ok; null for SignedOut, which the home pane shows. */
fun ApiResult<*>.error(): PaneError? = when (this) {
    is ApiResult.Refused -> PaneError.Refused(code, message)
    is ApiResult.Failed -> PaneError.Failed(reason)
    is ApiResult.Ok, ApiResult.SignedOut -> null
}

/**
 * One read, by key. [load] on the same key refreshes and keeps what is shown; on another key it
 * starts empty. Only the latest read counts: an older one still on its way is dropped, so an answer
 * for what was open before never shows.
 */
class Loader<K : Any, T : Any>(private val scope: CoroutineScope, private val read: suspend (K) -> ApiResult<T>) {
    private val _state = MutableStateFlow(Loaded<T>())
    val state: StateFlow<Loaded<T>> = _state.asStateFlow()

    private var key: K? = null
    private var turn = 0
    private var job: Job? = null

    @Synchronized
    fun load(wanted: K) {
        val shown = if (key == wanted) _state.value.value else null
        key = wanted
        val mine = ++turn
        job?.cancel()
        _state.value = Loaded(shown, loading = true)
        job = scope.launch {
            val result = read(wanted)
            finish(mine) {
                if (result is ApiResult.Ok) Loaded(result.value) else Loaded(it.value, error = result.error())
            }
        }
    }

    /** Reads what is open again; nothing when nothing is. */
    fun refresh() {
        synchronized(this) { key }?.let(::load)
    }

    /** Changes what is shown for [of], if that is still open: a write's answer. A read on its way is dropped. */
    @Synchronized
    fun update(of: K, change: (T) -> T) {
        val value = _state.value.value
        if (key != of || value == null) return
        turn++
        job?.cancel()
        _state.value = Loaded(change(value))
    }

    @Synchronized
    fun clear() {
        turn++
        job?.cancel()
        key = null
        _state.value = Loaded()
    }

    @Synchronized
    private fun finish(mine: Int, next: (Loaded<T>) -> Loaded<T>) {
        if (mine == turn) _state.value = next(_state.value)
    }
}
