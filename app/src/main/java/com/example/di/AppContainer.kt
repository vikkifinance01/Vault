package com.example.di

import android.content.Context
import com.example.activity.DailyCsvExporter
import com.example.ai.AiLogRepository
import com.example.data.db.LoopVaultDatabase
import com.example.data.prefs.SettingsRepository
import com.example.data.repository.LoopVaultRepository
import com.example.drive.DriveUploadClient

class AppContainer private constructor(context: Context) {
    private val appContext = context.applicationContext
    val database: LoopVaultDatabase = LoopVaultDatabase.getInstance(appContext)
    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val repository: LoopVaultRepository = LoopVaultRepository(
        context = appContext,
        sessionDao = database.sessionDao(),
        segmentDao = database.segmentDao(),
        eventLogDao = database.eventLogDao(),
        aiInsightDao = database.aiInsightDao(),
        activityLogDao = database.activityLogDao(),
        dailyCsvDao = database.dailyCsvDao(),
        locationLogDao = database.locationLogDao(),
        callRecordingDao = database.callRecordingDao()
    )
    val csvExporter: DailyCsvExporter = DailyCsvExporter(
        context = appContext,
        mediaSegmentDao = database.segmentDao(),
        activityLogDao = database.activityLogDao(),
        locationLogDao = database.locationLogDao(),
        callRecordingDao = database.callRecordingDao(),
        dailyCsvDao = database.dailyCsvDao(),
        settingsRepository = settingsRepository
    )
    val driveClient: DriveUploadClient = DriveUploadClient()
    val aiLogRepository: AiLogRepository = AiLogRepository()

    init {
        com.example.activity.ConnectivityStatusMonitor.start(appContext, repository)
    }

    companion object {
        @Volatile
        private var instance: AppContainer? = null

        fun getInstance(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context.applicationContext).also { instance = it }
            }
    }
}
