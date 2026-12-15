package me.neko.nzhelper

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import me.neko.nzhelper.core.crash.CrashLogManager
import me.neko.nzhelper.core.database.DbBootstrap
import me.neko.nzhelper.core.datastore.OnboardingSettings
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.service.TimerService
import me.neko.nzhelper.feature.about.AboutScreen
import me.neko.nzhelper.feature.about.OpenSourceScreen
import me.neko.nzhelper.feature.achievement.AchievementScreen
import me.neko.nzhelper.feature.addrecord.AddRecordFlow
import me.neko.nzhelper.feature.addrecord.AddRecordScreen
import me.neko.nzhelper.feature.ai.AiConfigScreen
import me.neko.nzhelper.feature.ai.AiProviderListScreen
import me.neko.nzhelper.feature.backup.BackupScreen
import me.neko.nzhelper.feature.crash.CrashLogScreen
import me.neko.nzhelper.feature.lock.GestureLockSetupScreen
import me.neko.nzhelper.feature.memory.MemoryLibraryScreen
import me.neko.nzhelper.feature.onboarding.OnboardingScreen
import me.neko.nzhelper.feature.recovery.DbRecoveryScreen
import me.neko.nzhelper.feature.recyclebin.RecycleBinScreen
import me.neko.nzhelper.feature.recyclebin.RecycleBinSettingsScreen
import me.neko.nzhelper.feature.settings.ChartManageScreen
import me.neko.nzhelper.feature.settings.ThemeSettingsScreen
import me.neko.nzhelper.feature.tagmanage.TagManageScreen
import me.neko.nzhelper.navigation.MainScreen
import me.neko.nzhelper.navigation.screenEnter
import me.neko.nzhelper.navigation.screenExit
import me.neko.nzhelper.navigation.screenPopEnter
import me.neko.nzhelper.navigation.screenPopExit
import me.neko.nzhelper.navigation.screenPredictivePopEnter
import me.neko.nzhelper.navigation.screenPredictivePopExit
import me.neko.nzhelper.ui.theme.NzHelperTheme

