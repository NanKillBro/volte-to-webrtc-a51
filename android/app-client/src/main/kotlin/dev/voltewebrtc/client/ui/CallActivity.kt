package dev.voltewebrtc.client.ui

import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.voltewebrtc.client.ClientApp
import dev.voltewebrtc.client.bridge.ClientCallPhase
import dev.voltewebrtc.client.bridge.ClientCallUiState
import dev.voltewebrtc.client.telecom.AudioRouteOption
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class CallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val app = ClientApp.from(this)
        handleAutoAnswer(intent)
        setContent {
            ClientTheme {
                val activeCall by app.callController.activeCall.collectAsState()
                LaunchedEffect(activeCall) {
                    if (activeCall == null) {
                        finish()
                    }
                }
                val mediaMode = activeCall?.mediaMode == true
                LaunchedEffect(mediaMode) {
                    this@CallActivity.volumeControlStream =
                        if (mediaMode) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL
                }
                val call = activeCall
                if (call != null) {
                    CallScreen(
                        call = call,
                        onAnswer = { app.callController.answerActiveCall() },
                        onHangupOrReject = { app.callController.rejectOrHangupCall() },
                        onToggleMute = { app.callController.toggleMute() },
                        onToggleRecord = { app.callController.toggleRecording() },
                        onSelectRoute = { app.callController.setAudioRoute(it) },
                        onDtmfDigit = { digit ->
                            app.callController.startDtmf(digit)
                        },
                        onDtmfRelease = { app.callController.stopDtmf() },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoAnswer(intent)
    }

    private fun handleAutoAnswer(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_ANSWER, false) == true) {
            intent.removeExtra(EXTRA_AUTO_ANSWER)
            ClientApp.from(this).callController.answerActiveCall()
        }
    }

    companion object {
        const val EXTRA_CALL_ID = "dev.voltewebrtc.extra.UI_CALL_ID"
        const val EXTRA_AUTO_ANSWER = "dev.voltewebrtc.extra.AUTO_ANSWER"
    }
}

