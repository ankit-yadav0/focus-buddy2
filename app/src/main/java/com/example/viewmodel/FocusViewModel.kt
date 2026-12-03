package com.example.viewmodel

import com.example.TimeUtils
import com.example.TrustedClock
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.PinSecurity
import com.example.data.BlockedApp
import com.example.data.FocusRepository
import com.example.data.FocusSession
import com.example.data.LongTermBlock
import com.example.data.Analytics
import com.example.data.WebsiteBlock
import com.example.data.StrictSchedule
import com.example.data.LockedApp
import com.example.scheduler.AlarmScheduler
import com.example.service.BankingPausePolicy
import com.example.ui.helper.FocusSoundGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppInfo(
    val packageName: String,
    val appName: String,
    val isBlocked: Boolean = false,
    val isLocked: Boolean = false,
    val isBankingPause: Boolean = false,
    val isMindfulDelay: Boolean = false
)

data class DailyAnalytics(
    val totalActualFocusTimeSeconds: Long = 0L,
    val completedSessions: Int = 0,
    val endedEarlySessions: Int = 0,
    val expiredSessions: Int = 0,
    val successRate: Int = 0
)

data class TrendPoint(
    val dateLabel: String,
    val successRate: Int,
    val actualFocusMinutes: Float
)

data class CalendarDay(
    val dateString: String,
    val dayOfMonth: Int,
    val dayOfWeek: String,
    val isProductive: Boolean,
    val isMissed: Boolean,
    val isToday: Boolean
)

data class AdvancedAnalytics(
    val todayFocusTimeSeconds: Long = 0L,
    val todaySessionsCompleted: Int = 0,
    val todaySessionsEndedEarly: Int = 0,
    val weeklyFocusHours: Float = 0f,
    val weeklySessionsCount: Int = 0,
    val weeklySuccessRate: Int = 0,
    val monthlyFocusHours: Float = 0f,
    val longestSessionMinutes: Int = 0,
    val longestStreak: Int = 0,
    val currentStreak: Int = 0,
    val totalFocusDays: Int = 0,
    val productivityScore: Int = 0,
    val calendarDays: List<CalendarDay> = emptyList()
)

