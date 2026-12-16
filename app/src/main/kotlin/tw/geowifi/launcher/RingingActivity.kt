package tw.geowifi.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import tw.geowifi.launcher.monitor.AlarmRinger
import tw.geowifi.launcher.ui.theme.ContextLaunchTheme

class RingingActivity : ComponentActivity() {
    private val stopped = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        val ruleName = intent.getStringExtra(extraRuleName).orEmpty()
        setContent {
            ContextLaunchTheme {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.ring_screen_title, ruleName), style = MaterialTheme.typography.headlineMedium)
                    Text(stringResource(R.string.ring_screen_body))
                    Button(onClick = {
                        AlarmRinger.stop(this@RingingActivity)
                        finish()
                    }) {
                        Text(stringResource(R.string.ring_stop))
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(AlarmRinger.actionStop)
        ContextCompat.registerReceiver(this, stopped, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        AlarmRinger.onStopped = { finish() }
    }

    override fun onStop() {
        AlarmRinger.onStopped = null
        try {
            unregisterReceiver(stopped)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
        super.onStop()
    }

    companion object {
        const val extraRuleName = "ruleName"
    }
}
