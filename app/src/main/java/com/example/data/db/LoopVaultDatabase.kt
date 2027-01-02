package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RecordingSession::class,
        MediaSegment::class,
        EventLogEntry::class,
        AiInsightMessage::class,
        ActivityLogEntry::class,
        DailyCsvRecord::class,
        LocationLogEntry::class,
        CallRecordingEntry::class
    ],
    version = 4,
    exportSchema = false
)
abstract class LoopVaultDatabase : RoomDatabase() {
    abstract fun sessionDao(): RecordingSessionDao
    abstract fun segmentDao(): MediaSegmentDao
    abstract fun eventLogDao(): EventLogDao
    abstract fun aiInsightDao(): AiInsightDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun dailyCsvDao(): DailyCsvDao
    abstract fun locationLogDao(): LocationLogDao
    abstract fun callRecordingDao(): CallRecordingDao

    companion object {
        @Volatile
        private var instance: LoopVaultDatabase? = null

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_segments ADD COLUMN requestedDurationMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_segments ADD COLUMN actualVideoDurationMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_segments ADD COLUMN actualAudioDurationMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_segments ADD COLUMN integrityStatus TEXT NOT NULL DEFAULT 'PENDING'")
                db.execSQL("ALTER TABLE media_segments ADD COLUMN integrityDetail TEXT")
            }
        }

        fun getInstance(context: Context): LoopVaultDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LoopVaultDatabase::class.java,
                    "loopvault.db"
                )
                    .addMigrations(MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
