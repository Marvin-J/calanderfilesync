package org.jw.calendarfilesync.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** Immutable snapshot of settings the sync worker needs. */
data class SyncSettings(
    val folderUri: String?,
    val intervalMinutes: Long,
    /** Calendar identity keys the user chose to sync (accountType|accountName|displayName). */
    val selectedCalendars: Set<String>,
    /** Signature of phone+folder state at the end of the last completed sync (for the early-out). */
    val lastSyncSignature: String?,
    /** How many days of history to mirror; [SettingsRepository.UNLIMITED_DAYS] means no bound. */
    val windowPastDays: Int,
    /** How many days into the future to mirror; [SettingsRepository.UNLIMITED_DAYS] means no bound. */
    val windowFutureDays: Int,
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val FOLDER_URI = stringPreferencesKey("folder_uri")
        val INTERVAL_MINUTES = longPreferencesKey("interval_minutes")
        val SELECTED_CALENDARS = stringSetPreferencesKey("selected_calendars")
        val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        val LAST_SYNC_RESULT = stringPreferencesKey("last_sync_result")
        val SYNCED_COUNT = intPreferencesKey("synced_count")
        val LAST_SYNC_SIGNATURE = stringPreferencesKey("last_sync_signature")
        val WINDOW_PAST_DAYS = intPreferencesKey("window_past_days")
        val WINDOW_FUTURE_DAYS = intPreferencesKey("window_future_days")
    }

    companion object {
        const val DEFAULT_INTERVAL_MINUTES = 15L
        const val MANUAL_ONLY = 0L

        /** Sentinel meaning "no bound" for the sync time window. */
        const val UNLIMITED_DAYS = -1
        const val DEFAULT_PAST_DAYS = UNLIMITED_DAYS
        const val DEFAULT_FUTURE_DAYS = UNLIMITED_DAYS

        /** Selectable intervals (minutes). 0 = manual only. 15 is WorkManager's floor. */
        val INTERVAL_OPTIONS = listOf(15L, 30L, 60L, 120L, 360L, 720L, 1440L, MANUAL_ONLY)

        /** Selectable history depths, in days. -1 = unlimited. */
        val PAST_DAY_OPTIONS = listOf(UNLIMITED_DAYS, 7, 30, 90, 365, 1825)

        /** Selectable future depths, in days. -1 = unlimited. */
        val FUTURE_DAY_OPTIONS = listOf(UNLIMITED_DAYS, 7, 30, 90, 365, 730)
    }

    val folderUri: Flow<String?> = context.dataStore.data.map { it[Keys.FOLDER_URI] }
    val intervalMinutes: Flow<Long> =
        context.dataStore.data.map { it[Keys.INTERVAL_MINUTES] ?: DEFAULT_INTERVAL_MINUTES }
    val selectedCalendars: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.SELECTED_CALENDARS] ?: emptySet() }
    val onboardingComplete: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.ONBOARDING_COMPLETE] ?: false }
    val lastSyncAt: Flow<Long> = context.dataStore.data.map { it[Keys.LAST_SYNC_AT] ?: 0L }
    val lastSyncResult: Flow<String?> = context.dataStore.data.map { it[Keys.LAST_SYNC_RESULT] }

    /** Days of history to mirror, [UNLIMITED_DAYS] for everything. */
    val windowPastDays: Flow<Int> =
        context.dataStore.data.map { it[Keys.WINDOW_PAST_DAYS] ?: DEFAULT_PAST_DAYS }

    /** Days into the future to mirror, [UNLIMITED_DAYS] for everything. */
    val windowFutureDays: Flow<Int> =
        context.dataStore.data.map { it[Keys.WINDOW_FUTURE_DAYS] ?: DEFAULT_FUTURE_DAYS }

    /** Number of this phone's events currently mirrored to a file, as of the last sync. */
    val syncedCount: Flow<Int> = context.dataStore.data.map { it[Keys.SYNCED_COUNT] ?: 0 }

    suspend fun snapshot(): SyncSettings {
        val prefs = context.dataStore.data.first()
        return SyncSettings(
            folderUri = prefs[Keys.FOLDER_URI],
            intervalMinutes = prefs[Keys.INTERVAL_MINUTES] ?: DEFAULT_INTERVAL_MINUTES,
            selectedCalendars = prefs[Keys.SELECTED_CALENDARS] ?: emptySet(),
            lastSyncSignature = prefs[Keys.LAST_SYNC_SIGNATURE],
            windowPastDays = prefs[Keys.WINDOW_PAST_DAYS] ?: DEFAULT_PAST_DAYS,
            windowFutureDays = prefs[Keys.WINDOW_FUTURE_DAYS] ?: DEFAULT_FUTURE_DAYS,
        )
    }

    suspend fun setFolderUri(uri: String?) = context.dataStore.edit { prefs ->
        if (uri == null) prefs.remove(Keys.FOLDER_URI) else prefs[Keys.FOLDER_URI] = uri
    }

    suspend fun setIntervalMinutes(minutes: Long) =
        context.dataStore.edit { it[Keys.INTERVAL_MINUTES] = minutes }

    suspend fun setSelectedCalendars(keys: Set<String>) =
        context.dataStore.edit { it[Keys.SELECTED_CALENDARS] = keys }

    suspend fun setWindowPastDays(days: Int) =
        context.dataStore.edit { it[Keys.WINDOW_PAST_DAYS] = days }

    suspend fun setWindowFutureDays(days: Int) =
        context.dataStore.edit { it[Keys.WINDOW_FUTURE_DAYS] = days }

    suspend fun setOnboardingComplete(value: Boolean) =
        context.dataStore.edit { it[Keys.ONBOARDING_COMPLETE] = value }

    suspend fun recordSyncResult(timestamp: Long, result: String) = context.dataStore.edit {
        it[Keys.LAST_SYNC_AT] = timestamp
        it[Keys.LAST_SYNC_RESULT] = result
    }

    suspend fun setSyncedCount(count: Int) =
        context.dataStore.edit { it[Keys.SYNCED_COUNT] = count }

    suspend fun setLastSyncSignature(signature: String) =
        context.dataStore.edit { it[Keys.LAST_SYNC_SIGNATURE] = signature }
}
