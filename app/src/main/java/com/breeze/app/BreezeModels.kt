package com.breeze.app

data class NearbyPeer(
    val endpointId: String,
    val name: String,
    val isConnected: Boolean = false
)

data class PendingAuthRequest(
    val endpointId: String,
    val peerName: String,
    val authDigits: String // 4-digit verification code shown on both phones
)

data class TransferState(
    val activeFileName: String? = null,
    val progress: Float = 0f, // 0f..1f
    val isSending: Boolean = false,
    val statusMessage: String = "Ready to share"
)

data class BreezeUiState(
    val myDeviceName: String = android.os.Build.MODEL,
    val isScanning: Boolean = false,
    val peers: List<NearbyPeer> = emptyList(),
    val pendingAuth: PendingAuthRequest? = null,
    val transfer: TransferState = TransferState()
)
