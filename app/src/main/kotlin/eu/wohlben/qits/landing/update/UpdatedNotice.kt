package eu.wohlben.qits.landing.update

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The version the person last knew they had, kept across starts. */
interface KnownVersion {
    /** Null until the app has started once with this record. */
    var versionCode: Int?

    /** Null until the app has started once with a build that records the version name. */
    var versionName: String?
}

/** What an update brought: the running version and, when known, the version it replaced. */
data class UpdatedInfo(
    val version: String,
    val previousVersion: String?,
)

/**
 * Says after an update which version runs now: Android replaces the app without a word when it does
 * not ask, so the app just closes. It is apart from [UpdateState], which [SelfUpdate.check]
 * overwrites at the same start.
 *
 * [known] moves up only on [dismiss], not at the start: Android starts the new version in the
 * background to deliver the install's result, before the person opens the app, and that start must
 * not use the notice up. Keeping [known] unchanged until [dismiss] also preserves the original
 * [UpdatedInfo.previousVersion] across back-to-back unread updates (`v1 -> v2 -> v3`).
 */
class UpdatedNotice(
    private val known: KnownVersion,
    private val versionCode: Int,
    private val versionName: String,
) {
    private val _notice = MutableStateFlow<UpdatedInfo?>(null)

    /** The update to announce (running and previous version), until dismissed; null when none. */
    val notice: StateFlow<UpdatedInfo?> = _notice.asStateFlow()

    private val _version = MutableStateFlow<String?>(null)

    /** The version to announce, until the person dismisses it; null when there is nothing to say. */
    val version: StateFlow<String?> = _version.asStateFlow()

    init {
        val beforeCode = known.versionCode
        when {
            // A first install, or the update to the first version that keeps this record.
            beforeCode == null -> {
                known.versionCode = versionCode
                known.versionName = versionName
            }
            beforeCode < versionCode -> {
                _notice.value = UpdatedInfo(version = versionName, previousVersion = known.versionName)
                _version.value = versionName
            }
            beforeCode == versionCode -> {
                // Backfill known-version-name for legacy installs that only stored known-version-code.
                if (known.versionName == null) {
                    known.versionName = versionName
                }
            }
            // A downgrade: the next update counts from here.
            beforeCode > versionCode -> {
                known.versionCode = versionCode
                known.versionName = versionName
            }
        }
    }

    /** The person has read it: it stays away until the next update. */
    fun dismiss() {
        known.versionCode = versionCode
        known.versionName = versionName
        _notice.value = null
        _version.value = null
    }
}

/** The known version in the app's preferences: versionCode and versionName, nothing secret. */
class StoredKnownVersion(private val preferences: SharedPreferences) : KnownVersion {
    override var versionCode: Int?
        get() = if (preferences.contains(VERSION_CODE)) preferences.getInt(VERSION_CODE, 0) else null
        set(value) = preferences.edit { if (value == null) remove(VERSION_CODE) else putInt(VERSION_CODE, value) }

    override var versionName: String?
        get() = preferences.getString(VERSION_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) = preferences.edit {
            if (value.isNullOrBlank()) remove(VERSION_NAME) else putString(VERSION_NAME, value)
        }

    companion object {
        const val VERSION_CODE = "known-version-code"
        const val VERSION_NAME = "known-version-name"
    }
}
