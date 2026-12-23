package eu.wohlben.qits.landing.update

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The versionCode the person last knew they had, kept across starts. */
interface KnownVersion {
    /** Null until the app has started once with this record. */
    var versionCode: Int?
}

/**
 * Says after an update which version runs now: Android replaces the app without a word when it does
 * not ask, so the app just closes. It is apart from [UpdateState], which [SelfUpdate.check]
 * overwrites at the same start.
 *
 * [known] moves up only on [dismiss], not at the start: Android starts the new version in the
 * background to deliver the install's result, before the person opens the app, and that start must
 * not use the notice up.
 */
class UpdatedNotice(
    private val known: KnownVersion,
    private val versionCode: Int,
    versionName: String,
) {
    private val _version = MutableStateFlow<String?>(null)

    /** The version to announce, until the person dismisses it; null when there is nothing to say. */
    val version: StateFlow<String?> = _version.asStateFlow()

    init {
        val before = known.versionCode
        when {
            // A first install, or the update to the first version that keeps this record.
            before == null -> known.versionCode = versionCode
            before < versionCode -> _version.value = versionName
            // A downgrade: the next update counts from here.
            before > versionCode -> known.versionCode = versionCode
        }
    }

    /** The person has read it: it stays away until the next update. */
    fun dismiss() {
        known.versionCode = versionCode
        _version.value = null
    }
}

/** The known version in the app's preferences: a number, nothing secret. */
class StoredKnownVersion(private val preferences: SharedPreferences) : KnownVersion {
    override var versionCode: Int?
        get() = if (preferences.contains(VERSION_CODE)) preferences.getInt(VERSION_CODE, 0) else null
        set(value) = preferences.edit { if (value == null) remove(VERSION_CODE) else putInt(VERSION_CODE, value) }

    private companion object {
        const val VERSION_CODE = "known-version-code"
    }
}
