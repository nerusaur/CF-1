package com.childfocus

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.childfocus.ui.LandingScreen
import com.childfocus.ui.SafetyModeScreen
import com.childfocus.ui.WebBlockerScreen
import com.childfocus.ui.theme.ChildFocusTheme
import com.childfocus.viewmodel.SafetyViewModel

// ─── Nav destinations ─────────────────────────────────────────────────────────
private sealed class Screen(val route: String, val label: String, val icon: ImageVector) {
    object Home       : Screen("home",        "Home",        Icons.Default.Home)
    object Safety     : Screen("safety",      "Safety Mode", Icons.Default.Shield)
    object WebBlocker : Screen("web_blocker", "Web Blocker", Icons.Default.Lock)
}
private val NAV_ITEMS = listOf(Screen.Home, Screen.Safety, Screen.WebBlocker)

// ─── Theme colours (match your existing palette) ──────────────────────────────
private val NavyMid  = Color(0xFF1B2D3E)
private val Teal     = Color(0xFF00C9A7)
private val Muted    = Color(0xFF8BA3B8)

/**
 * MainActivity — v7
 *
 * Changes from v6:
 *   • Wraps existing screens in a bottom-nav Scaffold with three tabs:
 *       Home  |  Safety Mode  |  Web Blocker
 *   • Safety Mode still reacts to SafetyViewModel state exactly as before.
 *   • All broadcast receiver / accessibility / permission logic is unchanged.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: SafetyViewModel by viewModels()

    // ── Classification broadcast receiver ─────────────────────────────────────

    private val classificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val videoId = intent.getStringExtra("video_id") ?: "unknown"
            val label   = intent.getStringExtra("oir_label") ?: "Neutral"
            val score   = intent.getFloatExtra("score_final", 0f)
            val cached  = intent.getBooleanExtra("cached", false)

            when {
                label.equals("Analyzing", ignoreCase = true) ->
                    viewModel.setAnalyzing(videoId)

                label.equals("Overstimulating", ignoreCase = true) ||
                        label.equals("Overstimulation",  ignoreCase = true) ->
                    viewModel.setBlocked(videoId, score)

                label.equals("error", ignoreCase = true) ->
                    viewModel.setError(videoId)

                // Educational, Neutral — safe content
                else ->
                    viewModel.setAllowed(label, score, cached)
            }
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Request POST_NOTIFICATIONS permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_CODE_NOTIFICATIONS
                )
            }
        }

        setContent {
            ChildFocusTheme {
                val safetyOn      by viewModel.safetyModeOn.collectAsState()
                val classifyState by viewModel.classifyState.collectAsState()
                val isWaiting     by viewModel.isWaitingForService.collectAsState()

                // Safety mode takes over the full screen (no bottom bar) —
                // exactly the same behaviour as v6.
                if (safetyOn) {
                    SafetyModeScreen(
                        classifyState  = classifyState,
                        onTurnOff      = { viewModel.turnOffSafetyMode() },
                        onDismissBlock = { viewModel.dismissBlock() }
                    )
                } else {
                    // Normal state — show bottom nav with all three tabs.
                    ChildFocusApp(
                        isWaiting = isWaiting,
                        onTurnOn  = { enableProtection() }
                    )
                }
            }
        }
    }

    /**
     * onResume handles both:
     *   1. Normal app resume — register the broadcast receiver.
     *   2. Return from Accessibility Settings — if service now active, auto-confirm.
     */
    override fun onResume() {
        super.onResume()

        // Register the classification result receiver
        LocalBroadcastManager.getInstance(this).registerReceiver(
            classificationReceiver,
            IntentFilter(ACTION_CLASSIFICATION_RESULT)
        )

        // Proton VPN-style auto-confirm after user enables service in Settings
        if (isAccessibilityServiceEnabled()) {
            viewModel.onServiceConfirmed()
        }
    }

    override fun onPause() {
        super.onPause()
        // Unregister to avoid leaking the receiver when the app is not in foreground
        LocalBroadcastManager.getInstance(this)
            .unregisterReceiver(classificationReceiver)
    }

    // ── Protection enable flow ────────────────────────────────────────────────

    private fun enableProtection() {
        if (isAccessibilityServiceEnabled()) {
            // Service already active (e.g. user killed app and re-opened)
            viewModel.onServiceConfirmed()
        } else {
            viewModel.setWaitingForService(true)
            openAccessibilitySettings()
        }
    }

    /**
     * On Android 13+ deep-links directly to ChildFocus's accessibility
     * detail page so the user sees exactly ONE toggle.
     * Falls back to the generic list on older Android versions.
     */
    private fun openAccessibilitySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val intent = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Deep-link unsupported on this device — fall through.
            }
        }
        // Fallback: generic accessibility list (Android 12 and below)
        startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    /**
     * Returns true when the ChildFocus accessibility service is registered
     * and enabled in Android's Accessibility Settings.
     */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceFqn =
            "$packageName/${packageName}.service.ChildFocusAccessibilityService"
        return try {
            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            enabledServices.split(":").any {
                it.equals(serviceFqn, ignoreCase = true)
            }
        } catch (e: Exception) {
            false
        }
    }

    // ── Companion ─────────────────────────────────────────────────────────────

    companion object {
        const val ACTION_CLASSIFICATION_RESULT = "com.childfocus.CLASSIFICATION_RESULT"
        private const val REQUEST_CODE_NOTIFICATIONS = 1001
    }
}

// ─── Root composable: bottom-nav shell ───────────────────────────────────────

@Composable
private fun ChildFocusApp(isWaiting: Boolean, onTurnOn: () -> Unit) {
    val navController = rememberNavController()

    Scaffold(
        containerColor = Color(0xFF0D1B2A),
        bottomBar      = { ChildFocusBottomBar(navController) }
    ) { innerPadding ->
        NavHost(
            navController    = navController,
            startDestination = Screen.Home.route,
            modifier         = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Home.route) {
                LandingScreen(
                    isWaiting = isWaiting,
                    onTurnOn  = onTurnOn
                )
            }
            composable(Screen.Safety.route) {
                // Safety tab shows the same SafetyModeScreen used for the
                // full-screen takeover, but inside the nav shell.
                // Parents can navigate here to review the current status.
                LandingScreen(
                    isWaiting = isWaiting,
                    onTurnOn  = onTurnOn
                )
            }
            composable(Screen.WebBlocker.route) {
                WebBlockerScreen()
            }
        }
    }
}

// ─── Bottom navigation bar ────────────────────────────────────────────────────

@Composable
private fun ChildFocusBottomBar(navController: NavHostController) {
    val backStack    by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route

    NavigationBar(
        containerColor = NavyMid,
        tonalElevation = 0.dp
    ) {
        NAV_ITEMS.forEach { screen ->
            val selected = currentRoute == screen.route
            NavigationBarItem(
                selected = selected,
                onClick  = {
                    if (!selected) {
                        navController.navigate(screen.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState    = true
                        }
                    }
                },
                icon  = { Icon(screen.icon, contentDescription = screen.label) },
                label = { Text(screen.label) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor   = Teal,
                    selectedTextColor   = Teal,
                    indicatorColor      = Teal.copy(alpha = .15f),
                    unselectedIconColor = Muted,
                    unselectedTextColor = Muted
                )
            )
        }
    }
}