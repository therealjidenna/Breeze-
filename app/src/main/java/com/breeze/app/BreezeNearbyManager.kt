package com.breeze.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

class BreezeNearbyManager(private val context: Context) {

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val serviceId = "com.breeze.app.AIRDROP_SERVICE"
    private val strategy = Strategy.P2P_POINT_TO_POINT

    private val _uiState = MutableStateFlow(BreezeUiState())
    val uiState: StateFlow<BreezeUiState> = _uiState.asStateFlow()

    // Tracks incoming file names by payloadId (sent right before the file)
    private var incomingFileName: String? = null
    private val activePayloads = mutableMapOf<Long, Payload>()

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            _uiState.update { state ->
                if (state.peers.any { it.endpointId == endpointId }) state
                else state.copy(peers = state.peers + NearbyPeer(endpointId, info.endpointName))
            }
        }

        override fun onEndpointLost(endpointId: String) {
            _uiState.update { state ->
                state.copy(peers = state.peers.filterNot { it.endpointId == endpointId })
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            // Show 4-digit verification code on both devices (AirDrop-style trust check)
            _uiState.update {
                it.copy(
                    pendingAuth = PendingAuthRequest(
                        endpointId = endpointId,
                        peerName = info.endpointName,
                        authDigits = info.authenticationDigits
                    )
                )
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            _uiState.update { state ->
                val updatedPeers = if (result.status.isSuccess) {
                    state.peers.map {
                        if (it.endpointId == endpointId) it.copy(isConnected = true) else it
                    }
                } else state.peers

                state.copy(
                    peers = updatedPeers,
                    pendingAuth = null,
                    transfer = state.transfer.copy(
                        statusMessage = if (result.status.isSuccess) "Connected" else "Connection rejected"
                    )
                )
            }
        }

        override fun onDisconnected(endpointId: String) {
            _uiState.update { state ->
                state.copy(
                    peers = state.peers.map {
                        if (it.endpointId == endpointId) it.copy(isConnected = false) else it
                    },
                    transfer = TransferState(statusMessage = "Disconnected")
                )
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val meta = String(payload.asBytes() ?: return, StandardCharsets.UTF_8)
                    if (meta.startsWith("FILE_META:")) {
                        incomingFileName = meta.removePrefix("FILE_META:")
                    }
                }
                Payload.Type.FILE -> {
                    activePayloads[payload.id] = payload
                    _uiState.update {
                        it.copy(
                            transfer = TransferState(
                                activeFileName = incomingFileName ?: "Incoming file",
                                progress = 0f,
                                isSending = false,
                                statusMessage = "Receiving..."
                            )
                        )
                    }
                }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val total = update.totalBytes
            val transferred = update.bytesTransferred
            val progress = if (total > 0) (transferred.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> {
                    _uiState.update {
                        it.copy(transfer = it.transfer.copy(progress = progress))
                    }
                }
                PayloadTransferUpdate.Status.SUCCESS -> {
                    val completedPayload = activePayloads.remove(update.payloadId)
                    if (completedPayload?.type == Payload.Type.FILE) {
                        saveIncomingFile(completedPayload, incomingFileName ?: "breeze_${System.currentTimeMillis()}")
                        incomingFileName = null
                    }
                    _uiState.update {
                        it.copy(
                            transfer = it.transfer.copy(
                                progress = 1f,
                                statusMessage = "Transfer complete!"
                            )
                        )
                    }
                }
                PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                    activePayloads.remove(update.payloadId)
                    _uiState.update {
                        it.copy(transfer = TransferState(statusMessage = "Transfer failed"))
                    }
                }
            }
        }
    }

    fun startRadar() {
        val name = _uiState.value.myDeviceName
        val advertisingOptions = AdvertisingOptions.Builder().setStrategy(strategy).build()
        val discoveryOptions = DiscoveryOptions.Builder().setStrategy(strategy).build()

        client.startAdvertising(name, serviceId, connectionLifecycleCallback, advertisingOptions)
        client.startDiscovery(serviceId, endpointDiscoveryCallback, discoveryOptions)

        _uiState.update { it.copy(isScanning = true, transfer = it.transfer.copy(statusMessage = "Scanning nearby...")) }
    }

    fun stopRadar() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        _uiState.update { it.copy(isScanning = false, peers = emptyList(), pendingAuth = null) }
    }

    fun connectToPeer(peer: NearbyPeer) {
        client.requestConnection(_uiState.value.myDeviceName, peer.endpointId, connectionLifecycleCallback)
    }

    fun acceptAuth(endpointId: String) {
        client.acceptConnection(endpointId, payloadCallback)
    }

    fun rejectAuth(endpointId: String) {
        client.rejectConnection(endpointId)
        _uiState.update { it.copy(pendingAuth = null) }
    }

    fun sendFile(endpointId: String, uri: Uri) {
        val fileName = queryFileName(uri) ?: "breeze_file"
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return

        // 1. Send metadata first so the receiver knows the filename
        val metaPayload = Payload.fromBytes("FILE_META:$fileName".toByteArray(StandardCharsets.UTF_8))
        client.sendPayload(endpointId, metaPayload)

        // 2. Send the actual file stream
        val filePayload = Payload.fromFile(pfd)
        client.sendPayload(endpointId, filePayload)

        _uiState.update {
            it.copy(
                transfer = TransferState(
                    activeFileName = fileName,
                    progress = 0f,
                    isSending = true,
                    statusMessage = "Sending $fileName..."
                )
            )
        }
    }

    private fun queryFileName(uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex != -1) return cursor.getString(nameIndex)
        }
        return null
    }

    private fun saveIncomingFile(payload: Payload, fileName: String) {
        val srcFile = payload.asFile()?.asJavaFile() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Breeze")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            context.contentResolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { input -> input.copyTo(out) }
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Breeze")
            dir.mkdirs()
            val dest = File(dir, fileName)
            srcFile.inputStream().use { input -> FileOutputStream(dest).use { out -> input.copyTo(out) } }
        }
        srcFile.delete()
    }
}
