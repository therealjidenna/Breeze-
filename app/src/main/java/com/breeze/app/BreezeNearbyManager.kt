package com.breeze.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

class BreezeNearbyManager(private val context: Context) {

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val serviceId = "com.breeze.app.AIRDROP_SERVICE"
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(BreezeUiState())
    val uiState: StateFlow<BreezeUiState> = _uiState.asStateFlow()

    // Tracks incoming filenames per payloadId (expects "FILE_META:<payloadId>:<fileName>" or legacy "FILE_META:<fileName>")
    private var pendingLegacyFileName: String? = null
    private val incomingFileNamesByPayloadId = mutableMapOf<Long, String>()
    private val activePayloads = mutableMapOf<Long, Payload>()

    // Throttle Compose progress updates to avoid saturating the UI thread
    private var lastReportedPercent = -1
    private var lastProgressEmitMs = 0L
    private var activeTransferCount = 0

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

        override fun onBandwidthChanged(endpointId: String, bandwidthInfo: BandwidthInfo) {
            val qualityLabel = when (bandwidthInfo.quality) {
                BandwidthInfo.Quality.HIGH -> "HIGH (Wi-Fi Direct/Aware)"
                BandwidthInfo.Quality.MEDIUM -> "MEDIUM"
                else -> "LOW (Bluetooth fallback)"
            }
            Log.d("Breeze", "Bandwidth changed for $endpointId: $qualityLabel")
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val meta = String(payload.asBytes() ?: return, StandardCharsets.UTF_8)
                    if (meta.startsWith("FILE_META:")) {
                        val rest = meta.removePrefix("FILE_META:")
                        val colonIndex = rest.indexOf(':')
                        if (colonIndex > 0) {
                            val targetPayloadId = rest.substring(0, colonIndex).toLongOrNull()
                            val fileName = rest.substring(colonIndex + 1)
                            if (targetPayloadId != null && fileName.isNotBlank()) {
                                incomingFileNamesByPayloadId[targetPayloadId] = fileName
                            }
                        } else if (rest.isNotBlank()) {
                            pendingLegacyFileName = rest
                        }
                    }
                }

                Payload.Type.FILE -> {
                    onTransferStarted()
                    activePayloads[payload.id] = payload
                    val fileName = incomingFileNamesByPayloadId[payload.id]
                        ?: pendingLegacyFileName
                        ?: "breeze_${payload.id}"
                    pendingLegacyFileName = null
                    lastReportedPercent = -1
                    lastProgressEmitMs = 0L

                    _uiState.update {
                        it.copy(
                            transfer = TransferState(
                                activeFileName = fileName,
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
            val progress = if (total > 0) {
                (transferred.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val percent = (progress * 100f).toInt()
            val nowMs = SystemClock.elapsedRealtime()

            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> {
                    val percentChanged = percent != lastReportedPercent
                    val intervalElapsed = (nowMs - lastProgressEmitMs) >= 150L
                    if (percentChanged || intervalElapsed) {
                        lastReportedPercent = percent
                        lastProgressEmitMs = nowMs
                        _uiState.update {
                            it.copy(transfer = it.transfer.copy(progress = progress))
                        }
                    }
                }

                PayloadTransferUpdate.Status.SUCCESS -> {
                    val completedPayload = activePayloads.remove(update.payloadId)
                    val resolvedName = incomingFileNamesByPayloadId.remove(update.payloadId)
                        ?: "breeze_${System.currentTimeMillis()}"

                    if (completedPayload?.type == Payload.Type.FILE) {
                        ioScope.launch {
                            saveIncomingFile(completedPayload, resolvedName)
                        }
                    }

                    lastReportedPercent = 100
                    onTransferFinished()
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
                    incomingFileNamesByPayloadId.remove(update.payloadId)
                    lastReportedPercent = -1
                    onTransferFinished()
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

        _uiState.update {
            it.copy(
                isScanning = true,
                transfer = it.transfer.copy(statusMessage = "Scanning nearby...")
            )
        }
    }

    fun stopRadar() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        activeTransferCount = 0
        incomingFileNamesByPayloadId.clear()
        activePayloads.clear()
        _uiState.update { it.copy(isScanning = false, peers = emptyList(), pendingAuth = null) }
    }

    fun connectToPeer(peer: NearbyPeer) {
        val connectionOptions = ConnectionOptions.Builder()
            .setConnectionType(ConnectionType.DISRUPTIVE)
            .build()

        client.requestConnection(
            _uiState.value.myDeviceName,
            peer.endpointId,
            connectionLifecycleCallback,
            connectionOptions
        )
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

        val filePayload = Payload.fromFile(pfd)
        incomingFileNamesByPayloadId[filePayload.id] = fileName

        // 1. Send metadata tied to filePayload.id before sending the file
        val metaPayload = Payload.fromBytes(
            "FILE_META:${filePayload.id}:$fileName".toByteArray(StandardCharsets.UTF_8)
        )
        client.sendPayload(endpointId, metaPayload)

        // 2. Send the file payload
        onTransferStarted()
        lastReportedPercent = -1
        lastProgressEmitMs = 0L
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

    fun release() {
        stopRadar()
        ioScope.cancel()
    }

    private fun onTransferStarted() {
        if (activeTransferCount == 0) {
            // Avoid radio contention between discovery/advertising and active Wi-Fi Direct transfers
            client.stopAdvertising()
            client.stopDiscovery()
        }
        activeTransferCount++
    }

    private fun onTransferFinished() {
        activeTransferCount = (activeTransferCount - 1).coerceAtLeast(0)
        if (activeTransferCount == 0 && _uiState.value.isScanning) {
            val name = _uiState.value.myDeviceName
            val advertisingOptions = AdvertisingOptions.Builder().setStrategy(strategy).build()
            val discoveryOptions = DiscoveryOptions.Builder().setStrategy(strategy).build()
            client.startAdvertising(name, serviceId, connectionLifecycleCallback, advertisingOptions)
            client.startDiscovery(serviceId, endpointDiscoveryCallback, discoveryOptions)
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
        val buffer = ByteArray(128 * 1024) // 128 KB buffer off the UI/callback thread

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Breeze")
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    srcFile.inputStream().buffered(128 * 1024).use { input ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Breeze"
                )
                dir.mkdirs()
                val dest = File(dir, fileName)
                srcFile.inputStream().buffered(128 * 1024).use { input ->
                    FileOutputStream(dest).use { out ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
            }
        } finally {
            srcFile.delete()
        }
    }
}