@Composable
private fun CallScreen(
    call: ClientCallUiState,
    onAnswer: () -> Unit,
    onHangupOrReject: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleRecord: () -> Unit,
    onSelectRoute: (AudioRouteOption) -> Unit,
    onDtmfDigit: (Char) -> Unit,
    onDtmfRelease: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var showKeypad by remember { mutableStateOf(false) }
    var dtmfTrail by remember { mutableStateOf("") }
    var elapsedSec by remember { mutableLongStateOf(0L) }
    var recElapsedSec by remember { mutableLongStateOf(0L) }

    LaunchedEffect(call.connectedAtMs, call.phase) {
        val connectedAt = call.connectedAtMs
        if (connectedAt != null && call.phase == ClientCallPhase.ACTIVE) {
            while (true) {
                elapsedSec = ((System.currentTimeMillis() - connectedAt) / 1000L).coerceAtLeast(0L)
                delay(1_000L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    LaunchedEffect(call.isRecording, call.recordingStartedAtMs) {
        val recStart = call.recordingStartedAtMs
        if (call.isRecording && recStart != null) {
            while (true) {
                recElapsedSec = ((System.currentTimeMillis() - recStart) / 1000L).coerceAtLeast(0L)
                delay(1_000L)
            }
        } else {
            recElapsedSec = 0L
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Caller Header
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = call.displayName ?: call.remoteNumber ?: "Unknown Caller",
                    style = MaterialTheme.typography.headlineMedium,
                )
                if (!call.displayName.isNullOrBlank() && !call.remoteNumber.isNullOrBlank()) {
                    Text(
                        text = call.remoteNumber,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val subtitle = when (call.phase) {
                    ClientCallPhase.RINGING -> "Incoming via Galaxy A51"
                    ClientCallPhase.DIALING -> "Dialing via Galaxy A51..."
                    ClientCallPhase.CONNECTING -> "Connecting WebRTC audio..."
                    ClientCallPhase.ACTIVE -> "%02d:%02d".format(elapsedSec / 60, elapsedSec % 60)
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "ICE: ${call.iceState}${if (call.relayOnly) " (TURN-Only)" else ""}" +
                        if (call.mediaMode) " · Media audio (HQ)" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (call.isRecording) {
                    Text(
                        text = "● REC %02d:%02d".format(recElapsedSec / 60, recElapsedSec % 60),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFFD32F2F),
                    )
                }
                if (dtmfTrail.isNotEmpty()) {
                    Text(
                        text = "DTMF: $dtmfTrail",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }

            // Middle: In-Call DTMF Keypad or Controls
            if (call.phase != ClientCallPhase.RINGING) {
                if (showKeypad) {
                    DtmfKeypadGrid(
                        onDigitPress = { ch ->
                            dtmfTrail = (dtmfTrail + ch).takeLast(24)
                            scope.launch {
                                onDtmfDigit(ch)
                                delay(220L)
                                onDtmfRelease()
                            }
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        FilledTonalIconToggleButton(
                            checked = call.isMuted,
                            onCheckedChange = { onToggleMute() },
                            modifier = Modifier.size(60.dp),
                        ) {
                            Icon(if (call.isMuted) Icons.Default.MicOff else Icons.Default.Mic, contentDescription = "Mute")
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("Mute", style = MaterialTheme.typography.labelSmall)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        FilledTonalIconToggleButton(
                            checked = showKeypad,
                            onCheckedChange = { showKeypad = it },
                            modifier = Modifier.size(60.dp),
                        ) {
                            Icon(Icons.Default.Dialpad, contentDescription = "Keypad")
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("Keypad", style = MaterialTheme.typography.labelSmall)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        FilledTonalIconToggleButton(
                            checked = call.isRecording,
                            onCheckedChange = { onToggleRecord() },
                            modifier = Modifier.size(60.dp),
                        ) {
                            Icon(
                                imageVector = if (call.isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                                contentDescription = if (call.isRecording) "Stop Recording" else "Record Call",
                                tint = if (call.isRecording) Color(0xFFD32F2F) else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(if (call.isRecording) "Stop Rec" else "Record", style = MaterialTheme.typography.labelSmall)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val speakerOn = call.audioRoute == AudioRouteOption.SPEAKER
                        FilledTonalIconToggleButton(
                            checked = speakerOn,
                            onCheckedChange = {
                                onSelectRoute(if (speakerOn) AudioRouteOption.EARPIECE else AudioRouteOption.SPEAKER)
                            },
                            enabled = !call.mediaMode,
                            modifier = Modifier.size(60.dp),
                        ) {
                            Icon(Icons.Default.VolumeUp, contentDescription = "Speaker")
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(if (call.mediaMode) "Media" else "Speaker", style = MaterialTheme.typography.labelSmall)
                    }

                    if (call.bluetoothAvailable && !call.mediaMode) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            val btOn = call.audioRoute == AudioRouteOption.BLUETOOTH
                            FilledTonalIconToggleButton(
                                checked = btOn,
                                onCheckedChange = {
                                    onSelectRoute(if (btOn) AudioRouteOption.EARPIECE else AudioRouteOption.BLUETOOTH)
                                },
                                modifier = Modifier.size(60.dp),
                            ) {
                                Icon(Icons.Default.BluetoothAudio, contentDescription = "Bluetooth")
                            }
                            Spacer(Modifier.height(4.dp))
                            Text("Bluetooth", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            // Bottom Action Row
            if (call.phase == ClientCallPhase.RINGING) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    FloatingActionButton(
                        onClick = onHangupOrReject,
                        shape = CircleShape,
                        containerColor = Color(0xFFD32F2F),
                        contentColor = Color.White,
                        modifier = Modifier.size(72.dp),
                    ) {
                        Icon(Icons.Default.CallEnd, contentDescription = "Decline", modifier = Modifier.size(32.dp))
                    }
                    FloatingActionButton(
                        onClick = onAnswer,
                        shape = CircleShape,
                        containerColor = Color(0xFF2E7D32),
                        contentColor = Color.White,
                        modifier = Modifier.size(72.dp),
                    ) {
                        Icon(Icons.Default.Call, contentDescription = "Answer", modifier = Modifier.size(32.dp))
                    }
                }
            } else {
                FloatingActionButton(
                    onClick = onHangupOrReject,
                    shape = CircleShape,
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White,
                    modifier = Modifier.size(72.dp),
                ) {
                    Icon(Icons.Default.CallEnd, contentDescription = "Hang Up", modifier = Modifier.size(32.dp))
                }
            }
        }
    }
}

@Composable
fun DtmfKeypadGrid(onDigitPress: (Char) -> Unit) {
    val rows = listOf(
        listOf('1', '2', '3'),
        listOf('4', '5', '6'),
        listOf('7', '8', '9'),
        listOf('*', '0', '#'),
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        for (row in rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for (digit in row) {
                    OutlinedButton(
                        onClick = { onDigitPress(digit) },
                        shape = CircleShape,
                        modifier = Modifier.size(64.dp),
                    ) {
                        Text(digit.toString(), style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
    }
}
