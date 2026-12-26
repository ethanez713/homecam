package com.homecam.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ViewerDao {
    @Upsert suspend fun upsert(viewer: ViewerEntity)
    @Query("SELECT * FROM viewers ORDER BY pairedAtMs") fun observeAll(): Flow<List<ViewerEntity>>
    @Query("SELECT * FROM viewers ORDER BY pairedAtMs") suspend fun all(): List<ViewerEntity>
    @Query("SELECT * FROM viewers WHERE fingerprint = :fingerprint") suspend fun byFingerprint(fingerprint: String): ViewerEntity?
    @Query("SELECT COUNT(*) FROM viewers") fun observeCount(): Flow<Int>
    @Query("DELETE FROM viewers WHERE fingerprint = :fingerprint") suspend fun delete(fingerprint: String)
    @Query("DELETE FROM viewers") suspend fun deleteAll()
    @Query("UPDATE viewers SET lastSeenMs = :atMs WHERE fingerprint = :fingerprint") suspend fun touch(fingerprint: String, atMs: Long)
    @Query("SELECT * FROM viewers WHERE alertsEnabled = 1 AND alertTopic != ''") suspend fun alertable(): List<ViewerEntity>
    @Query(
        "UPDATE viewers SET alertPublicKey = :key, alertTopic = :topic, alertEndpoint = :endpoint, " +
            "alertsEnabled = :enabled, sessionAlerts = :sessionAlerts, detectionAlerts = :detectionAlerts, " +
            "healthAlerts = :healthAlerts " +
            "WHERE fingerprint = :fingerprint"
    )
    suspend fun setAlerts(
        fingerprint: String,
        key: ByteArray?,
        topic: String,
        endpoint: String,
        enabled: Boolean,
        sessionAlerts: Boolean,
        detectionAlerts: Boolean,
        healthAlerts: Boolean,
    )
}

@Dao
interface CameraDao {
    @Upsert suspend fun upsert(camera: CameraEntity)
    @Query("SELECT * FROM cameras ORDER BY pairedAtMs") fun observeAll(): Flow<List<CameraEntity>>
    @Query("SELECT * FROM cameras ORDER BY pairedAtMs") suspend fun all(): List<CameraEntity>
    @Query("SELECT * FROM cameras WHERE fingerprint = :fingerprint") suspend fun byFingerprint(fingerprint: String): CameraEntity?
    @Query("DELETE FROM cameras WHERE fingerprint = :fingerprint") suspend fun delete(fingerprint: String)
    @Query("UPDATE cameras SET lastHost = :host, lastPort = :port, lastSeenMs = :atMs WHERE fingerprint = :fingerprint")
    suspend fun touch(fingerprint: String, host: String, port: Int, atMs: Long)
    @Query("UPDATE cameras SET remoteHost = :host, remotePort = :port WHERE fingerprint = :fingerprint")
    suspend fun setRemote(fingerprint: String, host: String, port: Int)
    @Query("UPDATE cameras SET lastArmed = :armed, lastRecordingMode = :mode WHERE fingerprint = :fingerprint")
    suspend fun setLastState(fingerprint: String, armed: Int, mode: String)
}

@Dao
interface AuditDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(entry: AuditEntity)
    @Query("SELECT * FROM audit ORDER BY seq DESC LIMIT 1") suspend fun last(): AuditEntity?
    @Query("SELECT * FROM audit ORDER BY seq") suspend fun all(): List<AuditEntity>
    @Query("SELECT * FROM audit ORDER BY seq DESC LIMIT :limit") fun observeRecent(limit: Int): Flow<List<AuditEntity>>
    @Query("SELECT * FROM audit WHERE atMs >= :sinceMs AND atMs <= :untilMs ORDER BY seq DESC LIMIT :limit")
    suspend fun between(sinceMs: Long, untilMs: Long, limit: Int): List<AuditEntity>
    @Query(
        "SELECT * FROM audit WHERE atMs >= :sinceMs AND atMs <= :untilMs AND kind IN (:kinds) " +
            "ORDER BY seq DESC LIMIT :limit"
    )
    suspend fun between(sinceMs: Long, untilMs: Long, kinds: List<Int>, limit: Int): List<AuditEntity>
    @Query(
        "SELECT COUNT(*) FROM audit WHERE viewerFingerprint = :fingerprint AND kind = :kind " +
            "AND detail != :exceptDetail AND atMs >= :sinceMs"
    )
    suspend fun countOf(fingerprint: String, kind: Int, exceptDetail: String, sinceMs: Long): Int
}

@Dao
interface ClipDao {
    @Upsert suspend fun upsert(clip: ClipEntity)
    @Query("SELECT * FROM clips ORDER BY startedAtMs DESC") fun observeAll(): Flow<List<ClipEntity>>
    @Query("SELECT * FROM clips ORDER BY startedAtMs") suspend fun all(): List<ClipEntity>
    @Query("SELECT * FROM clips WHERE id = :id") suspend fun byId(id: String): ClipEntity?
    @Query("SELECT * FROM clips WHERE startedAtMs BETWEEN :sinceMs AND :untilMs ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun between(sinceMs: Long, untilMs: Long, limit: Int): List<ClipEntity>
    @Query("SELECT startedAtMs, labels FROM clips WHERE startedAtMs BETWEEN :sinceMs AND :untilMs")
    suspend fun labelsBetween(sinceMs: Long, untilMs: Long): List<ClipLabels>
    @Query("DELETE FROM clips WHERE id = :id") suspend fun delete(id: String)
    /** @return 0 when the clip was deleted meanwhile. */
    @Query("UPDATE clips SET path = :path WHERE id = :id") suspend fun setPath(id: String, path: String): Int
    @Query("UPDATE clips SET pinned = :pinned WHERE id = :id") suspend fun setPinned(id: String, pinned: Boolean)
}
