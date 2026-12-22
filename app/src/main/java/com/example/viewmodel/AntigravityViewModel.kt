package com.example.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.data.cloud.CloudCopilotPrompt
import com.example.data.cloud.CloudServerProfile
import com.example.data.cloud.CloudSyncRepository
import com.example.data.cloud.firestoreSessionEpoch
import com.example.data.local.AntigravityDao
import com.example.data.local.ServerProfileEntity
import com.example.data.remote.AiStudioPinnedWebViewManager
import com.example.data.remote.BridgeConnectionState
import com.example.data.remote.BridgeTelemetry
import com.example.data.remote.RetainedWebViewManager
import com.example.data.remote.T3CodePinnedWebViewManager
import com.example.security.TokenCryptoHelper
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

sealed interface CloudUiState<out T> {
    data object Loading : CloudUiState<Nothing>
    data class Success<T>(val data: T) : CloudUiState<T>
    data class Error(val message: String) : CloudUiState<Nothing>
}

/**
 * Lean, high-performance ViewModel managing saved remote host profiles, WebView bridge state,
 * and zero-overhead local persistence without background polling storms.
 */
class AntigravityViewModel(
    private val dao: AntigravityDao
) : ViewModel() {

    private val idCounter = AtomicLong(0L)
    private fun nextUniqueId(prefix: String): String {
        return "${prefix}_${System.currentTimeMillis()}_${idCounter.incrementAndGet()}"
    }

    val serverProfiles: StateFlow<List<ServerProfileEntity>> = dao.observeServerProfiles()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _bridgeTelemetry = MutableStateFlow(BridgeTelemetry())
    val bridgeTelemetry: StateFlow<BridgeTelemetry> = _bridgeTelemetry.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    init {
        viewModelScope.launch {
            val profiles = dao.getAllServerProfilesOnce()
            val active = profiles.firstOrNull { it.isSelected } ?: profiles.firstOrNull()
            if (active != null && RetainedWebViewManager.isSafeHttpUrl(active.endpointUrl)) {
                _bridgeTelemetry.value = _bridgeTelemetry.value.copy(
                    state = BridgeConnectionState.CONNECTED_HTTP_BRIDGE,
                    activeEndpoint = active.endpointUrl.trim(),
                    latencyMs = active.lastLatencyMs
                )
            }
        }
    }

    fun selectServerProfile(profile: ServerProfileEntity) {
        viewModelScope.launch {
            val cleanUrl = profile.endpointUrl.trim()
            if (!RetainedWebViewManager.isSafeHttpUrl(cleanUrl)) {
                _statusBanner.value = "Blocked unsafe URL scheme. Only https:// or http:// hosts are allowed."
                return@launch
            }
            dao.selectServerProfile(profile.id)
            _bridgeTelemetry.value = _bridgeTelemetry.value.copy(
                state = BridgeConnectionState.CONNECTED_HTTP_BRIDGE,
                activeEndpoint = cleanUrl,
                latencyMs = profile.lastLatencyMs,
                lastBridgeEvent = "Connected to ${profile.name}"
            )
            _statusBanner.value = "Switched to ${profile.name}"
        }
    }

    fun addOrUpdateServerProfile(
        existingId: String?,
        name: String,
        endpointUrl: String,
        connectionMode: String,
        authToken: String,
        keepAlivePinned: Boolean
    ) {
        viewModelScope.launch {
            val rawUrl = endpointUrl.trim()
            val cleanUrl = RetainedWebViewManager.stripSensitiveUrlCredentials(rawUrl).take(300)
            if (!RetainedWebViewManager.isSafeHttpUrl(cleanUrl)) {
                _statusBanner.value = "Only safe https:// or http:// URLs are allowed."
                return@launch
            }
            val validMode = if (connectionMode in listOf("HYBRID_BRIDGE", "DIRECT_TUNNEL", "PAIRING_TOKEN")) {
                connectionMode
            } else {
                "HYBRID_BRIDGE"
            }
            val cleanName = name.trim().take(80).ifBlank { "Antigravity Remote" }
            val entityId = existingId ?: nextUniqueId("srv")
            val trimmedToken = authToken.trim().take(512)
            val encryptedToken = if (trimmedToken.isNotEmpty()) {
                TokenCryptoHelper.encrypt(trimmedToken)
            } else {
                ""
            }
            val entity = ServerProfileEntity(
                id = entityId,
                name = cleanName,
                endpointUrl = cleanUrl,
                connectionMode = validMode,
                authToken = encryptedToken,
                keepAlivePinned = keepAlivePinned,
                lastLatencyMs = 0,
                isSelected = true
            )
            dao.upsertAndSelectServerProfile(entity)
            _bridgeTelemetry.value = _bridgeTelemetry.value.copy(
                state = BridgeConnectionState.CONNECTED_HTTP_BRIDGE,
                activeEndpoint = cleanUrl,
                lastBridgeEvent = "Saved $cleanName"
            )
            _statusBanner.value = "Connected to $cleanName"
        }
    }

    fun deleteServerProfile(profileId: String) {
        viewModelScope.launch {
            val existing = dao.getAllServerProfilesOnce().firstOrNull { it.id == profileId }
            dao.deleteServerProfile(profileId)
            val remaining = dao.getAllServerProfilesOnce()
            if (existing?.isSelected == true) {
                val next = remaining.firstOrNull()
                if (next != null) {
                    dao.selectServerProfile(next.id)
                    _bridgeTelemetry.value = _bridgeTelemetry.value.copy(
                        state = BridgeConnectionState.CONNECTED_HTTP_BRIDGE,
                        activeEndpoint = next.endpointUrl.trim(),
                        latencyMs = next.lastLatencyMs,
                        lastBridgeEvent = "Removed ${existing.name}; switched to ${next.name}"
                    )
                } else {
                    _bridgeTelemetry.value = BridgeTelemetry(
                        domLagBoosterEnabled = _bridgeTelemetry.value.domLagBoosterEnabled,
                        autoReconnectEnabled = _bridgeTelemetry.value.autoReconnectEnabled
                    )
                }
            }
            _statusBanner.value = if (existing != null) {
                "Removed saved host '${existing.name}'"
            } else {
                "Removed saved host"
            }
        }
    }

    fun toggleDomLagBooster(enabled: Boolean) {
        _bridgeTelemetry.value = _bridgeTelemetry.value.copy(
            domLagBoosterEnabled = enabled,
            lastBridgeEvent = if (enabled) "DOM Lag Booster ON (Remote + AI Studio)" else "DOM Lag Booster OFF"
        )
        if (enabled) {
            RetainedWebViewManager.injectDomLagOptimizer()
        } else {
            RetainedWebViewManager.removeDomLagOptimizer()
        }
        AiStudioPinnedWebViewManager.applyLagBooster(enabled)
        T3CodePinnedWebViewManager.applyLagBooster(enabled)
    }

    fun setAutoReconnectEnabled(enabled: Boolean) {
        _bridgeTelemetry.value = _bridgeTelemetry.value.copy(autoReconnectEnabled = enabled)
    }

    fun insertPromptIntoRemoteWebView(promptText: String) {
        val clean = promptText.trim()
        if (clean.isEmpty()) return
        RetainedWebViewManager.injectPromptIntoWebView(clean)
        _statusBanner.value = "Inserted prompt into Remote (and copied to clipboard)"
    }

    fun clearAllLocalWorkspaceData() {
        viewModelScope.launch {
            dao.clearAllServerProfiles()
            _bridgeTelemetry.value = BridgeTelemetry(
                domLagBoosterEnabled = _bridgeTelemetry.value.domLagBoosterEnabled,
                autoReconnectEnabled = _bridgeTelemetry.value.autoReconnectEnabled
            )
            _statusBanner.value = "Cleared all local saved hosts and browsing cache"
        }
    }

    fun recordWebViewBridgeEvent(message: String) {
        _bridgeTelemetry.value = _bridgeTelemetry.value.copy(lastBridgeEvent = message)
        _statusBanner.value = message
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    companion object {
        fun provideFactory(dao: AntigravityDao): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AntigravityViewModel(dao)
            }
        }
    }
}

