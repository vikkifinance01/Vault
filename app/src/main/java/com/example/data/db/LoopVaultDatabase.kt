package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        RecordingSession::class,
        MediaSegment::class,
        EventLogEntry::class,
        AiInsightMessage::class,
        ActivityLogEntry::class,
        DailyCsvRecord::class
    ],
    version = 2,
    exportSchema = false
)
abstract class LoopVaultDatabase : RoomDatabase() {
    abstract fun sessionDao(): RecordingSessionDao
    abstract fun segmentDao(): MediaSegmentDao
    abstract fun eventLogDao(): EventLogDao
    abstract fun aiInsightDao(): AiInsightDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun dailyCsvDao(): DailyCsvDao

    companion object {
        @Volatile
        private var instance: LoopVaultDatabase? = null

        fun getInstance(context: Context): LoopVaultDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LoopVaultDatabase::class.java,
                    "loopvault.db"
                ).fallbackToDestructiveMigration(dropAllTables = true).build()
                    .also { instance = it }
            }
    }
}
