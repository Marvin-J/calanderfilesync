package org.jw.calendarfilesync.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncDao {

    // ---- event_mapping ----

    @Query("SELECT * FROM event_mapping")
    suspend fun getAllMappings(): List<EventMapping>

    @Query("SELECT * FROM event_mapping WHERE uid = :uid LIMIT 1")
    suspend fun getMappingByUid(uid: String): EventMapping?

    @Query("SELECT * FROM event_mapping WHERE localCalendarId = :calendarId AND localEventId = :eventId LIMIT 1")
    suspend fun getMappingByLocalEvent(calendarId: Long, eventId: Long): EventMapping?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMapping(mapping: EventMapping)

    @Query("DELETE FROM event_mapping WHERE uid = :uid")
    suspend fun deleteMappingByUid(uid: String)

    @Query("SELECT COUNT(*) FROM event_mapping WHERE deletedTombstone = 0")
    fun observeSyncedCount(): Flow<Int>

    // ---- calendar_mapping ----

    @Query("SELECT * FROM calendar_mapping")
    suspend fun getAllCalendarMappings(): List<CalendarMapping>

    @Query("SELECT * FROM calendar_mapping WHERE directoryName = :dir LIMIT 1")
    suspend fun getCalendarMapping(dir: String): CalendarMapping?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCalendarMapping(mapping: CalendarMapping)

    @Query("DELETE FROM calendar_mapping WHERE directoryName = :dir")
    suspend fun deleteCalendarMapping(dir: String)

    // ---- sync_event ----

    @Insert
    suspend fun insertEvent(event: SyncEvent)

    @Query("SELECT * FROM sync_event ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int): Flow<List<SyncEvent>>

    @Query("DELETE FROM sync_event WHERE timestamp < :cutoff")
    suspend fun deleteEventsBefore(cutoff: Long)

    // ---- conflict_entry ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConflict(conflict: ConflictEntry)

    @Query("SELECT * FROM conflict_entry ORDER BY modified DESC")
    fun observeConflicts(): Flow<List<ConflictEntry>>

    @Query("SELECT * FROM conflict_entry")
    suspend fun getConflicts(): List<ConflictEntry>

    @Query("DELETE FROM conflict_entry WHERE docId = :docId")
    suspend fun deleteConflict(docId: String)

    @Query("SELECT COUNT(*) FROM conflict_entry")
    fun observeConflictCount(): Flow<Int>
}
