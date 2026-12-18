package com.breeze.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember

class MainActivity : ComponentActivity() {

    private lateinit var nearbyManager: BreezeNearbyManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nearbyManager = BreezeNearbyManager(this)

        setContent {
            val uiState by nearbyManager.uiState.collectAsState()

            val requiredPermissions = remember {
                buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Manifest.permission.BLUETOOTH_SCAN)
                        add(Manifest.permission.BLUETOOTH_ADVERTISE)
                        add(Manifest.permission.BLUETOOTH_CONNECT)
                    } else {
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { results ->
                if (results.values.all { it }) nearbyManager.startRadar()
            }

            val filePickerLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.GetContent()
            ) { uri ->
                val connectedPeer = uiState.peers.firstOrNull { it.isConnected }
                if (uri != null && connectedPeer != null) {
                    nearbyManager.sendFile(connectedPeer.endpointId, uri)
                }
            }

            BreezeRadarScreen(
                uiState = uiState,
                onToggleRadar = {
                    if (uiState.isScanning) nearbyManager.stopRadar()
                    else permissionLauncher.launch(requiredPermissions)
                },
                onPeerClick = { peer ->
                    if (!peer.isConnected) nearbyManager.connectToPeer(peer)
                    else filePickerLauncher.launch("*/*")
                },
                onPickFile = { filePickerLauncher.launch("*/*") },
                onAcceptAuth = { nearbyManager.acceptAuth(it) },
                onRejectAuth = { nearbyManager.rejectAuth(it) }
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        nearbyManager.release()
    }
}
