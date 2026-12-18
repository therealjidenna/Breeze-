package com.breeze.app

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun BreezeRadarScreen(
    uiState: BreezeUiState,
    onToggleRadar: () -> Unit,
    onPeerClick: (NearbyPeer) -> Unit,
    onPickFile: () -> Unit,
    onAcceptAuth: (String) -> Unit,
    onRejectAuth: (String) -> Unit
) {
    val bgBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF0A192F), Color(0xFF112240), Color(0xFF0A192F))
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgBrush)
            .padding(24.dp)
    ) {
        // Header
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Breeze",
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF64FFDA)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = uiState.transfer.statusMessage,
                fontSize = 14.sp,
                color = Color(0xFF8892B0)
            )
        }

        // Pulsing Radar + Nearby Peer Bubbles
        Box(
            modifier = Modifier
                .size(340.dp)
                .align(Alignment.Center),
            contentAlignment = Alignment.Center
        ) {
            RadarPulseAnimation(isActive = uiState.isScanning)

            // Center "You" icon with transfer progress ring
            Box(contentAlignment = Alignment.Center) {
                if (uiState.transfer.progress > 0f && uiState.transfer.progress < 1f) {
                    CircularProgressIndicator(
                        progress = { uiState.transfer.progress },
                        modifier = Modifier.size(92.dp),
                        color = Color(0xFF64FFDA),
                        strokeWidth = 4.dp
                    )
                }
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1D3557))
                        .clickable { onToggleRadar() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Air,
                        contentDescription = "Toggle Radar",
                        tint = if (uiState.isScanning) Color(0xFF64FFDA) else Color(0xFF8892B0),
                        modifier = Modifier.size(36.dp)
                    )
                }
            }

            // Orbiting discovered devices
            uiState.peers.forEachIndexed { index, peer ->
                val angleRad = Math.toRadians((index * (360.0 / uiState.peers.size.coerceAtLeast(1))) - 90.0)
                val radius = 120.dp
                val offsetX = (radius.value * cos(angleRad)).dp
                val offsetY = (radius.value * sin(angleRad)).dp

                PeerBubble(
                    peer = peer,
                    modifier = Modifier.offset(x = offsetX, y = offsetY),
                    onClick = { onPeerClick(peer) }
                )
            }
        }

        // Bottom Controls
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onToggleRadar,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (uiState.isScanning) "Stop Radar" else "Start Radar", color = Color(0xFF64FFDA))
            }
            Button(
                onClick = onPickFile,
                enabled = uiState.peers.any { it.isConnected },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF64FFDA)),
                modifier = Modifier.weight(1f)
            ) {
                Text("Send File", color = Color(0xFF0A192F), fontWeight = FontWeight.SemiBold)
            }
        }

        // 4-Digit Verification Dialog
        uiState.pendingAuth?.let { auth ->
            AlertDialog(
                onDismissRequest = { onRejectAuth(auth.endpointId) },
                title = { Text("Connect to ${auth.peerName}?") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Confirm this code matches the other device:")
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = auth.authDigits,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = { onAcceptAuth(auth.endpointId) }) { Text("Accept") }
                },
                dismissButton = {
                    TextButton(onClick = { onRejectAuth(auth.endpointId) }) { Text("Decline") }
                }
            )
        }
    }
}

@Composable
private fun RadarPulseAnimation(isActive: Boolean) {
    val infiniteTransition = rememberInfiniteTransition(label = "radar")
    val pulse1 by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
        label = "pulse1"
    )
    val pulse2 by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2400, delayMillis = 1200, easing = LinearEasing)),
        label = "pulse2"
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        if (!isActive) return@Canvas
        val maxRadius = size.minDimension / 2f
        listOf(pulse1, pulse2).forEach { progress ->
            drawCircle(
                color = Color(0xFF64FFDA).copy(alpha = (1f - progress) * 0.45f),
                radius = maxRadius * progress,
                style = Stroke(width = 3.dp.toPx())
            )
        }
    }
}

@Composable
private fun PeerBubble(
    peer: NearbyPeer,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier.clickable { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(if (peer.isConnected) Color(0xFF64FFDA) else Color(0xFF233554)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Smartphone,
                contentDescription = peer.name,
                tint = if (peer.isConnected) Color(0xFF0A192F) else Color.White
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = peer.name,
            fontSize = 12.sp,
            color = Color.White,
            maxLines = 1
        )
    }
}
