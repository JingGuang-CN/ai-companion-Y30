package com.y30.app.ui.phone

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

/**
 * 打电话界面（全屏覆盖，通话期间隐藏底部导航）。
 *
 * 按用户要求**极简**：只显示通话时长与当前状态（聆听 / 思考 / 说话 / 出错），
 * 不逐句显示用户说了什么、AI 说了什么。但通话内容仍然如实落库，
 * 挂断后回到聊天页可以看到这段对话，挂断时也会把内容概括进向量记忆。
 */
@Composable
fun PhoneScreen(onHangup: () -> Unit) {
    val context = LocalContext.current
    val engine = remember { PhoneEngine(context) }

    val phase by engine.phase.collectAsState()
    val seconds by engine.seconds.collectAsState()
    val status by engine.statusText.collectAsState()
    val speakerOn by engine.speakerOn.collectAsState()
    val muted by engine.muted.collectAsState()

    // 麦克风权限：被拒时通话开不了麦，这里主动要一次；拿到后立刻开麦
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) engine.resumeListening()
    }
    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    DisposableEffect(Unit) {
        engine.start()
        onDispose { engine.hangup("通话界面销毁") }
    }

    val scheme = MaterialTheme.colorScheme
    Surface(modifier = Modifier.fillMaxSize(), color = scheme.surface) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("通话中", style = MaterialTheme.typography.headlineSmall)
            Text(
                "与你的伙伴实时语音对话",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )

            Spacer(Modifier.height(48.dp))

            // 通话时长：大字 mm:ss + 一行"几分几秒"（用户明确要求显示分钟数）
            Text(
                formatDuration(seconds),
                style = MaterialTheme.typography.displayLarge,
                color = scheme.primary
            )
            Text(
                "${seconds / 60} 分 ${seconds % 60} 秒",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )

            Spacer(Modifier.height(28.dp))

            Text(
                status,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.weight(1f))

            Text(
                "通话内容不会显示在这里；挂断后可在聊天记录里回看，内容也会记入记忆。\n" +
                    "「打断门槛」「是否允许打断」「默认免提」可在 设置 → 参数调整 → 打电话 里改。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(28.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CallToggle(
                    on = muted,
                    onIcon = Icons.Rounded.MicOff,
                    offIcon = Icons.Rounded.Mic,
                    label = if (muted) "已静音" else "静音",
                    onClick = { engine.toggleMute() }
                )
                CallToggle(
                    on = speakerOn,
                    onIcon = Icons.Rounded.VolumeUp,
                    offIcon = Icons.Rounded.VolumeOff,
                    label = if (speakerOn) "免提中" else "免提",
                    onClick = { engine.toggleSpeaker() }
                )
            }

            Spacer(Modifier.height(20.dp))

            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Button(
                    onClick = {
                        engine.hangup("用户按挂断")
                        onHangup()
                    },
                    shape = RoundedCornerShape(28.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = scheme.error,
                        contentColor = scheme.onError
                    ),
                    modifier = Modifier.height(56.dp)
                ) {
                    Icon(Icons.Rounded.CallEnd, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("挂断", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun CallToggle(
    on: Boolean,
    onIcon: androidx.compose.ui.graphics.vector.ImageVector,
    offIcon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = onClick) {
            Icon(
                if (on) onIcon else offIcon,
                contentDescription = label,
                tint = if (on) scheme.primary else scheme.onSurfaceVariant
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (on) scheme.primary else scheme.onSurfaceVariant
        )
    }
}

private fun formatDuration(sec: Int): String {
    val m = sec / 60
    val s = sec % 60
    return "%02d:%02d".format(m, s)
}