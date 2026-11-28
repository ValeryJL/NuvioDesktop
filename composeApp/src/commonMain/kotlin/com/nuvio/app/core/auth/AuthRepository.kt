package com.nuvio.app.core.auth

import co.touchlab.kermit.Logger
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.storage.LocalAccountDataCleaner
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.OtpType
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.auth.mfa.FactorType
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.functions.functions
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

private const val KEY_HAD_ACCOUNT_SESSION = "had_account_session"
private const val KEY_SIGNED_OUT_NOTICE = "signed_out_notice"

object AuthRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("AuthRepository")

    private val _state = MutableStateFlow<AuthState>(AuthState.Loading)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var initialized = false
    private var sessionStatusJob: Job? = null
    private var validatedRemoteUserId: String? = null
    private val refreshMutex = Mutex()

    fun initialize() {
        if (initialized) return
        initialized = true

        val savedAnonId = AuthStorage.loadAnonymousUserId()
        if (savedAnonId != null) {
            _state.value = AuthState.Authenticated(
                userId = savedAnonId,
                email = null,
                isAnonymous = true,
            )
        }

        sessionStatusJob = scope.launch {
            if (AuthStorage.loadFlag(KEY_SIGNED_OUT_NOTICE)) {
                _error.value = getString(Res.string.auth_notice_signed_out)
            }
            SupabaseProvider.client.auth.sessionStatus.collect { status ->
                if (AuthStorage.loadAnonymousUserId() != null) return@collect
                when (status) {
                    is SessionStatus.Authenticated -> {
                        val user = status.session.user
                        val userId = user?.id.orEmpty()
                        if (!validateRemoteSession(userId)) return@collect
                        if (requiresMfaVerification()) {
                            _error.value = null
                            _state.value = AuthState.MfaRequired(
                                userId = userId,
                                email = user?.email,
                            )
                            return@collect
                        }
                        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, true)
                        AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, false)
                        _state.value = AuthState.Authenticated(
                            userId = userId,
                            email = user?.email,
                            isAnonymous = false,
                        )
                    }
                    is SessionStatus.NotAuthenticated -> {
                        if (AuthStorage.loadFlag(KEY_HAD_ACCOUNT_SESSION)) {
                            resetAfterLostSession()
                        } else {
                            _state.value = AuthState.Unauthenticated
                        }
                    }
                    is SessionStatus.Initializing -> {
                        if (AuthStorage.loadAnonymousUserId() == null) {
                            _state.value = AuthState.Loading
                        }
                    }
                    is SessionStatus.RefreshFailure -> Unit
                }
            }
        }
    }

    private suspend fun validateRemoteSession(userId: String): Boolean {
        if (userId.isBlank() || validatedRemoteUserId == userId) return true

        return runCatching {
            SupabaseProvider.client.auth.retrieveUserForCurrentSession(false)
            validatedRemoteUserId = userId
            true
        }.getOrElse { e ->
            val invalid = if (e.isJwtExpiredError()) refreshRejected() else e.isInvalidSessionError()
            if (invalid) {
                log.w(e) { "Stored Supabase session no longer belongs to an active account; clearing local auth" }
                clearLocalSessionAfterRemoteInvalidation()
                false
            } else {
                log.w(e) { "Unable to validate stored Supabase session; keeping cached auth state" }
                true
            }
        }
    }

    suspend fun refreshMfaState() {
        val status = SupabaseProvider.client.auth.sessionStatus.value
        if (status is SessionStatus.Authenticated) {
            val user = status.session.user
            val userId = user?.id.orEmpty()
            if (!validateRemoteSession(userId)) return
            if (requiresMfaVerification()) {
                _error.value = null
                _state.value = AuthState.MfaRequired(
                    userId = userId,
                    email = user?.email,
                )
                return
            }
            AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, true)
            AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, false)
            _state.value = AuthState.Authenticated(
                userId = userId,
                email = user?.email,
                isAnonymous = false,
            )
        }
    }

    private suspend fun requiresMfaVerification(): Boolean {
        val mfa = SupabaseProvider.client.auth.mfa
        val status = mfa.status
        if (status.enabled && !status.active) return true
        if (status.active) return false
        val factors = runCatching { mfa.retrieveFactorsForCurrentUser() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
            .orEmpty()
        val hasVerifiedTotp = factors.any {
            it.factorType.equals("totp", ignoreCase = true) && it.isVerified
        }
        return hasVerifiedTotp && !status.active
    }

    @OptIn(ExperimentalUuidApi::class)
    fun signInAnonymously() {
        _error.value = null
        val userId = Uuid.random().toString()
        AuthStorage.saveAnonymousUserId(userId)
        _state.value = AuthState.Authenticated(
            userId = userId,
            email = null,
            isAnonymous = true,
        )
    }

    suspend fun signUpWithEmail(email: String, password: String): Result<SignUpOutcome> = runCatching {
        _error.value = null
        val cleanEmail = email.trim()
        SupabaseProvider.client.auth.signUpWith(Email) {
            this.email = cleanEmail
            this.password = password
        }
        if (SupabaseProvider.client.auth.currentSessionOrNull() != null) {
            SignUpOutcome.SignedIn
        } else {
            SignUpOutcome.EmailConfirmationRequired(cleanEmail)
        }
    }.onFailure { e ->
        if (e is CancellationException) throw e
        log.e(e) { "Email sign-up failed" }
        _error.value = e.safeAuthErrorDescription()
            ?: getString(Res.string.auth_sign_up_failed)
    }

    suspend fun resendConfirmationEmail(email: String): Result<Unit> = runCatching {
        SupabaseProvider.client.auth.resendEmail(
            type = OtpType.Email.SIGNUP,
            email = email.trim(),
        )
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "Failed to resend signup confirmation email" }
        throw IllegalStateException(
            e.safeAuthErrorDescription() ?: getString(Res.string.auth_signup_resend_failed),
            e,
        )
    }

    suspend fun signInWithEmail(email: String, password: String): Result<Unit> = runCatching {
        _error.value = null
        SupabaseProvider.client.auth.signInWith(Email) {
            this.email = email.trim()
            this.password = password
        }
    }.onFailure { e ->
        if (e is CancellationException) throw e
        log.e(e) { "Email sign-in failed" }
        _error.value = e.safeAuthErrorDescription()
            ?: getString(Res.string.auth_sign_in_failed)
    }

    suspend fun listVerifiedTotpFactors(): Result<List<TotpFactorInfo>> = runCatching {
        SupabaseProvider.client.auth.mfa
            .retrieveFactorsForCurrentUser()
            .filter { it.factorType.equals("totp", ignoreCase = true) && it.isVerified }
            .map { factor ->
                TotpFactorInfo(
                    id = factor.id,
                    friendlyName = factor.friendlyName,
                    isVerified = factor.isVerified,
                )
            }
    }.onFailure { e ->
        if (e is CancellationException) throw e
    }

    suspend fun enrollTotp(friendlyName: String = "Nubio Authenticator"): Result<TotpEnrollmentData> = runCatching {
        val mfa = SupabaseProvider.client.auth.mfa
        val existingFactors = runCatching { mfa.retrieveFactorsForCurrentUser() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        existingFactors
            .filter { it.factorType.equals("totp", ignoreCase = true) && !it.isVerified }
            .forEach { staleFactor ->
                runCatching { mfa.unenroll(staleFactor.id) }
                    .onFailure { if (it is CancellationException) throw it }
            }

        val enrolled = mfa.enroll(
            factorType = FactorType.TOTP,
            friendlyName = friendlyName,
        )
        TotpEnrollmentData(
            factorId = enrolled.id,
            secret = enrolled.data.secret,
            uri = enrolled.data.uri,
            qrCodeSvg = normalizeTotpQrSvg(enrolled.data.qrCode),
        )
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "TOTP enrollment failed" }
        throw IllegalStateException(
            e.safeAuthErrorDescription() ?: getString(Res.string.settings_security_totp_enroll_failed),
            e,
        )
    }

    suspend fun verifyTotp(factorId: String, code: String): Result<Unit> = runCatching {
        _error.value = null
        val digits = code.filter(Char::isDigit)
        if (digits.length != 6) {
            throw IllegalArgumentException(getString(Res.string.auth_mfa_invalid_code))
        }
        SupabaseProvider.client.auth.mfa.createChallengeAndVerify(
            factorId = factorId,
            code = digits,
        )
        refreshMfaState()
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "TOTP verification failed" }
        val message = e.safeAuthErrorDescription()
            ?: e.message?.takeIf { it.isNotBlank() }
            ?: getString(Res.string.auth_mfa_invalid_code)
        _error.value = message
        throw IllegalStateException(message, e)
    }

    suspend fun verifyTotpLogin(code: String): Result<Unit> = runCatching {
        val digits = code.filter(Char::isDigit)
        if (digits.length != 6) {
            val message = getString(Res.string.auth_mfa_invalid_code)
            _error.value = message
            throw IllegalArgumentException(message)
        }
        val verifiedFactors = listVerifiedTotpFactors().getOrThrow()
        val factor = verifiedFactors.firstOrNull()
            ?: throw IllegalStateException(getString(Res.string.auth_mfa_invalid_code))
        verifyTotp(factorId = factor.id, code = digits).getOrThrow()
    }

    suspend fun unenrollTotp(factorId: String): Result<Unit> = runCatching {
        SupabaseProvider.client.auth.mfa.unenroll(factorId)
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "TOTP unenroll failed" }
        throw IllegalStateException(
            e.safeAuthErrorDescription() ?: getString(Res.string.settings_security_totp_unenroll_failed),
            e,
        )
    }

    suspend fun updatePasswordWithCurrent(
        currentPassword: String,
        newPassword: String,
    ): Result<Unit> = runCatching {
        if (newPassword.length < 6) {
            throw IllegalArgumentException(getString(Res.string.settings_security_password_too_short))
        }
        val currentEmail = currentNonAnonymousEmail()
        verifyCurrentPasswordStatelessly(email = currentEmail, password = currentPassword)
        SupabaseProvider.client.auth.updateUser {
            password = newPassword
        }
        Unit
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "Password update failed" }
        val message = e.safeAuthErrorDescription()
            ?: e.message?.takeIf { it.isNotBlank() }
            ?: getString(Res.string.settings_security_password_update_failed)
        throw IllegalStateException(message, e)
    }

    suspend fun requestEmailChange(
        currentPassword: String,
        newEmail: String,
    ): Result<Unit> = runCatching {
        val cleanEmail = newEmail.trim()
        if (!cleanEmail.contains('@') || !cleanEmail.substringAfter('@').contains('.')) {
            throw IllegalArgumentException(getString(Res.string.settings_security_invalid_email))
        }
        val currentEmail = currentNonAnonymousEmail()
        if (cleanEmail.equals(currentEmail, ignoreCase = true)) {
            throw IllegalArgumentException(getString(Res.string.settings_security_same_email))
        }
        verifyCurrentPasswordStatelessly(email = currentEmail, password = currentPassword)
        SupabaseProvider.client.auth.updateUser {
            email = cleanEmail
        }
        Unit
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        log.w(e) { "Email change request failed" }
        val message = e.safeAuthErrorDescription()
            ?: e.message?.takeIf { it.isNotBlank() }
            ?: getString(Res.string.settings_security_email_change_failed)
        throw IllegalStateException(message, e)
    }

    private fun currentNonAnonymousEmail(): String {
        val authenticated = state.value as? AuthState.Authenticated
            ?: throw IllegalStateException("Not authenticated")
        if (authenticated.isAnonymous) {
            throw IllegalStateException("Not authenticated")
        }
        return authenticated.email?.trim()?.takeIf { it.isNotBlank() }
            ?: SupabaseProvider.client.auth.currentUserOrNull()?.email?.trim()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Email missing on current session")
    }

    /**
     * Checks the user's current password via GoTrue's stateless token endpoint without
     * calling `auth.signInWith` on [SupabaseProvider.client], so an active AAL2 session
     * is never downgraded back to AAL1 when TOTP 2FA is enabled.
     */
    @OptIn(SupabaseInternal::class)
    private suspend fun verifyCurrentPasswordStatelessly(email: String, password: String) {
        if (password.isBlank()) {
            throw IllegalArgumentException(getString(Res.string.settings_security_wrong_password))
        }
        val config = ServerConfigurationRepository.active.value
        val endpoint = "${config.backendUrl.trimEnd('/')}/auth/v1/token?grant_type=password"
        val response = SupabaseProvider.client.httpClient.httpClient.post(endpoint) {
            header("apikey", config.publishableKey)
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("email", email)
                    put("password", password)
                }.toString(),
            )
        }
        if (!response.status.isSuccess()) {
            throw IllegalStateException(getString(Res.string.settings_security_wrong_password))
        }
    }

    suspend fun signOut(): Result<Unit> {
        _error.value = null
        val anonymousRead = runCatching { AuthStorage.loadAnonymousUserId() }
        val wasAnonymous = anonymousRead.getOrNull() != null
        val anonymousClear = runCatching { AuthStorage.clearAnonymousUserId() }
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, false)
        validatedRemoteUserId = null
        val remoteSignOut = if (wasAnonymous) {
            Result.success(Unit)
        } else {
            runCatching { SupabaseProvider.client.auth.signOut() }
        }

        val fallbackSessionClear = if (remoteSignOut.isFailure) {
            runCatching { SupabaseProvider.client.auth.clearSession() }
                .onFailure { error -> log.w(error) { "Failed to clear Supabase session after sign-out failure" } }
        } else {
            Result.success(Unit)
        }
        val localCleanup = runCatching { LocalAccountDataCleaner.wipe() }
        _state.value = AuthState.Unauthenticated

        val failure = anonymousRead.exceptionOrNull()
            ?: anonymousClear.exceptionOrNull()
            ?: remoteSignOut.exceptionOrNull()
            ?: fallbackSessionClear.exceptionOrNull()
            ?: localCleanup.exceptionOrNull()
        val cancellation = remoteSignOut.exceptionOrNull() as? CancellationException
            ?: fallbackSessionClear.exceptionOrNull() as? CancellationException
        if (cancellation != null) throw cancellation
        return if (failure == null) {
            Result.success(Unit)
        } else {
            log.e(failure) { "Sign-out did not complete cleanly; all local cleanup steps were attempted" }
            _error.value = failure.message ?: runCatching {
                getString(Res.string.auth_sign_out_failed)
            }.getOrDefault("Sign out failed")
            Result.failure(failure)
        }
    }

    suspend fun prepareForServerSwitch(): Result<Unit> {
        _error.value = null
        val anonymousClear = runCatching { AuthStorage.clearAnonymousUserId() }
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        validatedRemoteUserId = null
        val sessionClear = runCatching { SupabaseProvider.client.auth.clearSession() }
        _state.value = AuthState.Unauthenticated
        val failure = anonymousClear.exceptionOrNull() ?: sessionClear.exceptionOrNull()
        val cancellation = sessionClear.exceptionOrNull() as? CancellationException
        if (cancellation != null) throw cancellation
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    fun reinitialize() {
        sessionStatusJob?.cancel()
        sessionStatusJob = null
        initialized = false
        validatedRemoteUserId = null
        _state.value = AuthState.Loading
        initialize()
    }

    suspend fun signOutIfSessionInvalid(error: Throwable, source: String): Boolean {
        val invalid = if (error.isJwtExpiredError()) refreshRejected() else error.isDeletedAccountError()
        if (!invalid) return false

        log.w(error) { "$source failed because the current Supabase account/session is no longer valid; clearing local auth" }
        clearLocalSessionAfterRemoteInvalidation()
        return true
    }

    private suspend fun refreshRejected(): Boolean = refreshMutex.withLock {
        try {
            SupabaseProvider.client.auth.refreshCurrentSession()
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.w(e) { "Supabase session refresh failed" }
            e.isInvalidRefreshError()
        }
    }

    private suspend fun clearLocalSessionAfterRemoteInvalidation() {
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        runCatching {
            SupabaseProvider.client.auth.clearSession()
        }.onFailure { e ->
            log.w(e) { "Failed to clear Supabase session after remote invalidation; continuing local reset" }
        }
        resetAfterLostSession()
    }

    private suspend fun resetAfterLostSession() {
        val notice = runCatching { getString(Res.string.auth_notice_signed_out) }.getOrNull()
        AuthStorage.clearAnonymousUserId()
        validatedRemoteUserId = null
        val localCleanup = runCatching { LocalAccountDataCleaner.wipe() }
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, true)
        _error.value = notice
        _state.value = AuthState.Unauthenticated
        localCleanup.onFailure { error ->
            log.e(error) { "Local account cleanup failed after losing the session" }
        }
    }

    suspend fun deleteAccount(): Result<Unit> = runCatching {
        _error.value = null
        SupabaseProvider.client.functions.invoke("delete-account")
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        SupabaseProvider.client.auth.signOut()
        validatedRemoteUserId = null
        try {
            LocalAccountDataCleaner.wipe()
        } finally {
            _state.value = AuthState.Unauthenticated
        }
    }.onFailure { e ->
        log.e(e) { "Account deletion failed" }
        _error.value = e.message ?: getString(Res.string.auth_account_deletion_failed)
    }

    fun clearError() {
        _error.value = null
    }

    private fun Throwable.safeAuthErrorDescription(): String? =
        findCause<AuthRestException>()
            ?.errorDescription
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: findCause<RestException>()
                ?.description
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
}
