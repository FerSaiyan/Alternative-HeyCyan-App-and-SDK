package com.fersaiyan.cyanbridge.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.ui.theme.CyanBridgeMaterialTheme

/** Debug only: keeps the app in front (Android needs that for the microphone) and shows the next step in large text. */
class RadioBenchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val screen by RadioBench.screen.collectAsState()
            CyanBridgeMaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(screen.title, style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center)
                        Text(screen.detail, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                        if (screen.canContinue) {
                            Button(onClick = RadioBench::onContinue, modifier = Modifier.fillMaxWidth().height(96.dp)) {
                                Text("Ready", style = MaterialTheme.typography.headlineMedium)
                            }
                        }
                    }
                }
            }
        }
        RadioBench.log("ready")
    }
}

/** `adb shell am broadcast -n com.fersaiyan.cyanbridge/.bench.RadioBenchReceiver --es cmd state` (see [RadioBench]). */
class RadioBenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = RadioBench.handle(context, intent.extras ?: Bundle.EMPTY)
}
