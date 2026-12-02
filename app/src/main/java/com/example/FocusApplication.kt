package com.example

import android.app.Application
import com.example.data.AppDatabase
import com.example.data.FocusRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class FocusApplication : Application() {
    private val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val database by lazy { AppDatabase.getDatabase(this) }
    val repository by lazy { FocusRepository(database.blockedAppDao(), database.focusSessionDao(), database.longTermBlockDao(), database.analyticsDao(), database.websiteBlockDao(), database.appSettingDao(), database.strictScheduleDao(), database.reflectionNoteDao(), database.lockedAppDao()) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        appScope.launch {
            try {
                repository.performOneTimeStrictModeResetV10(this@FocusApplication)
            } catch (_: Exception) {}
        }
    }

    companion object {
        lateinit var instance: FocusApplication
            private set

        fun instanceOrNull(): FocusApplication? =
            if (::instance.isInitialized) instance else null
    }
}