class MainActivity : AppCompatActivity() {
    private val stopRequest = MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        setContent {
            NzHelperTheme {
                val dbIssue by DbBootstrap.issue.collectAsState()
                val issue = dbIssue
                if (issue != null) {
                    DbRecoveryScreen(issue)
                } else {
                    AppContent(stopRequest)
                }
            }
        }
    }

    @Composable
    private fun AppContent(stopRequest: StateFlow<Int>) {
        val navController = rememberNavController()
        var startDestination by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(Unit) {
            startDestination = if (OnboardingSettings.isCompleted(this@MainActivity)) {
                "main"
            } else {
                "onboarding"
            }
        }

        val destination = startDestination
        if (destination == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else {
            NavHost(
                navController = navController,
                startDestination = destination,
                enterTransition = { screenEnter() },
                exitTransition = { screenExit() },
                popEnterTransition = { screenPopEnter() },
                popExitTransition = { screenPopExit() },
                predictivePopEnterTransition = { swipeEdge ->
                    screenPredictivePopEnter(swipeEdge)
                },
                predictivePopExitTransition = { swipeEdge ->
                    screenPredictivePopExit(swipeEdge)
                }
            ) {
                composable("onboarding") {
                    OnboardingScreen(
                        onFinish = {
                            OnboardingSettings.markCompleted(this@MainActivity)
                            if (navController.previousBackStackEntry != null) {
                                navController.popBackStack()
                            } else {
                                navController.navigate("main") {
                                    popUpTo("onboarding") { inclusive = true }
                                }
                            }
                        }
                    )
                }
                composable("main") {
                    MainScreen(
                        rootNavController = navController,
                        stopRequest = stopRequest
                    )
                    LaunchedEffect(Unit) {
                        if (CrashLogManager.hasUnread(this@MainActivity)) {
                            navController.navigate("crash_logs")
                        }
                    }
                }
                composable(
                    route = "add_record?flow={flow}&elapsed={elapsed}&editSession={editSession}" +
                            "&timerPhotos={timerPhotos}&timerVideos={timerVideos}",
                    arguments = listOf(
                        navArgument("flow") {
                            type = NavType.StringType
                            defaultValue = AddRecordFlow.MANUAL.key
                        },
                        navArgument("elapsed") {
                            type = NavType.IntType
                            defaultValue = 0
                        },
                        navArgument("editSession") {
                            type = NavType.StringType
                            defaultValue = ""
                        },
                        navArgument("timerVideos") {
                            type = NavType.StringType
                            defaultValue = ""
                        },
                        navArgument("timerPhotos") {
                            type = NavType.StringType
                            defaultValue = ""
                        }
                    )
                ) { backStackEntry ->
                    val editJson =
                        backStackEntry.arguments?.getString("editSession").orEmpty()
                    val editSession = remember(editJson) {
                        if (editJson.isBlank()) {
                            null
                        } else {
                            try {
                                NzApplication.gson.fromJson(editJson, Session::class.java)
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                    val timerPhotos = remember(backStackEntry) {
                        val json = backStackEntry.arguments?.getString("timerPhotos").orEmpty()
                        if (json.isBlank()) emptyList() else {
                            NzApplication.gson.fromJson(json, Array<SessionPhoto>::class.java).toList()
                        }
                    }
                    val timerVideos = remember(backStackEntry) {
                        val json = backStackEntry.arguments?.getString("timerVideos").orEmpty()
                        if (json.isBlank()) emptyList() else {
                            NzApplication.gson.fromJson(json, Array<SessionVideo>::class.java).toList()
                        }
                    }
                    AddRecordScreen(
                        flow = AddRecordFlow.fromKey(
                            backStackEntry.arguments?.getString("flow")
                        ),
                        elapsedSeconds =
                            backStackEntry.arguments?.getInt("elapsed") ?: 0,
                        editSession = editSession,
                        timerPhotos = timerPhotos,
                        timerVideos = timerVideos,
                        onResumeTimer = {
                            startService(Intent(this@MainActivity, TimerService::class.java).apply {
                                action = TimerService.ACTION_START
                            })
                        },
                        onClose = { navController.popBackStack() }
                    )
                }
                composable("about") {
                    val aboutNav = rememberNavController()
                    NavHost(
                        navController = aboutNav,
                        startDestination = "about",
                        enterTransition = { screenEnter() },
                        exitTransition = { screenExit() },
                        popEnterTransition = { screenPopEnter() },
                        popExitTransition = { screenPopExit() },
                        predictivePopEnterTransition = { swipeEdge ->
                            screenPredictivePopEnter(swipeEdge)
                        },
                        predictivePopExitTransition = { swipeEdge ->
                            screenPredictivePopExit(swipeEdge)
                        }
                    ) {
                        composable("about") { AboutScreen(aboutNav) }
                        composable("open_source") { OpenSourceScreen(aboutNav) }
                    }
                }
                composable("ai_config") {
                    val aiNav = rememberNavController()
                    NavHost(
                        navController = aiNav,
                        startDestination = "config",
                        enterTransition = { screenEnter() },
                        exitTransition = { screenExit() },
                        popEnterTransition = { screenPopEnter() },
                        popExitTransition = { screenPopExit() },
                        predictivePopEnterTransition = { swipeEdge ->
                            screenPredictivePopEnter(swipeEdge)
                        },
                        predictivePopExitTransition = { swipeEdge ->
                            screenPredictivePopExit(swipeEdge)
                        }
                    ) {
                        composable("config") {
                            AiConfigScreen(
                                onBack = { navController.popBackStack() },
                                onProviders = { aiNav.navigate("providers") }
                            )
                        }
                        composable("providers") {
                            AiProviderListScreen(onBack = { aiNav.popBackStack() })
                        }
                    }
                }
                composable("backup") {
                    BackupScreen(onBack = { navController.popBackStack() })
                }
                composable("recycle_bin") {
                    RecycleBinScreen(onBack = { navController.popBackStack() })
                }
                composable("memory_library") {
                    MemoryLibraryScreen(onBack = { navController.popBackStack() })
                }
                composable("recycle_bin_settings") {
                    RecycleBinSettingsScreen(
                        onBack = { navController.popBackStack() },
                        onNavigateToRecycleBin = { navController.navigate("recycle_bin") }
                    )
                }
                composable("gesture_lock") {
                    GestureLockSetupScreen(onBack = { navController.popBackStack() })
                }
                composable("tag_manage") {
                    TagManageScreen(onBack = { navController.popBackStack() })
                }
                composable("crash_logs") {
                    CrashLogScreen(
                        onClose = { navController.popBackStack() },
                        onRestart = {
                            navController.navigate("main") {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    )
                }
                composable("theme_settings") {
                    ThemeSettingsScreen(onBack = { navController.popBackStack() })
                }
                composable("chart_manage") {
                    ChartManageScreen(onBack = { navController.popBackStack() })
                }
                composable("achievement") {
                    AchievementScreen(onBack = { navController.popBackStack() })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_STOP_CONFIRM) {
            stopRequest.update { it + 1 }
            intent.action = null
        }
    }

    companion object {
        const val ACTION_OPEN_STOP_CONFIRM = "me.neko.nzhelper.ACTION_OPEN_STOP_CONFIRM"
    }
}
