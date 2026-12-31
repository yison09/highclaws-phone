package com.highclaws.phone

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.highclaws.phone.ui.HcTheme
import com.highclaws.phone.ui.HomeScreen
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        // Apply the in-app language (Android 12 and below; on 13+ the platform
        // per-app locale is also set via LocaleManager, see AppLocale).
        Prefs.init(newBase)
        super.attachBaseContext(AppLocale.localize(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val light = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = light, navigationBarStyle = light)
        super.onCreate(savedInstanceState)
        NodeController.init(applicationContext)
        setContent {
            HcTheme {
                HomeScreen()
            }
        }
        // Keep the screen on while the tunnel is connected and the user asked for it.
        // Same idea as OpenMinis: FLAG_KEEP_SCREEN_ON on the activity window, tied to
        // connection state (no system setting, no wake lock).
        lifecycleScope.launch {
            NodeController.state
                .map { it.conn == ConnState.CONNECTED && it.keepScreenOn }
                .distinctUntilChanged()
                .collect { want -> applyKeepScreenOn(want) }
        }
    }

    private fun applyKeepScreenOn(want: Boolean) {
        val on = (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (on == want) return
        if (want) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}