/**
 * Auth-gated ViewModel instantiated ONLY when `currentUser != null` and keyed by `currentUserId`.
 * Re-subscribes cleanly whenever [firestoreSessionEpoch] increments after cache termination so
 * signing out and back in never attaches to a terminated Firestore client.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthenticatedCloudSyncViewModel(
    private val cloudRepo: CloudSyncRepository,
    private val dao: AntigravityDao,
    private val currentUserId: String
) : ViewModel() {

    val cloudProfilesState: StateFlow<CloudUiState<List<CloudServerProfile>>> =
        firestoreSessionEpoch
            .flatMapLatest {
                cloudRepo.observeCloudServerProfiles(currentUserId)
                    .map<List<CloudServerProfile>, CloudUiState<List<CloudServerProfile>>> {
                        CloudUiState.Success(it)
                    }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val rootError = firestoreError ?: error
                        emit(CloudUiState.Error(rootError.message ?: "Failed to observe cloud profiles"))
                    }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = CloudUiState.Loading
            )

    val cloudPromptsState: StateFlow<CloudUiState<List<CloudCopilotPrompt>>> =
        firestoreSessionEpoch
            .flatMapLatest {
                cloudRepo.observeCloudCopilotPrompts(currentUserId)
                    .map<List<CloudCopilotPrompt>, CloudUiState<List<CloudCopilotPrompt>>> {
                        CloudUiState.Success(it)
                    }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val rootError = firestoreError ?: error
                        emit(CloudUiState.Error(rootError.message ?: "Failed to observe saved prompts"))
                    }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = CloudUiState.Loading
            )

    private val _syncMessage = MutableStateFlow<String?>(null)
    val syncMessage: StateFlow<String?> = _syncMessage.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    fun syncAllLocalDataToCloud() {
        if (_isSyncing.value) return
        _isSyncing.value = true
        _syncMessage.value = null

        viewModelScope.launch {
            try {
                val localProfiles = dao.getAllServerProfilesOnce()
                if (localProfiles.isEmpty()) {
                    _syncMessage.value =
                        "No local remote hosts yet — scan a QR code or paste a Remote URL first, then tap Backup."
                    return@launch
                }

                var successCount = 0
                val failures = mutableListOf<String>()
                for (profile in localProfiles) {
                    val res = cloudRepo.syncServerProfileToCloud(
                        profileId = profile.id,
                        name = profile.name,
                        endpointUrl = profile.endpointUrl,
                        connectionMode = profile.connectionMode,
                        keepAlivePinned = profile.keepAlivePinned,
                        lastLatencyMs = profile.lastLatencyMs
                    )
                    if (res.isSuccess) {
                        successCount += 1
                    } else {
                        val detail = res.exceptionOrNull()?.localizedMessage ?: "Sync error"
                        failures += "${profile.name}: $detail"
                    }
                }

                _syncMessage.value = when {
                    failures.isEmpty() ->
                        "Backed up $successCount host(s) securely to Cloud Sync (workstation tokens kept local)"
                    successCount == 0 ->
                        "Failed to sync ${failures.size} host(s): ${failures.take(2).joinToString("; ")}"
                    else ->
                        "Synced $successCount/${localProfiles.size} host(s); ${failures.size} failed (${failures.first()})"
                }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    fun restoreCloudProfilesToLocal(cloudProfiles: List<CloudServerProfile>) {
        viewModelScope.launch {
            val entities = cloudProfiles.mapIndexedNotNull { index, cp ->
                val cleanUrl = RetainedWebViewManager.stripSensitiveUrlCredentials(cp.endpointUrl).take(300)
                if (!RetainedWebViewManager.isSafeHttpUrl(cleanUrl)) return@mapIndexedNotNull null
                val validMode = if (cp.connectionMode in listOf("HYBRID_BRIDGE", "DIRECT_TUNNEL", "PAIRING_TOKEN")) {
                    cp.connectionMode
                } else {
                    "HYBRID_BRIDGE"
                }
                ServerProfileEntity(
                    id = cp.id.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120).ifBlank { "cloud_$index" },
                    name = cp.name.trim().take(80).ifBlank { "Antigravity Remote" },
                    endpointUrl = cleanUrl,
                    connectionMode = validMode,
                    authToken = "",
                    keepAlivePinned = cp.keepAlivePinned,
                    lastLatencyMs = cp.lastLatencyMs.coerceIn(0L, 60_000L).toInt(),
                    isSelected = index == 0
                )
            }
            if (entities.isNotEmpty()) {
                dao.restoreCloudProfiles(entities)
                _syncMessage.value = "Restored ${entities.size} cloud host(s) to this device"
            }
        }
    }

    fun deleteCloudServerProfile(profileId: String) {
        viewModelScope.launch {
            val res = cloudRepo.deleteCloudServerProfile(profileId)
            _syncMessage.value = res.fold(
                onSuccess = { "Deleted host from Cloud Sync" },
                onFailure = { "Failed to delete cloud host: ${it.localizedMessage ?: "unknown error"}" }
            )
        }
    }

    fun bookmarkPromptToCloud(
        title: String,
        promptText: String,
        rolePersona: String,
        preferredModel: String = "default"
    ) {
        viewModelScope.launch {
            val promptId = "prompt_${UUID.randomUUID().toString().replace("-", "")}"
            val res = cloudRepo.saveCopilotPromptToCloud(
                promptId = promptId,
                title = title,
                promptText = promptText,
                rolePersona = rolePersona,
                preferredModel = preferredModel.trim().ifBlank { "default" }
            )
            _syncMessage.value = res.fold(
                onSuccess = { "Saved prompt '$title' to Cloud Sync" },
                onFailure = { "Cloud save error: ${it.localizedMessage}" }
            )
        }
    }

    fun deleteCloudPrompt(promptId: String) {
        viewModelScope.launch {
            val res = cloudRepo.deleteCloudCopilotPrompt(promptId)
            _syncMessage.value = res.fold(
                onSuccess = { "Deleted prompt from Cloud Sync" },
                onFailure = { "Failed to delete cloud prompt: ${it.localizedMessage ?: "unknown error"}" }
            )
        }
    }

    companion object {
        fun provideFactory(
            cloudRepo: CloudSyncRepository,
            dao: AntigravityDao,
            currentUserId: String
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AuthenticatedCloudSyncViewModel(cloudRepo, dao, currentUserId)
            }
        }
    }
}
