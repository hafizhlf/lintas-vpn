package app.lintas.warp

import android.content.Context
import app.lintas.update.UpdateNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class WarpStatus {
    UNREGISTERED,
    REGISTERING,
    REGISTERED,
    ENROLLING,
    READY,
    ERROR,
}

data class WarpState(
    val status: WarpStatus = WarpStatus.UNREGISTERED,
    val identity: WarpIdentity? = null,
    val error: String? = null,
)

data class WarpPlusState(
    val busy: Boolean = false,
    val error: String? = null,
    val success: Boolean = false,
)

data class WarpCheckState(
    val checking: Boolean = false,
    val error: String? = null,
    val checkedAt: Long? = null,
)

object WarpController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(WarpState())
    val state: StateFlow<WarpState> = _state.asStateFlow()
    private val _warpPlus = MutableStateFlow(WarpPlusState())
    val warpPlus: StateFlow<WarpPlusState> = _warpPlus.asStateFlow()
    private val _check = MutableStateFlow(WarpCheckState())
    val check: StateFlow<WarpCheckState> = _check.asStateFlow()

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { WarpIdentityStore.clearLegacyMasque(appContext) }
            MasqueCredentialFiles.cleanupLegacy(appContext)
            val identity = runCatching { WarpIdentityStore.load(appContext) }.getOrNull()
            _state.value = stateFor(identity)
            if (identity != null) checkStatus(appContext)
        }
    }

    fun refresh(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            val identity = runCatching { WarpIdentityStore.load(appContext) }.getOrNull()
            _state.value = stateFor(identity)
        }
    }

    private fun stateFor(identity: WarpIdentity?): WarpState = if (identity == null) {
        WarpState()
    } else {
        WarpState(
            status = if (identity.hasMasqueTransport) WarpStatus.READY else WarpStatus.REGISTERED,
            identity = identity,
        )
    }

    private fun currentState(context: Context): WarpState =
        stateFor(runCatching { WarpIdentityStore.load(context) }.getOrNull())

    /**
     * API calls must leave through the underlying (non-VPN) network. The
     * service keeps the same pointer fresh while a tunnel is up; setting it
     * here covers registration and account actions before the service starts.
     */
    private fun prepareNetwork(context: Context) {
        WarpApiClient.network = runCatching { UpdateNetwork.underlying(context) }.getOrNull()
    }

    fun register(context: Context) {
        if (_state.value.status == WarpStatus.REGISTERING || _state.value.status == WarpStatus.ENROLLING) return
        val appContext = context.applicationContext
        _state.update { it.copy(status = WarpStatus.REGISTERING, error = null) }
        scope.launch {
            prepareNetwork(appContext)
            runCatching { WarpApiClient.register() }
                .onSuccess { base ->
                    val saved = runCatching { WarpIdentityStore.save(appContext, base) }
                    val storedBase = saved.getOrNull()
                    if (storedBase == null) {
                        _state.value = WarpState(
                            WarpStatus.ERROR,
                            base,
                            "Gagal menyimpan identitas: ${saved.exceptionOrNull()?.message}",
                        )
                        return@onSuccess
                    }
                    _state.value = WarpState(WarpStatus.ENROLLING, storedBase)
                    runCatching { WarpApiClient.enrollMasque(storedBase) }
                        .onSuccess { combined ->
                            val merged = runCatching {
                                WarpIdentityStore.update(appContext) { latest ->
                                    WarpIdentityMerge.masqueEnrolled(latest, storedBase, combined)
                                }
                            }
                            val stored = merged.getOrNull()
                            when {
                                merged.isFailure -> _state.value = WarpState(
                                    WarpStatus.READY,
                                    storedBase,
                                    "Gagal menyimpan kredensial: ${merged.exceptionOrNull()?.message}",
                                )

                                stored == null -> _state.value = currentState(appContext)

                                else -> _state.value = WarpState(WarpStatus.READY, stored)
                            }
                        }
                        .onFailure { error ->
                            _state.value = WarpState(
                                WarpStatus.REGISTERED,
                                storedBase,
                                "WireGuard siap. MASQUE belum siap: ${error.message}",
                            )
                        }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            status = WarpStatus.ERROR,
                            error = error.message ?: "Registrasi WARP gagal",
                        )
                    }
                }
        }
    }

    fun enroll(context: Context) {
        val identity = _state.value.identity ?: return
        if (_state.value.status == WarpStatus.REGISTERING || _state.value.status == WarpStatus.ENROLLING) return
        val appContext = context.applicationContext
        _state.update { it.copy(status = WarpStatus.ENROLLING, error = null) }
        scope.launch {
            prepareNetwork(appContext)
            runCatching { WarpApiClient.enrollMasque(identity) }
                .onSuccess { updated ->
                    val merged = runCatching {
                        WarpIdentityStore.update(appContext) { latest ->
                            WarpIdentityMerge.masqueEnrolled(latest, identity, updated)
                        }
                    }
                    val stored = merged.getOrNull()
                    when {
                        merged.isFailure -> _state.value = WarpState(
                            WarpStatus.ERROR,
                            identity,
                            "Gagal menyimpan kredensial: ${merged.exceptionOrNull()?.message}",
                        )

                        stored == null -> _state.value = currentState(appContext)
                        else -> _state.value = WarpState(WarpStatus.READY, stored)
                    }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(
                            status = WarpStatus.ERROR,
                            error = error.message ?: "Enrollment MASQUE gagal",
                        )
                    }
                }
        }
    }

    fun activateWarpPlus(context: Context, licenseKey: String) {
        if (_warpPlus.value.busy) return
        val identity = _state.value.identity ?: return
        val appContext = context.applicationContext
        _warpPlus.value = WarpPlusState(busy = true)
        scope.launch {
            prepareNetwork(appContext)
            runCatching { WarpApiClient.applyLicense(identity, licenseKey) }
                .onSuccess { updated ->
                    val merged = runCatching {
                        WarpIdentityStore.update(appContext) { latest ->
                            WarpIdentityMerge.licenseActivated(latest, updated)
                        }
                    }
                    val stored = merged.getOrNull()
                    when {
                        merged.isFailure -> _warpPlus.value = WarpPlusState(
                            error = "Gagal menyimpan lisensi: ${merged.exceptionOrNull()?.message}",
                        )

                        stored == null -> {
                            _state.value = currentState(appContext)
                            _warpPlus.value = WarpPlusState(error = "Identitas WARP berubah. Coba lagi.")
                        }

                        else -> {
                            _state.value = stateFor(stored)
                            _warpPlus.value = WarpPlusState(success = true)
                        }
                    }
                }
                .onFailure { error ->
                    _warpPlus.value = WarpPlusState(
                        error = error.message ?: "Aktivasi WARP+ gagal",
                    )
                }
        }
    }

    fun clearWarpPlusFeedback() {
        _warpPlus.value = WarpPlusState()
    }

    fun checkStatus(context: Context) {
        val identity = _state.value.identity ?: return
        if (_check.value.checking) return
        val appContext = context.applicationContext
        _check.value = WarpCheckState(checking = true)
        scope.launch {
            prepareNetwork(appContext)
            runCatching { WarpApiClient.fetchAccount(identity) }
                .onSuccess { updated ->
                    val merged = runCatching {
                        WarpIdentityStore.update(appContext) { latest ->
                            WarpIdentityMerge.accountStatus(
                                latest,
                                identity.deviceId,
                                identity.revision,
                                updated,
                            )
                        }
                    }
                    val stored = merged.getOrNull()
                    when {
                        merged.isFailure -> _check.value = WarpCheckState(
                            error = "Gagal menyimpan status: ${merged.exceptionOrNull()?.message}",
                        )

                        stored == null -> {
                            // The identity changed while the request was in
                            // flight (or was reset): never overwrite newer
                            // credentials with this stale account snapshot.
                            val latest = runCatching { WarpIdentityStore.load(appContext) }.getOrNull()
                            _state.value = stateFor(latest)
                            _check.value = if (latest?.deviceId == identity.deviceId) {
                                WarpCheckState(checkedAt = System.currentTimeMillis())
                            } else {
                                WarpCheckState()
                            }
                        }

                        else -> {
                            _state.value = stateFor(stored)
                            _check.value = WarpCheckState(checkedAt = System.currentTimeMillis())
                        }
                    }
                }
                .onFailure { error ->
                    if (_state.value.identity?.deviceId != identity.deviceId) return@onFailure
                    _check.value = WarpCheckState(
                        error = error.message ?: "Gagal memeriksa status WARP+",
                    )
                }
        }
    }

    fun reset(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { WarpIdentityStore.clear(appContext) }
            MasqueCredentialFiles.cleanupLegacy(appContext)
            _check.value = WarpCheckState()
            _state.value = WarpState()
        }
    }
}