class FocusViewModel(
    private val repository: FocusRepository,
    private val context: Context
) : ViewModel() {

    val youtubeBlockShorts = MutableStateFlow(false)
    val youtubeStudyMode = MutableStateFlow(false)
    val instagramBlockReels = MutableStateFlow(false)
    val snapchatBlockSpotlight = MutableStateFlow(false)
    val whatsappBlockStatus = MutableStateFlow(false)
    val accentTheme = MutableStateFlow("Neon Black")

    // Daily Scroll Time Limit (in minutes; 0 = Always Block immediately, >0 = allowed minutes per day)
    val youtubeShortsLimitMinutes = MutableStateFlow(0)
    val youtubeShortsUsedSecondsToday = MutableStateFlow(0L)
    val instagramReelsLimitMinutes = MutableStateFlow(0)
    val instagramReelsUsedSecondsToday = MutableStateFlow(0L)
    // Debug aid: when / why the service last added time to the Shorts / Reels timer.
    val youtubeShortsLastCountInfo = MutableStateFlow("")
    val instagramReelsLastCountInfo = MutableStateFlow("")

    // Offline Focus Sound Generator state
    val focusSoundMode: StateFlow<FocusSoundGenerator.SoundMode> = FocusSoundGenerator.activeMode

    fun setFocusSoundMode(mode: FocusSoundGenerator.SoundMode) {
        FocusSoundGenerator.setMode(mode)
    }

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized = _isInitialized.asStateFlow()

    val actionBlockedMessage = MutableSharedFlow<String>(extraBufferCapacity = 1)

    private val _installedApps = MutableStateFlow<List<AppInfo>>(emptyList())
    val installedApps = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps = _isLoadingApps.asStateFlow()

    val activeSession: StateFlow<FocusSession?> = repository.activeSession
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _showReflectionPrompt = MutableStateFlow(false)
    val showReflectionPrompt: StateFlow<Boolean> = _showReflectionPrompt.asStateFlow()

    fun saveReflectionNote(text: String) {
        viewModelScope.launch {
            repository.addReflectionNote(text)
            _showReflectionPrompt.value = false
        }
    }

    fun dismissReflectionPrompt() {
        _showReflectionPrompt.value = false
    }

    // --- Morning "First Task" Lock (5:00 AM - 9:00 AM) ---
    val morningLockEnabled: StateFlow<Boolean> = repository.getSettingFlow("morning_lock_enabled")
        .map { it?.toBoolean() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isStrictModeActive: StateFlow<Boolean> = combine(activeSession, morningLockEnabled) { session, morningOn ->
        val now = TrustedClock.now()
        val sessionStrict = session?.let { it.isActive && it.isStrict && now < it.endTime } ?: false
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val morningStrict = morningOn && (cal.get(java.util.Calendar.HOUR_OF_DAY) in 5..8)
        sessionStrict || morningStrict
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private suspend fun isStrictSessionCurrentlyActive(): Boolean {
        val now = TrustedClock.now()
        val active = repository.getActiveSessionSync()
        val sessionStrict = active?.let { it.isActive && it.isStrict && now < it.endTime } ?: false
        if (sessionStrict) return true
        val morningOn = repository.getSetting("morning_lock_enabled")?.toBoolean() ?: false
        if (morningOn) {
            val hour = java.util.Calendar.getInstance().apply { timeInMillis = now }.get(java.util.Calendar.HOUR_OF_DAY)
            if (hour in 5..8) return true
        }
        return false
    }

    val blockedApps: StateFlow<List<BlockedApp>> = repository.allBlockedApps
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val appListState: StateFlow<List<AppInfo>> = combine(_installedApps, blockedApps) { installed, blocked ->
        val blockedPackages = blocked.map { it.packageName }.toSet()
        installed.map { app ->
            app.copy(isBlocked = blockedPackages.contains(app.packageName))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val lockedApps: StateFlow<List<LockedApp>> = repository.allLockedApps
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val appLockListState: StateFlow<List<AppInfo>> = combine(_installedApps, lockedApps) { installed, locked ->
        val lockedPackages = locked.map { it.packageName }.toSet()
        installed.map { app ->
            app.copy(isLocked = lockedPackages.contains(app.packageName))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // --- Mindful Launch Delay (7-Second Breathing Gate) ---
    val mindfulDelayEnabled: StateFlow<Boolean> = repository.getSettingFlow("mindful_delay_enabled")
        .map { it?.toBoolean() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val mindfulDelayPackages: StateFlow<Set<String>> = repository.getSettingFlow("mindful_delay_packages")
        .map { raw ->
            raw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val mindfulDelayListState: StateFlow<List<AppInfo>> = combine(_installedApps, mindfulDelayPackages) { installed, chosen ->
        installed.map { app ->
            app.copy(isMindfulDelay = chosen.contains(app.packageName))
        }.sortedWith(
            compareByDescending<AppInfo> { it.isMindfulDelay }
                .thenBy { it.appName.lowercase() }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setMindfulDelayEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (!enabled && isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Can't turn off Mindful Launch Delay while a Strict Mode session is running.")
                return@launch
            }
            repository.saveSetting("mindful_delay_enabled", enabled.toString())
        }
    }

    fun toggleMindfulDelayApp(app: AppInfo) {
        viewModelScope.launch {
            val current = repository.getSetting("mindful_delay_packages")
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()
            if (current.contains(app.packageName) && isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Can't remove apps from Mindful Launch Delay while Strict Mode is active.")
                return@launch
            }
            val updated = if (current.contains(app.packageName)) {
                current - app.packageName
            } else {
                current + app.packageName
            }
            repository.saveSetting("mindful_delay_packages", updated.sorted().joinToString(","))
        }
    }

    // --- Keyword & Topic Blocker (Browser + YouTube) ---
    val blockedKeywords: StateFlow<List<String>> = repository.getSettingFlow("blocked_keywords")
        .map { raw ->
            raw?.split(",")
                ?.map { it.trim().lowercase() }
                ?.filter { it.length >= 3 }
                ?.distinct()
                ?: emptyList()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addBlockedKeyword(keyword: String) {
        val clean = keyword.trim().lowercase().replace(",", "")
        if (clean.length < 3) {
            actionBlockedMessage.tryEmit("Keyword must be at least 3 characters long.")
            return
        }
        viewModelScope.launch {
            val current = repository.getSetting("blocked_keywords")
                ?.split(",")
                ?.map { it.trim().lowercase() }
                ?.filter { it.length >= 3 }
                ?.toMutableSet()
                ?: mutableSetOf()
            current.add(clean)
            repository.saveSetting("blocked_keywords", current.sorted().joinToString(","))
        }
    }

    fun removeBlockedKeyword(keyword: String) {
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Can't remove blocked keywords while Strict Mode is active.")
                return@launch
            }
            val current = repository.getSetting("blocked_keywords")
                ?.split(",")
                ?.map { it.trim().lowercase() }
                ?.filter { it.length >= 3 }
                ?.toMutableSet()
                ?: mutableSetOf()
            current.remove(keyword.trim().lowercase())
            repository.saveSetting("blocked_keywords", current.sorted().joinToString(","))
        }
    }

    fun editBlockedKeyword(oldKeyword: String, newKeyword: String) {
        val cleanNew = newKeyword.trim().lowercase().replace(",", "")
        if (cleanNew.length < 3) {
            actionBlockedMessage.tryEmit("Keyword must be at least 3 characters long.")
            return
        }
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Can't edit blocked keywords while Strict Mode is active.")
                return@launch
            }
            val current = repository.getSetting("blocked_keywords")
                ?.split(",")
                ?.map { it.trim().lowercase() }
                ?.filter { it.length >= 3 }
                ?.toMutableSet()
                ?: mutableSetOf()
            current.remove(oldKeyword.trim().lowercase())
            current.add(cleanNew)
            repository.saveSetting("blocked_keywords", current.sorted().joinToString(","))
        }
    }

    fun setMorningLockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val now = TrustedClock.now()
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
            val inMorningWindow = cal.get(java.util.Calendar.HOUR_OF_DAY) in 5..8
            if (!enabled && (isStrictSessionCurrentlyActive() || (morningLockEnabled.value && inMorningWindow))) {
                actionBlockedMessage.tryEmit("Can't disable Morning 5 AM – 9 AM Strict Lock while Strict Mode is active.")
                return@launch
            }
            repository.saveSetting("morning_lock_enabled", enabled.toString())

            val morningLabel = "Morning First-Task Lock (5 AM - 9 AM)"
            val dbSchedules = repository.getAllSchedulesSync()
            val matching = dbSchedules.filter {
                it.label == morningLabel || (it.startHour == 5 && it.startMinute == 0 && it.endHour == 9 && it.endMinute == 0)
            }
            val existing = matching.firstOrNull()
            // Clean up any duplicate morning schedules if present
            if (matching.size > 1) {
                for (dup in matching.drop(1)) {
                    AlarmScheduler.cancelWindow(context, dup.id)
                    repository.deleteSchedule(dup.id)
                }
            }
            if (enabled) {
                val savedSchedule = if (existing != null) {
                    val updated = existing.copy(
                        label = morningLabel,
                        startHour = 5,
                        startMinute = 0,
                        endHour = 9,
                        endMinute = 0,
                        daysOfWeek = "1,2,3,4,5,6,7",
                        isEnabled = true
                    )
                    repository.updateSchedule(updated)
                    updated
                } else {
                    val fresh = StrictSchedule(
                        label = morningLabel,
                        startHour = 5,
                        startMinute = 0,
                        endHour = 9,
                        endMinute = 0,
                        daysOfWeek = "1,2,3,4,5,6,7",
                        isEnabled = true
                    )
                    val newId = repository.addSchedule(fresh)
                    fresh.copy(id = newId.toInt())
                }
                AlarmScheduler.cancelWindow(context, savedSchedule.id)
                AlarmScheduler.scheduleWindow(context, savedSchedule)
                val remainingMin = AlarmScheduler.getRemainingMinutesInCurrentWindow(savedSchedule, now)
                if (remainingMin != null && remainingMin > 0) {
                    repository.startScheduledStrictSession(savedSchedule.id, remainingMin)
                }
            } else if (existing != null) {
                AlarmScheduler.cancelWindow(context, existing.id)
                repository.updateSchedule(existing.copy(isEnabled = false))
            }
        }
    }

    // --- Exam / Goal Countdown Header ---
    val goalExamTitle: StateFlow<String> = repository.getSettingFlow("goal_exam_title")
        .map { it ?: "" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val goalExamTargetMillis: StateFlow<Long> = repository.getSettingFlow("goal_exam_target_ms")
        .map { it?.toLongOrNull() ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    fun setGoalExamCountdown(title: String, targetMillis: Long) {
        viewModelScope.launch {
            repository.saveSetting("goal_exam_title", title.trim())
            repository.saveSetting("goal_exam_target_ms", targetMillis.toString())
        }
    }

    fun clearGoalExamCountdown() {
        viewModelScope.launch {
            repository.saveSetting("goal_exam_title", "")
            repository.saveSetting("goal_exam_target_ms", "0")
        }
    }

    // --- Banking Pause (service switches itself off while a chosen banking app is open) ---

    val bankingPauseEnabled: StateFlow<Boolean> = repository.getSettingFlow("banking_pause_enabled")
        .map { it?.toBoolean() ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val bankingPackages: StateFlow<Set<String>> = repository.getSettingFlow("banking_pause_packages")
        .map { BankingPausePolicy.parsePackages(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    // Phase 2 flows
    val allLongTermBlocks: StateFlow<List<LongTermBlock>> = repository.allLongTermBlocks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeLongTermBlocks: StateFlow<List<LongTermBlock>> = repository.activeLongTermBlocks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Installed apps that MAY be paused for (blocked apps, long-term blocked apps, browsers, social/system apps are left out). */
    val bankingPauseListState: StateFlow<List<AppInfo>> = combine(_installedApps, bankingPackages, blockedApps, activeLongTermBlocks) { installed, chosen, blocked, longTerm ->
        val blockedPkgs = blocked.map { it.packageName }.toSet()
        val longTermTargets = longTerm.filter { it.type == "APP" && it.isActive }.map { it.target }.toSet()
        installed
            .filter { it.packageName != context.packageName && BankingPausePolicy.isEligible(it.packageName, blockedPkgs, longTermTargets) }
            .map { it.copy(isBankingPause = chosen.contains(it.packageName)) }
            .sortedWith(
                compareByDescending<AppInfo> { it.isBankingPause }
                    .thenByDescending { BankingPausePolicy.SUGGESTED_PACKAGES.contains(it.packageName) }
                    .thenBy { it.appName.lowercase() }
            )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allWebsiteBlocks: StateFlow<List<WebsiteBlock>> = repository.allWebsiteBlocks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeWebsiteBlocks: StateFlow<List<WebsiteBlock>> = repository.activeWebsiteBlocks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val analytics: StateFlow<Analytics?> = repository.analytics
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val allSchedules: StateFlow<List<StrictSchedule>> = repository.allSchedules
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private suspend fun isSchedulesEditingLocked(): Boolean {
        if (!isStrictSessionCurrentlyActive()) return false
        val mode = repository.getSetting("strict_restriction_editing_mode") ?: "ALL"
        if (mode == "ALL") return true
        return repository.getSetting("strict_restrict_schedules_specific")?.toBoolean() ?: true
    }

    // --- Strict Mode setup wizard: config persistence ---
    data class StrictModeWizardConfig(
        val restrictionEditingMode: String = "ALL",     // "ALL" | "SPECIFIC"
        val restrictRulesSpecific: Boolean = true,
        val restrictSchedulesSpecific: Boolean = true,
        val restrictUninstall: Boolean = false,
        val restrictSettings: Boolean = false,
        val restrictPowerMenu: Boolean = true,
        val requirePassword: Boolean = false,
        val deactivationMethod: String = "TIME_ONLY"    // "TIME_ONLY" | "EXTREME_OVERRIDE"
    )

    suspend fun saveStrictModeWizardConfig(config: StrictModeWizardConfig) {
        if (isStrictSessionCurrentlyActive()) return
        repository.saveSetting("strict_restriction_editing_mode", config.restrictionEditingMode)
        repository.saveSetting("strict_restrict_rules_specific", config.restrictRulesSpecific.toString())
        repository.saveSetting("strict_restrict_schedules_specific", config.restrictSchedulesSpecific.toString())
        repository.saveSetting("strict_restrict_uninstall", config.restrictUninstall.toString())
        repository.saveSetting("strict_restrict_settings", config.restrictSettings.toString())
        repository.saveSetting("strict_restrict_power_menu", config.restrictPowerMenu.toString())
        repository.saveSetting("strict_require_password", config.requirePassword.toString())
        repository.saveSetting("strict_deactivation_method", config.deactivationMethod)
    }

    suspend fun hasStrictModePassword(): Boolean {
        return !repository.getSetting("strict_password_hash").isNullOrBlank()
    }

    suspend fun setStrictModePassword(password: String) {
        repository.saveSetting("strict_password_hash", PinSecurity.hash(password))
        PinSecurity.recordSuccess(context, PinSecurity.SCOPE_STRICT_PASSWORD)
    }

    /** Seconds left on the Strict Mode password lockout (0 = not locked out). */
    fun strictPasswordLockoutSeconds(): Long =
        (PinSecurity.remainingLockMs(context, PinSecurity.SCOPE_STRICT_PASSWORD) + 999) / 1000

    suspend fun verifyStrictModePassword(password: String): Boolean {
        if (PinSecurity.remainingLockMs(context, PinSecurity.SCOPE_STRICT_PASSWORD) > 0) return false
        val stored = repository.getSetting("strict_password_hash") ?: return false
        if (stored.isBlank()) return false
        val ok = PinSecurity.verify(password, stored)
        if (ok) {
            if (PinSecurity.isLegacy(stored)) {
                repository.saveSetting("strict_password_hash", PinSecurity.hash(password))
            }
            PinSecurity.recordSuccess(context, PinSecurity.SCOPE_STRICT_PASSWORD)
        } else {
            PinSecurity.recordFailure(context, PinSecurity.SCOPE_STRICT_PASSWORD)
        }
        return ok
    }

    /** True right now if a strict session is active AND the password gate is configured. */
    suspend fun isPasswordGateActive(): Boolean {
        if (!isStrictSessionCurrentlyActive()) return false
        val requirePassword = repository.getSetting("strict_require_password")?.toBoolean() ?: false
        return requirePassword && hasStrictModePassword()
    }

    fun addSchedule(context: Context, schedule: StrictSchedule) {
        viewModelScope.launch {
            val id = repository.addSchedule(schedule)
            val saved = schedule.copy(id = id.toInt())
            if (saved.isEnabled) {
                AlarmScheduler.scheduleWindow(context, saved)
                val remainingMin = AlarmScheduler.getRemainingMinutesInCurrentWindow(saved)
                if (remainingMin != null && remainingMin > 0) {
                    repository.startScheduledStrictSession(saved.id, remainingMin)
                }
            }
        }
    }

    fun updateSchedule(context: Context, schedule: StrictSchedule) {
        viewModelScope.launch {
            if (isSchedulesEditingLocked()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: Can't edit existing schedules while Strict Mode is active.")
                return@launch
            }
            repository.updateSchedule(schedule)
            AlarmScheduler.cancelWindow(context, schedule.id)
            if (schedule.isEnabled) {
                AlarmScheduler.scheduleWindow(context, schedule)
                val remainingMin = AlarmScheduler.getRemainingMinutesInCurrentWindow(schedule)
                if (remainingMin != null && remainingMin > 0) {
                    repository.startScheduledStrictSession(schedule.id, remainingMin)
                }
            }
        }
    }

    fun deleteSchedule(context: Context, schedule: StrictSchedule) {
        viewModelScope.launch {
            if (isSchedulesEditingLocked()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: Can't remove schedules while Strict Mode is active.")
                return@launch
            }
            val currentlyActive = repository.getActiveSessionSync()
            if (currentlyActive != null && currentlyActive.origin == "SCHEDULE:${schedule.id}") {
                return@launch
            }
            repository.deleteSchedule(schedule.id)
            AlarmScheduler.cancelWindow(context, schedule.id)
        }
    }

    fun toggleSchedule(context: Context, schedule: StrictSchedule) {
        val flipped = schedule.copy(isEnabled = !schedule.isEnabled)
        updateSchedule(context, flipped)
    }

    fun hasExactAlarmPermission(context: Context): Boolean {
        return AlarmScheduler.hasExactAlarmPermission(context)
    }

    fun requestExactAlarmPermission(context: Context) {
        AlarmScheduler.requestExactAlarmPermission(context)
    }

    private fun isToday(timestamp: Long): Boolean {
        if (timestamp <= 0L) return false
        val calWall = java.util.Calendar.getInstance()
        val calTrusted = java.util.Calendar.getInstance().apply { timeInMillis = TrustedClock.now() }
        val calTarget = java.util.Calendar.getInstance().apply { timeInMillis = timestamp }
        val matchWall = calWall.get(java.util.Calendar.YEAR) == calTarget.get(java.util.Calendar.YEAR) &&
            calWall.get(java.util.Calendar.DAY_OF_YEAR) == calTarget.get(java.util.Calendar.DAY_OF_YEAR)
        val matchTrusted = calTrusted.get(java.util.Calendar.YEAR) == calTarget.get(java.util.Calendar.YEAR) &&
            calTrusted.get(java.util.Calendar.DAY_OF_YEAR) == calTarget.get(java.util.Calendar.DAY_OF_YEAR)
        return matchWall || matchTrusted
    }

    private fun effectiveSessionSeconds(session: FocusSession): Long {
        if (session.isActive) {
            val now = TrustedClock.now()
            val maxSecs = ((session.endTime - session.startTime) / 1000L).coerceAtLeast(0L)
            return ((now - session.startTime) / 1000L).coerceAtLeast(0L).coerceAtMost(maxSecs)
        }
        if (session.actualDurationSeconds > 0L) return session.actualDurationSeconds
        if (session.sessionStatus == "Completed" || session.sessionStatus == "Expired") {
            return (session.durationMinutes * 60L).coerceAtLeast(0L)
        }
        if (session.actualEndTime > session.startTime) {
            return ((session.actualEndTime - session.startTime) / 1000L).coerceAtLeast(0L)
        }
        return 0L
    }

    fun setAccentTheme(themeName: String) {
        accentTheme.value = themeName
        viewModelScope.launch {
            repository.saveSetting("accent_theme", themeName)
        }
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("accent_theme", themeName)
            .apply()
    }

    fun setYoutubeBlockShorts(value: Boolean) {
        if (isStrictModeActive.value && !value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't turn off YouTube Shorts protection.")
            return
        }
        youtubeBlockShorts.value = value
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("youtube_block_shorts", value)
            .apply()
    }

    fun setYoutubeShortsLimitMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(0, 12 * 60)
        if (isStrictModeActive.value && youtubeBlockShorts.value) {
            val current = youtubeShortsLimitMinutes.value
            // When Strict Mode is ON, user can make the limit stricter (e.g. 60m -> 30m or -> 0m instant block),
            // but cannot loosen it (e.g. 0m -> 30m or 30m -> 60m).
            val isLoosening = (current == 0 && clamped > 0) || (current > 0 && clamped > current)
            if (isLoosening) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You can reduce the Shorts time limit, but cannot increase it.")
                return
            }
        }
        youtubeShortsLimitMinutes.value = clamped
        youtubeBlockShorts.value = true
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putInt("youtube_shorts_limit_minutes", clamped)
            .putBoolean("youtube_block_shorts", true)
            .apply()
    }

    fun resetYoutubeShortsUsageToday() {
        if (isStrictModeActive.value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't reset today's Shorts scroll timer.")
            return
        }
        val today = TimeUtils.localEpochDay(TrustedClock.now())
        youtubeShortsUsedSecondsToday.value = 0L
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putLong("youtube_shorts_used_millis_today", 0L)
            .putLong("youtube_shorts_reset_epoch_day", today)
            .apply()
    }

    fun setYoutubeStudyMode(value: Boolean) {
        if (isStrictModeActive.value && !value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't turn off YouTube Study Mode.")
            return
        }
        youtubeStudyMode.value = value
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("youtube_study_mode", value)
            .apply()
    }

    fun setInstagramBlockReels(value: Boolean) {
        if (isStrictModeActive.value && !value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't turn off Instagram Reels protection.")
            return
        }
        instagramBlockReels.value = value
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("instagram_block_reels", value)
            .apply()
    }

    fun setInstagramReelsLimitMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(0, 12 * 60)
        if (isStrictModeActive.value && instagramBlockReels.value) {
            val current = instagramReelsLimitMinutes.value
            val isLoosening = (current == 0 && clamped > 0) || (current > 0 && clamped > current)
            if (isLoosening) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You can reduce the Reels time limit, but cannot increase it.")
                return
            }
        }
        instagramReelsLimitMinutes.value = clamped
        instagramBlockReels.value = true
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putInt("instagram_reels_limit_minutes", clamped)
            .putBoolean("instagram_block_reels", true)
            .apply()
    }

    fun resetInstagramReelsUsageToday() {
        if (isStrictModeActive.value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't reset today's Reels scroll timer.")
            return
        }
        val today = TimeUtils.localEpochDay(TrustedClock.now())
        instagramReelsUsedSecondsToday.value = 0L
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putLong("instagram_reels_used_millis_today", 0L)
            .putLong("instagram_reels_reset_epoch_day", today)
            .apply()
    }

    fun setSnapchatBlockSpotlight(value: Boolean) {
        if (isStrictModeActive.value && !value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't turn off Snapchat Spotlight block.")
            return
        }
        snapchatBlockSpotlight.value = value
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("snapchat_block_spotlight", value)
            .apply()
    }

    fun setWhatsappBlockStatus(value: Boolean) {
        if (isStrictModeActive.value && !value) {
            actionBlockedMessage.tryEmit("Strict Mode is ON: Can't turn off WhatsApp/Telegram Chat-Only Mode.")
            return
        }
        whatsappBlockStatus.value = value
        context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("whatsapp_block_status", value)
            .apply()
    }

    private fun refreshShortFormUsageFromPrefs() {
        val prefs = context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
        val today = TimeUtils.localEpochDay(TrustedClock.now())

        val ytResetDay = prefs.getLong("youtube_shorts_reset_epoch_day", 0L)
        val ytUsedMillis = if (ytResetDay != today) 0L else prefs.getLong("youtube_shorts_used_millis_today", 0L)
        youtubeShortsUsedSecondsToday.value = (ytUsedMillis / 1000L).coerceAtLeast(0L)

        val igResetDay = prefs.getLong("instagram_reels_reset_epoch_day", 0L)
        val igUsedMillis = if (igResetDay != today) 0L else prefs.getLong("instagram_reels_used_millis_today", 0L)
        instagramReelsUsedSecondsToday.value = (igUsedMillis / 1000L).coerceAtLeast(0L)

        youtubeShortsLastCountInfo.value = prefs.getString("youtube_shorts_last_count_info", "") ?: ""
        instagramReelsLastCountInfo.value = prefs.getString("instagram_reels_last_count_info", "") ?: ""
    }

    private val dbDailyAnalytics: StateFlow<DailyAnalytics> = repository.allSessions
        .map { sessions ->
            val todaySessions = sessions.filter {
                isToday(it.startTime) || isToday(it.actualEndTime) || it.isActive
            }
            val completed = todaySessions.count { it.sessionStatus == "Completed" }
            val endedEarly = todaySessions.count { it.sessionStatus == "Ended Early" }
            val expired = todaySessions.count { it.sessionStatus == "Expired" }
            val totalActualSeconds = todaySessions.sumOf { effectiveSessionSeconds(it) }
            val total = completed + endedEarly + expired
            val successRate = if (total == 0) 0 else ((completed + expired) * 100 / total)
            DailyAnalytics(
                totalActualFocusTimeSeconds = totalActualSeconds,
                completedSessions = completed + expired,
                endedEarlySessions = endedEarly,
                expiredSessions = expired,
                successRate = successRate
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DailyAnalytics())

    val dailyAnalytics: StateFlow<DailyAnalytics> = dbDailyAnalytics

    val weeklyTrends: StateFlow<List<TrendPoint>> = repository.allSessions
        .map { sessions ->
            val sdf = java.text.SimpleDateFormat("E", java.util.Locale.getDefault())
            val list = mutableListOf<TrendPoint>()
            for (i in 6 downTo 0) {
                val calendar = java.util.Calendar.getInstance()
                calendar.add(java.util.Calendar.DAY_OF_YEAR, -i)
                
                val startOfDay = calendar.apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                
                val endOfDay = calendar.apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 23)
                    set(java.util.Calendar.MINUTE, 59)
                    set(java.util.Calendar.SECOND, 59)
                    set(java.util.Calendar.MILLISECOND, 999)
                }.timeInMillis
                
                val dayLabel = sdf.format(calendar.time)
                val daySessions = sessions.filter { it.startTime in startOfDay..endOfDay }
                
                val completed = daySessions.count { it.sessionStatus == "Completed" }
                val endedEarly = daySessions.count { it.sessionStatus == "Ended Early" }
                val expired = daySessions.count { it.sessionStatus == "Expired" }
                val totalActualSeconds = daySessions.sumOf { effectiveSessionSeconds(it) }
                
                val total = completed + endedEarly + expired
                val successRate = if (total == 0) 0 else ((completed + expired) * 100 / total)
                val actualMinutes = totalActualSeconds / 60f
                
                list.add(TrendPoint(dayLabel, successRate, actualMinutes))
            }
            list
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allSessions: StateFlow<List<FocusSession>> = repository.allSessions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val maturedSessions: StateFlow<List<FocusSession>> = repository.maturedSessions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todayCompletedFocusMinutes: StateFlow<Int> = maturedSessions
        .map { sessions ->
            val todayDay = TimeUtils.localEpochDay(TrustedClock.now())
            sessions.sumOf { session ->
                val refTime = if (session.actualEndTime > 0L) session.actualEndTime else session.endTime
                if (TimeUtils.localEpochDay(refTime) == todayDay) {
                    (session.actualDurationSeconds / 60L).toInt().coerceAtLeast(session.durationMinutes)
                } else {
                    0
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val advancedAnalytics: StateFlow<AdvancedAnalytics> = repository.allSessions
        .map { sessions ->
            val nowCal = java.util.Calendar.getInstance()
            val todayStart = nowCal.apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            
            val todayEnd = nowCal.apply {
                set(java.util.Calendar.HOUR_OF_DAY, 23)
                set(java.util.Calendar.MINUTE, 59)
                set(java.util.Calendar.SECOND, 59)
                set(java.util.Calendar.MILLISECOND, 999)
            }.timeInMillis

            val weekCal = java.util.Calendar.getInstance()
            weekCal.add(java.util.Calendar.DAY_OF_YEAR, -6)
            val weekStart = weekCal.apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis

            val monthCal = java.util.Calendar.getInstance()
            monthCal.add(java.util.Calendar.DAY_OF_YEAR, -29)
            val monthStart = monthCal.apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis

            val todaySessions = sessions.filter { it.startTime in todayStart..todayEnd }
            val todayFocusTimeSeconds = todaySessions.sumOf { effectiveSessionSeconds(it) }
            val todaySessionsCompleted = todaySessions.count { it.sessionStatus == "Completed" || it.sessionStatus == "Expired" }
            val todaySessionsEndedEarly = todaySessions.count { it.sessionStatus == "Ended Early" }

            val weeklySessions = sessions.filter { it.startTime in weekStart..TrustedClock.now() && !it.isActive && it.sessionStatus != "Active" }
            val weeklyActualSeconds = weeklySessions.sumOf { effectiveSessionSeconds(it) }
            val weeklyFocusHours = weeklyActualSeconds / 3600f
            val weeklySessionsCount = weeklySessions.size
            val weeklyCompleted = weeklySessions.count { it.sessionStatus == "Completed" || it.sessionStatus == "Expired" }
            val weeklySuccessRate = if (weeklySessionsCount == 0) 0 else (weeklyCompleted * 100 / weeklySessionsCount)

            val monthlySessions = sessions.filter { it.startTime in monthStart..TrustedClock.now() && !it.isActive && it.sessionStatus != "Active" }
            val monthlyActualSeconds = monthlySessions.sumOf { effectiveSessionSeconds(it) }
            val monthlyFocusHours = monthlyActualSeconds / 3600f
            val longestSessionSeconds = monthlySessions.maxOfOrNull { it.actualDurationSeconds } ?: 0L
            val longestSessionMinutes = (longestSessionSeconds / 60L).toInt()

            val sdfDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            val completedDaysSet = sessions
                .filter { it.sessionStatus == "Completed" || it.sessionStatus == "Expired" }
                .map { sdfDate.format(java.util.Date(it.startTime)) }
                .toSet()

            val totalFocusDays = completedDaysSet.size
            val todayStr = sdfDate.format(java.util.Date())
            var currentStreak = 0
            var longestStreak = 0
            
            if (completedDaysSet.isNotEmpty()) {
                val sortedDates = completedDaysSet.map { sdfDate.parse(it)!! }.sorted()
                val yesterdayCal = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
                val yesterdayStr = sdfDate.format(yesterdayCal.time)
                
                val checkCal = java.util.Calendar.getInstance()
                var streakCount = 0
                if (completedDaysSet.contains(todayStr)) {
                    streakCount = 1
                    checkCal.add(java.util.Calendar.DAY_OF_YEAR, -1)
                    while (completedDaysSet.contains(sdfDate.format(checkCal.time))) {
                        streakCount++
                        checkCal.add(java.util.Calendar.DAY_OF_YEAR, -1)
                    }
                } else if (completedDaysSet.contains(yesterdayStr)) {
                    streakCount = 1
                    checkCal.add(java.util.Calendar.DAY_OF_YEAR, -2)
                    while (completedDaysSet.contains(sdfDate.format(checkCal.time))) {
                        streakCount++
                        checkCal.add(java.util.Calendar.DAY_OF_YEAR, -1)
                    }
                }
                currentStreak = streakCount

                if (sortedDates.isNotEmpty()) {
                    val firstDate = sortedDates.first()
                    val lastDate = sortedDates.last()
                    
                    val loopCal = java.util.Calendar.getInstance().apply { time = firstDate }
                    val targetCal = java.util.Calendar.getInstance().apply { time = lastDate }
                    
                    var currentRun = 0
                    while (!loopCal.after(targetCal)) {
                        val dateStr = sdfDate.format(loopCal.time)
                        if (completedDaysSet.contains(dateStr)) {
                            currentRun++
                            if (currentRun > longestStreak) {
                                longestStreak = currentRun
                            }
                        } else {
                            currentRun = 0
                        }
                        loopCal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                    }
                }
            }

            val monthlyCompleted = monthlySessions.count { it.sessionStatus == "Completed" || it.sessionStatus == "Expired" }
            val monthlyEndedEarly = monthlySessions.count { it.sessionStatus == "Ended Early" }
            val monthlyActualMinutes = monthlyActualSeconds / 60f
            val rawScore = (monthlyCompleted * 15 + monthlyActualMinutes * 1.5f - monthlyEndedEarly * 10).toInt()
            val productivityScore = rawScore.coerceIn(0, 100)

            val calendarDays = mutableListOf<CalendarDay>()
            val sdfDayOfWeek = java.text.SimpleDateFormat("E", java.util.Locale.getDefault())
            
            for (i in 27 downTo 0) {
                val loopCal = java.util.Calendar.getInstance()
                loopCal.add(java.util.Calendar.DAY_OF_YEAR, -i)
                val dateStr = sdfDate.format(loopCal.time)
                
                val daySessions = sessions.filter {
                    sdfDate.format(java.util.Date(it.startTime)) == dateStr &&
                        !it.isActive && it.sessionStatus != "Active"
                }
                val hasCompleted = daySessions.any { it.sessionStatus == "Completed" || it.sessionStatus == "Expired" }
                val hasMissed = daySessions.isNotEmpty() && !hasCompleted
                
                calendarDays.add(
                    CalendarDay(
                        dateString = dateStr,
                        dayOfMonth = loopCal.get(java.util.Calendar.DAY_OF_MONTH),
                        dayOfWeek = sdfDayOfWeek.format(loopCal.time),
                        isProductive = hasCompleted,
                        isMissed = hasMissed,
                        isToday = dateStr == todayStr
                    )
                )
            }

            AdvancedAnalytics(
                todayFocusTimeSeconds = todayFocusTimeSeconds,
                todaySessionsCompleted = todaySessionsCompleted,
                todaySessionsEndedEarly = todaySessionsEndedEarly,
                weeklyFocusHours = weeklyFocusHours,
                weeklySessionsCount = weeklySessionsCount,
                weeklySuccessRate = weeklySuccessRate,
                monthlyFocusHours = monthlyFocusHours,
                longestSessionMinutes = longestSessionMinutes,
                longestStreak = longestStreak,
                currentStreak = currentStreak,
                totalFocusDays = totalFocusDays,
                productivityScore = productivityScore,
                calendarDays = calendarDays
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AdvancedAnalytics())

    init {
        com.example.ui.helper.SmartNightModeManager.startMonitoring(viewModelScope)
        loadInstalledApps()
        checkAndCleanupExpiredSession()
        startExpiredBlocksDeactivationLoop()

        // Observe session completion to trigger reflection prompt & stop focus sound
        viewModelScope.launch {
            repository.sessionCompletedNaturally.collect { completed ->
                if (completed) {
                    FocusSoundGenerator.stop()
                    _showReflectionPrompt.value = true
                }
            }
        }

        // Load settings in deterministic order and run one-time v10 Strict Mode reset before UI renders
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.resetStrictModeOnNewInstall(context)
            } catch (e: Exception) {
                Log.e("FocusViewModel", "Error performing one-time strict mode reset v10", e)
            }

            val prefs = context.getSharedPreferences("focuss_buddy_settings", Context.MODE_PRIVATE)
            val savedYoutubeShorts = prefs.getBoolean("youtube_block_shorts", false)
            val savedYoutubeStudy = prefs.getBoolean("youtube_study_mode", false)
            val savedInstagramReels = prefs.getBoolean("instagram_block_reels", false)
            val savedSnapchatSpotlight = prefs.getBoolean("snapchat_block_spotlight", false)
            val savedWhatsappStatus = prefs.getBoolean("whatsapp_block_status", false)
            val savedYtShortsLimitMin = prefs.getInt("youtube_shorts_limit_minutes", 0)
            val savedIgReelsLimitMin = prefs.getInt("instagram_reels_limit_minutes", 0)

            val migratedToNeonV7 = prefs.getBoolean("migrated_to_neon_black_v7", false)
            val savedAccentTheme = if (!migratedToNeonV7) {
                prefs.edit()
                    .putString("accent_theme", "Neon Black")
                    .putBoolean("migrated_to_neon_black_v7", true)
                    .apply()
                try { repository.saveSetting("accent_theme", "Neon Black") } catch (e: Exception) { }
                "Neon Black"
            } else {
                val dbAccentTheme = try { repository.getSetting("accent_theme") } catch (e: Exception) { null }
                dbAccentTheme ?: prefs.getString("accent_theme", "Neon Black") ?: "Neon Black"
            }

            youtubeBlockShorts.value = savedYoutubeShorts
            youtubeStudyMode.value = savedYoutubeStudy
            instagramBlockReels.value = savedInstagramReels
            snapchatBlockSpotlight.value = savedSnapchatSpotlight
            whatsappBlockStatus.value = savedWhatsappStatus
            youtubeShortsLimitMinutes.value = savedYtShortsLimitMin
            instagramReelsLimitMinutes.value = savedIgReelsLimitMin
            refreshShortFormUsageFromPrefs()
            accentTheme.value = savedAccentTheme

            _isInitialized.value = true

            // Ensure Morning 5 AM - 9 AM Strict Schedule is armed if Morning Lock is enabled
            try {
                if (repository.getSetting("morning_lock_enabled") == "true") {
                    setMorningLockEnabled(true)
                }
            } catch (e: Exception) {
                Log.e("FocusViewModel", "Error syncing morning lock schedule on init", e)
            }

            activeSession.collect { session ->
                if (session == null || !session.isActive) {
                    FocusSoundGenerator.stop()
                }
            }
        }
    }

    private fun checkAndCleanupExpiredSession() {
        viewModelScope.launch {
            try {
                repository.resetStrictModeOnNewInstall(context)
            } catch (_: Exception) {}

            val active = repository.getActiveSessionSync()
            val now = TrustedClock.now()
            if (active != null && active.isActive && now >= active.endTime) {
                repository.stopActiveSession("Expired")
            }
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _isLoadingApps.value = true
            val apps = withContext(Dispatchers.IO) {
                try {
                    val pm = context.packageManager
                    val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                    }
                    val resolvedInfos = pm.queryIntentActivities(mainIntent, 0)
                    resolvedInfos
                        .filter { it.activityInfo.packageName != context.packageName }
                        .map { info ->
                            val packageName = info.activityInfo.packageName
                            val appName = info.loadLabel(pm).toString()
                            AppInfo(packageName, appName)
                        }.distinctBy { it.packageName }.sortedBy { it.appName }
                } catch (e: Exception) {
                    emptyList()
                }
            }
            _installedApps.value = apps
            _isLoadingApps.value = false
        }
    }

    fun toggleAppBlocked(app: AppInfo) {
        viewModelScope.launch {
            val isStrict = isStrictSessionCurrentlyActive()
            if (app.isBlocked) {
                if (isStrict) {
                    actionBlockedMessage.tryEmit("Strict Mode is ON: You can add new blocked apps, but cannot unblock existing apps.")
                    return@launch
                }
                repository.removeBlockedApp(app.packageName)
            } else {
                // Adding a new blocked app is ALWAYS allowed, even when Strict Mode is ON!
                repository.addBlockedApp(BlockedApp(app.packageName, app.appName))
            }
        }
    }

    // --- App Lock (PIN-gated apps) ---

    suspend fun hasAppLockPin(): Boolean {
        return !repository.getSetting("app_lock_pin_hash").isNullOrBlank()
    }

    suspend fun setAppLockPin(pin: String) {
        repository.saveSetting("app_lock_pin_hash", PinSecurity.hash(pin))
        PinSecurity.recordSuccess(context)
    }

    /** Seconds left on the App Lock PIN lockout (0 = not locked out). */
    fun appLockLockoutSeconds(): Long = (PinSecurity.remainingLockMs(context) + 999) / 1000

    suspend fun verifyAppLockPin(pin: String): Boolean {
        if (PinSecurity.remainingLockMs(context) > 0) return false
        val stored = repository.getSetting("app_lock_pin_hash") ?: return false
        val ok = PinSecurity.verify(pin, stored)
        if (ok) {
            if (PinSecurity.isLegacy(stored)) repository.saveSetting("app_lock_pin_hash", PinSecurity.hash(pin))
            PinSecurity.recordSuccess(context)
        } else {
            PinSecurity.recordFailure(context)
        }
        return ok
    }

    fun toggleAppLocked(app: AppInfo) {
        viewModelScope.launch {
            if (app.isLocked) {
                if (isStrictSessionCurrentlyActive()) {
                    actionBlockedMessage.tryEmit("Strict Mode is ON: Can't remove apps from App Lock while Strict Mode is active.")
                    return@launch
                }
                repository.removeLockedApp(app.packageName)
            } else {
                repository.addLockedApp(LockedApp(app.packageName, app.appName))
            }
        }
    }

    /** Banking Pause settings are frozen while a Strict Mode session runs (else "add Instagram" would be a bypass). */
    private suspend fun bankingEditsLocked(): Boolean {
        return isStrictSessionCurrentlyActive()
    }

    fun setBankingPauseEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (bankingEditsLocked()) return@launch
            repository.saveSetting("banking_pause_enabled", enabled.toString())
        }
    }

    fun toggleBankingApp(app: AppInfo) {
        viewModelScope.launch {
            if (bankingEditsLocked()) return@launch
            val blockedPkgs = repository.getBlockedAppsList().map { it.packageName }.toSet()
            val longTermTargets = repository.getActiveLongTermBlocksList()
                .filter { it.type == "APP" && it.isActive }
                .map { it.target }
                .toSet()
            val current = BankingPausePolicy.parsePackages(repository.getSetting("banking_pause_packages"))
            val updated = when {
                current.contains(app.packageName) -> current - app.packageName
                BankingPausePolicy.isEligible(app.packageName, blockedPkgs, longTermTargets) -> current + app.packageName
                else -> current
            }
            repository.saveSetting("banking_pause_packages", BankingPausePolicy.serializePackages(updated))
        }
    }

    fun startFocusSession(minutes: Int, isStrict: Boolean, totalMs: Long? = null) {
        viewModelScope.launch {
            repository.startFocusSession(minutes, isStrict, totalMs)
        }
    }

    fun stopActiveSession() {
        FocusSoundGenerator.stop()
        viewModelScope.launch {
            repository.stopActiveSession()
        }
    }

    val strictBypassRequestedAt: StateFlow<Long> = repository.getSettingFlow("strict_bypass_requested_at")
        .map { it?.toLongOrNull() ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val deactivationMethod: StateFlow<String> = repository.getSettingFlow("strict_deactivation_method")
        .map { it ?: "TIME_ONLY" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "TIME_ONLY")

    fun requestStrictModeOverride() {
        viewModelScope.launch {
            repository.saveSetting("strict_bypass_requested_at", TrustedClock.now().toString())
        }
    }

    fun cancelStrictModeOverrideRequest() {
        viewModelScope.launch {
            repository.saveSetting("strict_bypass_requested_at", "0")
        }
    }

    fun deactivateStrictModeViaOverride() {
        viewModelScope.launch {
            val method = repository.getSetting("strict_deactivation_method") ?: "TIME_ONLY"
            if (method != "EXTREME_OVERRIDE") return@launch
            repository.deactivateStrictModeOverride()
            repository.stopActiveSession(status = "Ended Early", force = true)
            repository.saveSetting("strict_bypass_requested_at", "0")
        }
    }

    private fun startExpiredBlocksDeactivationLoop() {
        viewModelScope.launch {
            while (true) {
                try {
                    val now = TrustedClock.now()
                    repository.deactivateExpiredBlocks(now)
                    val active = repository.getActiveSessionSync()
                    if (active != null && active.isActive && now >= active.endTime) {
                        repository.stopActiveSession("Expired")
                    }
                    refreshShortFormUsageFromPrefs()
                } catch (e: Exception) {
                    Log.e("FocusViewModel", "Error deactivating expired blocks", e)
                }
                kotlinx.coroutines.delay(2000L)
            }
        }
    }

    fun cleanDomain(input: String): String {
        var clean = input.lowercase().trim()
        if (clean.startsWith("http://")) {
            clean = clean.substring(7)
        } else if (clean.startsWith("https://")) {
            clean = clean.substring(8)
        }
        val slashIndex = clean.indexOf('/')
        if (slashIndex != -1) {
            clean = clean.substring(0, slashIndex)
        }
        val questionIndex = clean.indexOf('?')
        if (questionIndex != -1) {
            clean = clean.substring(0, questionIndex)
        }
        val hashIndex = clean.indexOf('#')
        if (hashIndex != -1) {
            clean = clean.substring(0, hashIndex)
        }
        val colonIndex = clean.indexOf(':')
        if (colonIndex != -1) {
            clean = clean.substring(0, colonIndex)
        }
        if (clean.startsWith("www.")) {
            clean = clean.substring(4)
        }
        return clean.trim()
    }

    // Long Term Block operations:
    // - When Strict Mode is ON: user CAN add any new App, Website, or Daily Quota block,
    //   but CANNOT remove or edit/loosen existing blocks.
    // - When Strict Mode is OFF: user CAN add, edit, and remove any block freely (to fix mistakes/typos).
    fun addLongTermBlock(
        type: String,
        target: String,
        targetLabel: String,
        reason: String,
        startDate: Long,
        endDate: Long,
        dailyLimitSeconds: Long? = null
    ) {
        viewModelScope.launch {
            val isStrict = isStrictSessionCurrentlyActive()
            val now = TrustedClock.now()
            val existingForTarget = repository.getAllLongTermBlocksList().firstOrNull {
                it.type == type && it.target.equals(target, ignoreCase = true) && it.isActive && now <= it.endDate
            }
            if (existingForTarget != null && isStrict) {
                val endDateShortened = endDate < existingForTarget.endDate
                val quotaLoosened = (existingForTarget.dailyLimitSeconds == null && dailyLimitSeconds != null) ||
                    (existingForTarget.dailyLimitSeconds != null && dailyLimitSeconds != null && dailyLimitSeconds > existingForTarget.dailyLimitSeconds)
                if (endDateShortened || quotaLoosened) {
                    actionBlockedMessage.tryEmit("Strict Mode is ON: Cannot shorten or loosen an already active block for $targetLabel.")
                    return@launch
                }
                repository.addLongTermBlock(
                    existingForTarget.copy(
                        reason = reason.ifBlank { existingForTarget.reason },
                        endDate = maxOf(endDate, existingForTarget.endDate),
                        dailyLimitSeconds = dailyLimitSeconds
                    )
                )
                return@launch
            }

            val block = LongTermBlock(
                id = existingForTarget?.id ?: 0,
                type = type,
                target = target,
                targetLabel = targetLabel,
                reason = reason,
                startDate = startDate,
                endDate = endDate,
                isActive = true,
                dailyLimitSeconds = dailyLimitSeconds,
                usedSecondsToday = existingForTarget?.usedSecondsToday ?: 0L,
                usedMillisToday = existingForTarget?.usedMillisToday ?: 0L,
                lastUsageResetEpochDay = existingForTarget?.lastUsageResetEpochDay ?: 0L
            )
            repository.addLongTermBlock(block)
        }
    }

    fun updateLongTermBlock(
        id: Int,
        type: String,
        target: String,
        targetLabel: String,
        reason: String,
        startDate: Long,
        endDate: Long,
        dailyLimitSeconds: Long? = null
    ) {
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You cannot edit existing blocks while Strict Mode is active.")
                return@launch
            }
            val existing = repository.getLongTermBlockById(id)
            if (type == "APP") {
                val preserveUsage = existing != null && existing.target == target
                val updated = LongTermBlock(
                    id = if (existing != null) id else 0,
                    type = "APP",
                    target = target,
                    targetLabel = targetLabel,
                    reason = reason,
                    startDate = startDate,
                    endDate = endDate,
                    isActive = TrustedClock.now() < endDate,
                    dailyLimitSeconds = dailyLimitSeconds,
                    usedSecondsToday = if (preserveUsage) existing!!.usedSecondsToday else 0L,
                    usedMillisToday = if (preserveUsage) existing!!.usedMillisToday else 0L,
                    lastUsageResetEpochDay = if (preserveUsage) existing!!.lastUsageResetEpochDay else 0L
                )
                repository.addLongTermBlock(updated)
            } else {
                if (existing != null) {
                    repository.removeLongTermBlock(id)
                }
                val cleaned = cleanDomain(target)
                repository.addWebsiteBlock(
                    WebsiteBlock(
                        domain = cleaned,
                        reason = reason,
                        startDate = startDate,
                        endDate = endDate,
                        isActive = TrustedClock.now() < endDate
                    )
                )
            }
        }
    }

    fun removeLongTermBlock(id: Int) {
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You can add new blocks, but cannot remove blocks while Strict Mode is active.")
                return@launch
            }
            repository.removeLongTermBlock(id)
        }
    }

    fun addWebsiteBlock(domain: String, reason: String, startDate: Long, endDate: Long) {
        viewModelScope.launch {
            val cleaned = cleanDomain(domain)
            if (cleaned.isBlank()) return@launch
            val isStrict = isStrictSessionCurrentlyActive()
            val now = TrustedClock.now()
            val existing = repository.getAllWebsiteBlocksList().firstOrNull {
                it.domain.equals(cleaned, ignoreCase = true) && it.isActive && now <= it.endDate
            }
            if (existing != null && isStrict && endDate < existing.endDate) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: Cannot shorten an already active website block for $cleaned.")
                return@launch
            }
            val block = WebsiteBlock(
                id = existing?.id ?: 0,
                domain = cleaned,
                reason = reason,
                startDate = startDate,
                endDate = if (existing != null && isStrict) maxOf(endDate, existing.endDate) else endDate,
                isActive = true
            )
            repository.addWebsiteBlock(block)
        }
    }

    fun updateWebsiteBlock(
        id: Int,
        type: String,
        target: String,
        targetLabel: String,
        reason: String,
        startDate: Long,
        endDate: Long,
        dailyLimitSeconds: Long? = null
    ) {
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You cannot edit existing website blocks while Strict Mode is active.")
                return@launch
            }
            val existing = repository.getWebsiteBlockById(id)
            if (type == "WEBSITE") {
                val cleaned = cleanDomain(target)
                if (cleaned.isBlank()) return@launch
                val updated = WebsiteBlock(
                    id = if (existing != null) id else 0,
                    domain = cleaned,
                    reason = reason,
                    startDate = startDate,
                    endDate = endDate,
                    isActive = TrustedClock.now() < endDate
                )
                repository.addWebsiteBlock(updated)
            } else {
                if (existing != null) {
                    repository.removeWebsiteBlock(id)
                }
                repository.addLongTermBlock(
                    LongTermBlock(
                        type = "APP",
                        target = target,
                        targetLabel = targetLabel,
                        reason = reason,
                        startDate = startDate,
                        endDate = endDate,
                        isActive = TrustedClock.now() < endDate,
                        dailyLimitSeconds = dailyLimitSeconds
                    )
                )
            }
        }
    }

    fun removeWebsiteBlock(id: Int) {
        viewModelScope.launch {
            if (isStrictSessionCurrentlyActive()) {
                actionBlockedMessage.tryEmit("Strict Mode is ON: You can add new website blocks, but cannot remove blocks while Strict Mode is active.")
                return@launch
            }
            repository.removeWebsiteBlock(id)
        }
    }

    fun incrementBlockedLaunches() {
        viewModelScope.launch {
            repository.incrementBlockedLaunches()
        }
    }

    fun isAccessibilityServiceEnabled(): Boolean {
        if (com.example.service.FocusAccessibilityService.instance != null) {
            return true
        }

        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
        if (am != null) {
            try {
                val enabledServices = am.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC)
                    ?: am.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    ?: emptyList()
                for (enabledService in enabledServices) {
                    val serviceInfo = enabledService.resolveInfo?.serviceInfo
                    if (serviceInfo != null) {
                        val pkg = serviceInfo.packageName ?: ""
                        val name = serviceInfo.name ?: ""
                        if (pkg == context.packageName && name.endsWith("FocusAccessibilityService")) {
                            return true
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("FocusViewModel", "Error querying getEnabledAccessibilityServiceList", e)
            }
        }

        try {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            if (enabled == 1) {
                val settingValue = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                if (!settingValue.isNullOrEmpty()) {
                    val splitter = TextUtils.SimpleStringSplitter(':')
                    splitter.setString(settingValue)
                    while (splitter.hasNext()) {
                        val accessService = splitter.next()
                        if (accessService.contains(context.packageName) && accessService.contains("FocusAccessibilityService")) {
                            return true
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("FocusViewModel", "Error checking secure settings accessibility list", e)
        }
        return false
    }

    fun isUsageStatsPermissionGranted(): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val mode = appOps.noteOpNoThrow(
                android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                context.packageName
            )
            mode == android.app.AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    fun setBatteryOptimizationPromptShown() {
        viewModelScope.launch {
            repository.saveSetting("battery_optimization_prompt_shown", "true")
        }
    }

    suspend fun isBatteryOptimizationPromptShown(): Boolean {
        return repository.getSetting("battery_optimization_prompt_shown") == "true"
    }

    suspend fun saveSetting(key: String, value: String) {
        repository.saveSetting(key, value)
    }

    suspend fun getSetting(key: String): String? {
        return repository.getSetting(key)
    }

    override fun onCleared() {
        super.onCleared()
    }
}

class FocusViewModelFactory(
    private val repository: FocusRepository,
    private val context: Context
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(FocusViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return FocusViewModel(repository, context) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
