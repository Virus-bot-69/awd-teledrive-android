package com.awd.teledrive.data.repository

import android.content.Context
import com.awd.teledrive.core.Config
import com.awd.teledrive.data.account.AccountStore
import com.awd.teledrive.core.utils.VersionUtils
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val accountStore: AccountStore,
    private val secureSettings: SecureSettings,
    private val settingsRepository: SettingsRepository,
    @param:ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _authState = MutableStateFlow<TdApi.AuthorizationState?>(null)
    val authState = _authState.asStateFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError = _authError.asStateFlow()
    private val tdlibParametersLock = Any()
    @Volatile private var parameterAttemptGeneration = -1L
    @Volatile private var parameterAttemptApiId = 0
    @Volatile private var parameterAttemptApiHash = ""
    @Volatile private var parameterAcceptedGeneration = -1L
    @Volatile private var qrCancellationInProgress = false
    @Volatile private var qrCancellationGeneration = -1L
    @Volatile private var logoutInProgress = false
    @Volatile private var logoutGeneration = -1L

    private fun getApiId(): Int {
        val stored = secureSettings.getInt("api_id", 0)
        if (stored != 0) return stored
        if (secureSettings.getBoolean("api_explicitly_cleared", false)) return 0
        return Config.API_ID
    }

    private fun getApiHash(): String {
        val stored = secureSettings.getString("api_hash", "")
        if (!stored.isNullOrEmpty()) return stored
        if (secureSettings.getBoolean("api_explicitly_cleared", false)) return ""
        return Config.API_HASH
    }

    /** Returns the effective pair without exposing either value in the login UI. */
    fun apiCredentials(): Pair<Int, String> = getApiId() to getApiHash()

    init {
        scope.launch {
            val generation = telegramClient.clientGeneration
            val dbDir = telegramClient.databaseDirectoryName
            telegramClient.send(TdApi.GetAuthorizationState()) { result ->
                if (telegramClient.clientGeneration == generation &&
                    telegramClient.databaseDirectoryName == dbDir &&
                    result is TdApi.AuthorizationState
                ) {
                    _authState.value = result
                    handleAuthorizationState(result)
                }
            }

            telegramClient.updates.collect { update ->
                if (update is TdApi.UpdateAuthorizationState) {
                    _authState.value = update.authorizationState
                    handleAuthorizationState(update.authorizationState)
                }
            }
        }
    }

    private fun handleAuthorizationState(state: TdApi.AuthorizationState) {
        val currentGeneration = telegramClient.clientGeneration
        if (logoutInProgress && logoutGeneration != currentGeneration) logoutInProgress = false
        if (qrCancellationInProgress && qrCancellationGeneration != currentGeneration) {
            qrCancellationInProgress = false
        }

        if (logoutInProgress && state is TdApi.AuthorizationStateReady) {
            // Ignore a stale Ready update while the server-side logout is completing.
            _authState.value = TdApi.AuthorizationStateLoggingOut()
            return
        }
        if (logoutInProgress && (
                state is TdApi.AuthorizationStateWaitTdlibParameters ||
                    state is TdApi.AuthorizationStateWaitPhoneNumber
            )) {
            logoutInProgress = false
        }
        if (qrCancellationInProgress && state !is TdApi.AuthorizationStateWaitOtherDeviceConfirmation) {
            qrCancellationInProgress = false
        }
        when (state) {
            is TdApi.AuthorizationStateReady -> {
                val generation = telegramClient.clientGeneration
                val dbDir = telegramClient.databaseDirectoryName
                telegramClient.send(TdApi.GetMe()) { result ->
                    if (result is TdApi.User &&
                        telegramClient.clientGeneration == generation &&
                        telegramClient.databaseDirectoryName == dbDir
                    ) {
                        val fullName = listOf(result.firstName, result.lastName)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                            .ifBlank { "Telegram account" }
                        accountStore.updateTelegramProfile(dbDir, fullName, result.phoneNumber)
                    }
                }
            }
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                // If we have stored credentials, we can try to auto-submit
                // But only if we are not explicitly cleared
                if (isApiConfigured() && !secureSettings.getBoolean("api_explicitly_cleared", false)) {
                    val apiId = getApiId()
                    val apiHash = getApiHash()
                    
                    // Use a private helper to avoid the redundant checks in saveApiCredentials
                    sendTdlibParameters(apiId, apiHash)
                }
            }
            is TdApi.AuthorizationStateWaitRegistration -> {
                telegramClient.send(TdApi.RegisterUser("TeleDrive", "User", false))
            }
        }
    }

    private fun sendTdlibParameters(apiId: Int, apiHash: String, forceRetry: Boolean = false) {
        val generation = telegramClient.clientGeneration
        val shouldSubmit = synchronized(tdlibParametersLock) {
            val sameAttempt = parameterAttemptGeneration == generation &&
                parameterAttemptApiId == apiId && parameterAttemptApiHash == apiHash
            if (generation != telegramClient.clientGeneration ||
                parameterAcceptedGeneration == generation ||
                (sameAttempt && !forceRetry)
            ) {
                false
            } else {
                // TDLib can report WaitTdlibParameters through both the initial query and its
                // update stream. Submit once per client/credential pair unless the user retries
                // after an explicit TDLib error.
                parameterAttemptGeneration = generation
                parameterAttemptApiId = apiId
                parameterAttemptApiHash = apiHash
                true
            }
        }
        if (!shouldSubmit) return

        val dbDir = telegramClient.databaseDirectoryName
        val parameters = TdApi.SetTdlibParameters(
            false,
            File(context.filesDir, dbDir).absolutePath,
            "",
            null,
            true,
            true,
            true,
            false,
            apiId,
            apiHash,
            "en",
            android.os.Build.MODEL,
            android.os.Build.VERSION.RELEASE,
            VersionUtils.getVersionName(context)
        )

        telegramClient.send(parameters) { result ->
            if (telegramClient.clientGeneration != generation || telegramClient.databaseDirectoryName != dbDir) {
                return@send
            }
            if (result is TdApi.Error) {
                _authError.value = result.message
            } else {
                synchronized(tdlibParametersLock) {
                    if (telegramClient.clientGeneration == generation) {
                        parameterAcceptedGeneration = generation
                    }
                }
                _authError.value = null
                settingsRepository.applyCacheSettings()
            }
        }
    }

    fun saveApiCredentials(apiId: Int, apiHash: String) {
        val retryAfterError = _authError.value != null
        _authError.value = null
        secureSettings.saveInt("api_id", apiId)
        secureSettings.saveString("api_hash", apiHash)
        secureSettings.saveBoolean("api_explicitly_cleared", false)

        if (_authState.value is TdApi.AuthorizationStateWaitTdlibParameters) {
            sendTdlibParameters(apiId, apiHash, forceRetry = retryAfterError)
        }
    }

    fun clearApiCredentials() {
        _authError.value = null
        secureSettings.saveInt("api_id", 0)
        secureSettings.saveString("api_hash", "")
        secureSettings.saveBoolean("api_explicitly_cleared", true)
        
        // Force state to reset immediately for UI
        _authState.value = TdApi.AuthorizationStateWaitTdlibParameters()
        
        // Tell TDLib to reset
        telegramClient.send(TdApi.LogOut())
    }

    fun isApiConfigured(): Boolean {
        return getApiId() != 0 && getApiHash().isNotEmpty()
    }

    fun setPhoneNumber(phoneNumber: String) {
        _authError.value = null
        val duplicate = accountStore.findTelegramAccountByPhone(
            phoneNumber,
            exceptDbDir = telegramClient.databaseDirectoryName
        )
        if (duplicate != null) {
            _authError.value = "This number is already added as ${duplicate.label} (${duplicate.detail})."
            return
        }
        val generation = telegramClient.clientGeneration
        val dbDir = telegramClient.databaseDirectoryName
        telegramClient.send(TdApi.SetAuthenticationPhoneNumber(phoneNumber, null)) { result ->
            if (telegramClient.clientGeneration == generation &&
                telegramClient.databaseDirectoryName == dbDir &&
                result is TdApi.Error
            ) {
                _authError.value = result.message
            }
        }
    }

    /** Starts Telegram's native QR login on a fresh device. The QR is short-lived and
     * must be approved by an already-authorized Telegram device. */
    fun requestQrCodeAuthentication(onComplete: (Boolean) -> Unit = {}) {
        _authError.value = null
        if (_authState.value !is TdApi.AuthorizationStateWaitPhoneNumber) {
            _authError.value = "QR login is not ready yet. Please wait for Telegram to finish connecting."
            onComplete(false)
            return
        }
        val generation = telegramClient.clientGeneration
        val dbDir = telegramClient.databaseDirectoryName
        telegramClient.send(TdApi.RequestQrCodeAuthentication()) { result ->
            if (telegramClient.clientGeneration != generation || telegramClient.databaseDirectoryName != dbDir) {
                onComplete(false)
                return@send
            }
            val succeeded = result !is TdApi.Error
            if (!succeeded) _authError.value = (result as TdApi.Error).message
            onComplete(succeeded)
        }
    }

    fun cancelQrCodeAuthentication() {
        if (qrCancellationInProgress) return
        if (_authState.value is TdApi.AuthorizationStateWaitOtherDeviceConfirmation) {
            qrCancellationInProgress = true
            qrCancellationGeneration = telegramClient.clientGeneration
            _authError.value = null
            telegramClient.resetActiveClient()
        }
    }

    fun checkAuthenticationCode(code: String) {
        _authError.value = null
        val generation = telegramClient.clientGeneration
        val dbDir = telegramClient.databaseDirectoryName
        telegramClient.send(TdApi.CheckAuthenticationCode(code)) { result ->
            if (telegramClient.clientGeneration == generation &&
                telegramClient.databaseDirectoryName == dbDir &&
                result is TdApi.Error
            ) {
                _authError.value = result.message
            }
        }
    }

    fun checkPassword(password: String) {
        _authError.value = null
        val generation = telegramClient.clientGeneration
        val dbDir = telegramClient.databaseDirectoryName
        telegramClient.send(TdApi.CheckAuthenticationPassword(password)) { result ->
            if (telegramClient.clientGeneration == generation &&
                telegramClient.databaseDirectoryName == dbDir &&
                result is TdApi.Error
            ) {
                _authError.value = result.message
            }
        }
    }

    fun setLocalError(message: String?) {
        _authError.value = if (message.isNullOrEmpty()) null else message
    }

    fun logout() {
        if (logoutInProgress) return
        val generation = telegramClient.clientGeneration
        val dbDir = telegramClient.databaseDirectoryName
        logoutGeneration = generation
        logoutInProgress = true
        _authError.value = null
        // Navigate away from the signed-in screens immediately; TDLib's network logout
        // continues in the background and will reopen the client for the next login.
        _authState.value = TdApi.AuthorizationStateLoggingOut()

        telegramClient.send(TdApi.LogOut()) { result ->
            if (telegramClient.clientGeneration != generation || telegramClient.databaseDirectoryName != dbDir) {
                return@send
            }
            if (result is TdApi.Error) {
                logoutInProgress = false
                _authError.value = result.message
                telegramClient.send(TdApi.GetAuthorizationState()) { state ->
                    if (telegramClient.clientGeneration == generation &&
                        telegramClient.databaseDirectoryName == dbDir &&
                        state is TdApi.AuthorizationState
                    ) {
                        _authState.value = state
                        handleAuthorizationState(state)
                    }
                }
            } else {
                // LogOut closes the TDLib authorization state. Recreate only this active
                // account's client; no extra GetAuthorizationState round trip is needed.
                telegramClient.resetActiveClient()
            }
        }
    }
}
