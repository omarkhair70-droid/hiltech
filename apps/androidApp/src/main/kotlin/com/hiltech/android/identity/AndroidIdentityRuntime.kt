package com.hiltech.android.identity

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.hiltech.android.BuildConfig
import com.hiltech.shared.core.identity.DeviceRegistrationDto
import com.hiltech.shared.core.identity.IdentityApiClient
import com.hiltech.shared.core.identity.IdentityApiException
import com.hiltech.shared.core.identity.IdentityBootstrapDto
import com.hiltech.shared.core.identity.IdentityDeviceSecurityDto
import com.hiltech.shared.core.identity.IdentitySecuritySnapshot
import com.hiltech.shared.core.identity.IdentitySessionDto
import com.hiltech.shared.core.identity.auth.NativeOidcConfig
import com.hiltech.shared.core.identity.auth.NativeOidcException
import com.hiltech.shared.core.identity.auth.NativeOidcSessionManager
import io.ktor.client.HttpClient
import java.util.UUID

internal class AndroidVerifiedSyncSession(
    val actorId: String,
    val currentAccessToken: suspend () -> String?,
)

class AndroidIdentityRuntime(
    private val context: Context,
    private val httpClient: HttpClient,
    private val apiBaseUrl: String,
    oidcIssuer: String,
    oidcClientId: String,
    private val installationId: String,
    private val clientVersion: String,
) {
    private val store = AndroidEncryptedOidcStore(context)

    val configured: Boolean =
        apiBaseUrl.isNotBlank() &&
            oidcIssuer.isNotBlank() &&
            oidcClientId.isNotBlank()

    private val session =
        if (configured) {
            NativeOidcSessionManager(
                client = httpClient,
                config = NativeOidcConfig(
                    issuer = oidcIssuer,
                    clientId = oidcClientId,
                ),
                tokenStore = store,
            )
        } else {
            null
        }

    private fun identityApi(tokenProvider: suspend () -> String?) = IdentityApiClient(
        client = httpClient,
        baseUrl = apiBaseUrl,
        accessTokenProvider = tokenProvider,
        correlationIdProvider = {
            UUID.randomUUID().toString()
        },
    )

    private val identityApi = identityApi { currentAccessToken() }

    suspend fun currentAccessToken(): String? =
        session?.currentAccessToken()

    suspend fun restoreIdentity(): IdentityBootstrapDto? =
        bootstrapStoredSession()?.first

    internal suspend fun verifySyncSession(): AndroidVerifiedSyncSession? {
        val (identity, token) = bootstrapStoredSession() ?: return null
        return AndroidVerifiedSyncSession(identity.identityId, boundAccessToken(token))
    }

    private suspend fun bootstrapStoredSession(): Pair<IdentityBootstrapDto, String>? {
        ensureConfigured()
        val token = currentAccessToken() ?: return null
        val tokenProvider = boundAccessToken(token)
        val identity = bootstrapCurrentIdentity(identityApi(tokenProvider))
        if (tokenProvider() == null || identity.identityId.isBlank()) return null
        store.saveVerifiedFieldIdentity(identity, installationId, token)
        return identity to token
    }

    private fun boundAccessToken(token: String): suspend () -> String? = {
        token.takeIf { store.load()?.accessToken == it }
    }

    /** Only a previously server-verified, same-token/same-installation identity may see stale field reads. */
    suspend fun restoreOfflineReadIdentity(): String? {
        ensureConfigured()
        return store.loadVerifiedOfflineFieldIdentity(installationId)
    }

    fun invalidateOfflineReadIdentity() {
        store.invalidateVerifiedOfflineFieldIdentity()
    }

    suspend fun beginSignIn(
        forceReauthentication: Boolean = false,
    ): String {
        ensureConfigured()
        val activeSession = requireNotNull(session)
        val attempt = activeSession.beginAuthorization(
            redirectUri = ANDROID_REDIRECT_URI,
            forceReauthentication = forceReauthentication,
        )
        store.savePendingAttempt(attempt)
        return attempt.authorizationUrl
    }

    suspend fun completeSignIn(
        callbackUri: String,
    ): IdentityBootstrapDto {
        ensureConfigured()
        val attempt = store.loadPendingAttempt()
            ?: throw NativeOidcException(
                code = "OIDC_ATTEMPT_MISSING",
                message = "No active HILTECH sign-in attempt exists.",
            )

        val tokens = try {
            requireNotNull(session).completeAuthorization(
                callbackUri = callbackUri,
                attempt = attempt,
            )
        } finally {
            store.clearPendingAttempt()
        }

        val tokenProvider = boundAccessToken(tokens.accessToken)
        val signInApi = identityApi(tokenProvider)
        val identity = bootstrapCurrentIdentity(signInApi)

        if (attempt.forceReauthentication) {
            val idToken = tokens.idToken
                ?.takeIf { it.isNotBlank() }
                ?: throw NativeOidcException(
                    code = "OIDC_ID_TOKEN_MISSING",
                    message =
                        "Fresh authentication did not return an ID token.",
                )
            signInApi.completeReauthentication(
                idToken = idToken,
                installationId = installationId,
            )
        }

        if (tokenProvider() == null) {
            throw NativeOidcException("OIDC_SESSION_CHANGED", "The HILTECH sign-in session changed.")
        }
        store.saveVerifiedFieldIdentity(identity, installationId, tokens.accessToken)
        return identity
    }

    suspend fun loadSecuritySnapshot():
        IdentitySecuritySnapshot {
        ensureConfigured()
        return IdentitySecuritySnapshot(
            sessions =
                identityApi.sessions(
                    installationId,
                ),
            devices =
                identityApi.devices(
                    installationId,
                ),
        )
    }

    suspend fun revokeSession(
        sessionId: String,
    ): IdentitySessionDto {
        ensureConfigured()
        return identityApi.revokeSession(
            sessionId = sessionId,
            installationId = installationId,
        )
    }

    suspend fun revokeDevice(
        deviceId: String,
    ): IdentityDeviceSecurityDto {
        ensureConfigured()
        return identityApi.revokeDevice(
            deviceId = deviceId,
            installationId = installationId,
        )
    }

    suspend fun logout() {
        if (!configured) {
            store.clear()
            return
        }
        requireNotNull(session).logout()
    }

    fun browserIntent(authorizationUrl: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(authorizationUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }

    private suspend fun bootstrapCurrentIdentity(api: IdentityApiClient):
        IdentityBootstrapDto {
        api.registerDevice(
            DeviceRegistrationDto(
                installationId = installationId,
                platform = "ANDROID",
                deviceName = Build.MANUFACTURER + " " + Build.MODEL,
                appVersion = clientVersion,
                osVersion = Build.VERSION.RELEASE,
            ),
        )
        return api.bootstrap(installationId)
    }

    private fun ensureConfigured() {
        if (!configured) {
            throw IllegalStateException(
                "HILTECH API/OIDC runtime is not configured.",
            )
        }
    }

    companion object {
        const val ANDROID_REDIRECT_URI =
            BuildConfig.HILTECH_REDIRECT_SCHEME + ":/oauth2redirect"

        fun isCallbackUri(uri: Uri?): Boolean =
            uri != null &&
                uri.scheme == BuildConfig.HILTECH_REDIRECT_SCHEME &&
                uri.path == "/oauth2redirect"

        fun isAccessDenied(failure: Throwable): Boolean =
            failure is IdentityApiException &&
                failure.httpStatus in setOf(403, 404, 409)
    }
}
