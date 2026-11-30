// Copyright 2026 The ThunderID Authors
// SPDX-License-Identifier: Apache-2.0

package dev.thunderid.android

import dev.thunderid.android.auth.FlowExecutionClient
import dev.thunderid.android.auth.PKCEManager
import dev.thunderid.android.http.HttpClient
import dev.thunderid.android.management.AgentsClient
import dev.thunderid.android.management.ApplicationsClient
import dev.thunderid.android.management.ManagementTransport
import dev.thunderid.android.management.UsersClient
import dev.thunderid.android.token.JWKSCache
import dev.thunderid.android.token.TokenRefresher
import dev.thunderid.android.token.TokenStore
import dev.thunderid.android.token.TokenValidator
import java.net.URLEncoder

/**
 * ThunderID Android SDK client — Platform layer implementation of the full IAMClient interface (spec §7.1).
 */
class ThunderIDClient {
    private var config: ThunderIDConfig? = null
    private var httpClient: HttpClient? = null
    private var tokenStore: TokenStore? = null
    private var tokenRefresher: TokenRefresher? = null
    private var tokenValidator: TokenValidator? = null
    private var flowClient: FlowExecutionClient? = null
    private val pkceManager = PKCEManager()
    private var loading = false
    private var currentUser: User? = null

    // MARK: - Lifecycle

    suspend fun initialize(
        config: ThunderIDConfig,
        storage: StorageAdapter? = null,
    ): Boolean {
        if (this.config != null) throw IAMException(ThunderIDErrorCode.ALREADY_INITIALIZED, "SDK is already initialized")
        validateConfig(config)
        this.config = config
        val adapter =
            storage ?: config.storage
                ?: throw IAMException(
                    ThunderIDErrorCode.INVALID_CONFIGURATION,
                    "A StorageAdapter is required on Android; pass an EncryptedStorageAdapter(context)",
                )
        val http = HttpClient(config.baseUrl, config.allowInsecureConnections)
        val store = TokenStore(adapter)
        val jwks = JWKSCache(http)
        tokenStore = store
        tokenValidator = TokenValidator(jwks, config)
        tokenRefresher = TokenRefresher(http, store)
        flowClient = FlowExecutionClient(http)
        http.setAccessTokenProvider {
            val cfg =
                this.config
                    ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "Not initialized")
            tokenRefresher!!.getAccessToken(cfg.clientId)
        }
        httpClient = http
        return true
    }

    suspend fun reInitialize(
        baseUrl: String? = null,
        clientId: String? = null,
    ): Boolean {
        val current = config ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "SDK not initialized")
        val updated =
            current.copy(
                baseUrl = baseUrl ?: current.baseUrl,
                clientId = clientId ?: current.clientId,
            )
        this.config = null
        return initialize(updated, tokenStore?.let { null }) // storage is already set internally
    }

    fun getConfiguration(): ThunderIDConfig = config ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "SDK not initialized")

    // MARK: - Management

    /** Application management operations. Throws until [initialize] has run. */
    val applications: ApplicationsClient
        get() = ApplicationsClient(managementTransport("applications") { it.applications })

    /** User management operations. Throws until [initialize] has run. */
    val users: UsersClient
        get() = UsersClient(managementTransport("users") { it.users })

    /** Agent management operations. Throws until [initialize] has run. */
    val agents: AgentsClient
        get() = AgentsClient(managementTransport("agents") { it.agents })

    private fun managementTransport(
        collection: String,
        override: (ThunderIDEndpoints) -> String?,
    ): ManagementTransport {
        val cfg = config ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "Call initialize() before using the SDK")
        val http = httpClient ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "Call initialize() before using the SDK")
        return ManagementTransport(http, override(cfg.endpoints) ?: "${cfg.baseUrl}/$collection", cfg.http.fetcher)
    }

    // MARK: - Authentication

    suspend fun signIn(
        payload: EmbeddedSignInPayload,
        request: EmbeddedFlowRequestConfig,
    ): EmbeddedFlowResponse {
        requireInitialized()
        loading = true
        return try {
            val response =
                if (payload.flowId != null) {
                    flowClient!!.submit(payload.flowId, payload.actionId, payload.inputs, payload.challengeToken)
                } else {
                    flowClient!!.initiate(request.applicationId, request.flowType, attestationToken())
                }
            establishSessionIfNeeded(response)
            response
        } finally {
            loading = false
        }
    }

    fun buildSignInUrl(options: SignInOptions? = null): String {
        val cfg = requireConfig()
        val clientId = cfg.clientId ?: throw IAMException(ThunderIDErrorCode.INVALID_CONFIGURATION, "clientId required for redirect mode")
        val (_, challenge) = pkceManager.generate()
        val params =
            StringBuilder("${cfg.baseUrl}/oauth2/authorize")
                .append("?response_type=code")
                .append("&client_id=")
                .append(clientId)
                .append("&redirect_uri=")
                .append(cfg.afterSignInUrl ?: "")
                .append("&scope=")
                .append(cfg.scopes.joinToString(" "))
                .append("&code_challenge=")
                .append(challenge)
                .append("&code_challenge_method=S256")
        options?.prompt?.let { params.append("&prompt=").append(it) }
        options?.loginHint?.let { params.append("&login_hint=").append(it) }
        options?.fidp?.let { params.append("&fidp=").append(it) }
        return params.toString()
    }

    suspend fun handleRedirectCallback(url: String): User {
        val cfg = requireConfig()
        val clientId = cfg.clientId ?: throw IAMException(ThunderIDErrorCode.INVALID_CONFIGURATION, "clientId required")
        val code =
            url.substringAfter("code=").substringBefore("&").takeIf { it.isNotEmpty() }
                ?: throw IAMException(ThunderIDErrorCode.INVALID_GRANT, "Authorization code missing from callback URL")
        val verifier =
            pkceManager.codeVerifier
                ?: throw IAMException(ThunderIDErrorCode.INVALID_GRANT, "PKCE verifier not found")
        pkceManager.clearVerifier()
        val body =
            mapOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "client_id" to clientId,
                "redirect_uri" to (cfg.afterSignInUrl ?: ""),
                "code_verifier" to verifier,
            )
        val tokenResponse: TokenResponse = httpClient!!.postForm("/oauth2/token", body)
        tokenResponse.idToken?.let { tokenValidator?.validate(it, null) }
        tokenStore!!.save(tokenResponse)
        return getUser()
    }

    suspend fun signOut(options: SignOutOptions? = null): String {
        requireInitialized()
        loading = true
        return try {
            val refreshToken = tokenStore?.refreshToken()
            val clientId = config?.clientId
            if (refreshToken != null && clientId != null) {
                val body = mapOf("token" to refreshToken, "client_id" to clientId)
                runCatching { httpClient!!.post<Unit>("/oauth2/revoke", body, requiresAuth = false) }
            }
            tokenStore?.clear()
            currentUser = null
            config?.afterSignOutUrl ?: "/"
        } finally {
            loading = false
        }
    }

    suspend fun isSignedIn(): Boolean {
        requireInitialized()
        return tokenStore?.accessToken() != null
    }

    fun isLoading(): Boolean = loading

    // MARK: - Registration

    suspend fun signUp(
        payload: EmbeddedSignInPayload? = null,
        request: EmbeddedFlowRequestConfig? = null,
    ): EmbeddedFlowResponse {
        requireInitialized()
        val appId = request?.applicationId ?: config?.applicationId ?: ""
        val response =
            if (payload?.flowId != null) {
                flowClient!!.submit(payload.flowId, payload.actionId, payload.inputs, payload.challengeToken)
            } else {
                flowClient!!.initiate(appId, request?.flowType ?: FlowType.REGISTRATION, attestationToken())
            }
        establishSessionIfNeeded(response)
        return response
    }

    // MARK: - Token & Session

    suspend fun getAccessToken(): String {
        requireInitialized()
        return tokenRefresher!!.getAccessToken(config?.clientId)
    }

    fun decodeJwtToken(token: String): Map<String, Any?> {
        val parts = token.split(".")
        if (parts.size != 3) throw IAMException(ThunderIDErrorCode.INVALID_INPUT, "Invalid JWT format")
        val padded =
            parts[1].replace('-', '+').replace('_', '/').let {
                it + "=".repeat((4 - it.length % 4) % 4)
            }
        val json = String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
        return org.json.JSONObject(json).let { obj ->
            obj.keys().asSequence().associateWith { obj.opt(it) }
        }
    }

    suspend fun exchangeToken(config: TokenExchangeRequestConfig): TokenResponse {
        requireInitialized()
        val body =
            mutableMapOf<String, Any>(
                "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                "subject_token" to config.subjectToken,
                "subject_token_type" to config.subjectTokenType,
            )
        (this.config?.clientId ?: this.config?.applicationId)?.takeIf { it.isNotEmpty() }?.let { body["client_id"] = it }
        config.requestedTokenType?.let { body["requested_token_type"] = it }
        config.audience?.let { body["audience"] = it }
        val response: TokenResponse = httpClient!!.postForm("/oauth2/token", body)
        tokenStore!!.save(response)
        return response
    }

    fun clearSession() {
        tokenStore?.clear()
        currentUser = null
    }

    // MARK: - User & Profile

    fun setCachedUser(user: User) {
        currentUser = user
    }

    suspend fun getUser(): User {
        requireInitialized()
        currentUser?.let { return it }
        tokenStore?.accessToken()?.let { token ->
            val claims = runCatching { decodeJwtToken(token) }.getOrNull()
            if (claims != null && !(claims["sub"] as? String).isNullOrEmpty()) {
                val user = User(claims.filterValues { it != null }.mapValues { it.value as Any })
                currentUser = user
                return user
            }
        }
        val user = User(claimsFrom(httpClient!!.get("/oauth2/userinfo")))
        currentUser = user
        return user
    }

    suspend fun getUserProfile(): UserProfile {
        requireInitialized()
        return httpClient!!.get("/users/me")
    }

    suspend fun getUserSchema(): Map<String, AttributeSchema> {
        requireInitialized()
        return httpClient!!.get<UsersMeMetaResponse>("/users/me/meta").schema
    }

    suspend fun updateUserProfile(payload: Map<String, Any>): UserProfile {
        requireInitialized()
        return httpClient!!.put("/users/me", mapOf("attributes" to payload))
    }

    /**
     * Changes one of the signed-in user's own credentials via `POST /users/me/update-credentials`.
     *
     * The self-service write path does not verify the account's existing value today, so this
     * call collects only the new value, matching the React/Vue SDKs.
     */
    suspend fun updateUserCredentials(
        attribute: String = "password",
        newValue: String,
    ) {
        requireInitialized()
        httpClient!!.post<Unit>("/users/me/update-credentials", mapOf("attributes" to mapOf(attribute to newValue)))
    }

    // MARK: - Sessions

    /**
     * Retrieves one page of the signed-in user's live SSO sessions via `GET /users/me/sessions`, most
     * recently active first. The session that issued the access token has `isCurrent` set.
     */
    suspend fun getUserSessions(
        limit: Int? = null,
        offset: Int? = null,
    ): SSOSessionListResponse {
        requireInitialized()
        return httpClient!!.get(sessionsPath(limit, offset))
    }

    /**
     * Revokes one of the signed-in user's SSO sessions via `DELETE /users/me/sessions/{id}`. The server
     * signs it out and revokes the tokens its applications were issued. A session that is already
     * gone fails with [ThunderIDErrorCode.NOT_FOUND].
     */
    suspend fun revokeUserSession(sessionId: String) {
        requireInitialized()
        httpClient!!.delete<Unit>(sessionPath(sessionId))
    }

    /**
     * Revokes the signed-in user's SSO sessions via `DELETE /users/me/sessions`. With [exceptCurrent],
     * the session that issued the access token is kept, so the user stays signed in.
     */
    suspend fun revokeUserSessions(exceptCurrent: Boolean = false) {
        requireInitialized()
        httpClient!!.delete<Unit>(if (exceptCurrent) "$SESSIONS_PATH?exceptCurrent=true" else SESSIONS_PATH)
    }

    // MARK: - Passkeys

    /**
     * Lists the signed-in user's passkeys via `GET /users/me/passkeys`, with the relying party they
     * belong to for this application.
     */
    suspend fun getUserPasskeys(): PasskeyListResponse {
        requireInitialized()
        return httpClient!!.send("GET", passkeysUrl(), fetcher = passkeysFetcher())
    }

    /**
     * Starts adding a passkey via `POST /users/me/passkeys/register/start`. The server picks the
     * relying party from this application's sign-in flow; the SDK never sends one.
     */
    suspend fun startUserPasskeyRegistration(): PasskeyRegistrationStart {
        requireInitialized()
        return httpClient!!.send("POST", passkeysUrl("/register/start"), "{}", passkeysFetcher())
    }

    /**
     * Saves the passkey the platform created via `POST /users/me/passkeys/register/finish`. [credential]
     * is what [dev.thunderid.android.auth.PasskeyClient.register] returned. [name] is trimmed, and
     * left out when empty; a name the server finds too long is refused, never shortened.
     */
    suspend fun finishUserPasskeyRegistration(
        credential: Map<String, String>,
        sessionToken: String,
        name: String? = null,
    ): Passkey {
        requireInitialized()
        val body =
            com.google.gson.JsonObject().apply {
                add(
                    "publicKeyCredential",
                    com.google.gson.JsonObject().apply {
                        addProperty("id", credential["credentialId"])
                        addProperty("type", "public-key")
                        add(
                            "response",
                            com.google.gson.JsonObject().apply {
                                addProperty("clientDataJSON", credential["clientDataJSON"])
                                addProperty("attestationObject", credential["attestationObject"])
                            },
                        )
                    },
                )
                addProperty("sessionToken", sessionToken)
                name?.trim()?.takeIf { it.isNotEmpty() }?.let { addProperty("name", it) }
            }
        return httpClient!!.send("POST", passkeysUrl("/register/finish"), body.toString(), passkeysFetcher())
    }

    /** Removes one of the signed-in user's passkeys via `DELETE /users/me/passkeys/{id}`. */
    suspend fun deleteUserPasskey(passkeyId: String) {
        requireInitialized()
        if (passkeyId.isBlank()) throw IAMException(ThunderIDErrorCode.INVALID_INPUT, "passkeyId is required")
        val id = URLEncoder.encode(passkeyId, Charsets.UTF_8.name()).replace("+", "%20")
        httpClient!!.send<Unit>("DELETE", passkeysUrl("/$id"), fetcher = passkeysFetcher())
    }

    private fun passkeysFetcher(): ThunderIDFetcher? = requireConfig().http.fetcher

    private fun passkeysUrl(suffix: String = ""): String {
        val cfg = requireConfig()
        return (cfg.endpoints.usersMePasskeys ?: "${cfg.baseUrl}$PASSKEYS_PATH").trimEnd('/') + suffix
    }

    // MARK: - Flow Meta

    suspend fun getFlowMeta(
        applicationId: String,
        language: String = "en-US",
    ): Map<String, Any?> {
        requireInitialized()
        val path = "/flow/meta?id=$applicationId&type=APP&language=$language"
        val json: com.google.gson.JsonObject = httpClient!!.get(path, requiresAuth = false)
        val type = object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        return com.google.gson
            .Gson()
            .fromJson(json, type)
    }

    // MARK: - Private helpers

    /** Reads a JSON object response as a claim map, without interpreting any of the keys. */
    private fun claimsFrom(json: com.google.gson.JsonObject): Map<String, Any> {
        val type = object : com.google.gson.reflect.TypeToken<Map<String, Any>>() {}.type
        return com.google.gson
            .Gson()
            .fromJson(json, type)
    }

    private fun requireInitialized() {
        config ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "Call initialize() before using the SDK")
    }

    private fun requireConfig(): ThunderIDConfig =
        config ?: throw IAMException(ThunderIDErrorCode.SDK_NOT_INITIALIZED, "Call initialize() before using the SDK")

    private fun validateConfig(config: ThunderIDConfig) {
        if (config.baseUrl.isEmpty()) throw IAMException(ThunderIDErrorCode.INVALID_CONFIGURATION, "baseUrl is required")
        if (!config.baseUrl.startsWith("https://")) throw IAMException(ThunderIDErrorCode.INVALID_CONFIGURATION, "baseUrl must use HTTPS")
        if (config.attestationEnabled && config.attestationTokenProvider == null) {
            throw IAMException(
                ThunderIDErrorCode.INVALID_CONFIGURATION,
                "attestationTokenProvider is required when attestationEnabled is true",
            )
        }
    }

    private suspend fun attestationToken(): String? {
        val cfg = config ?: return null
        if (!cfg.attestationEnabled) return null
        return cfg.attestationTokenProvider?.invoke()
    }

    private suspend fun establishSessionIfNeeded(response: EmbeddedFlowResponse) {
        val assertion = response.assertion
        if (response.flowStatus != FlowStatus.COMPLETE || assertion.isNullOrEmpty()) {
            return
        }
        // The flow's assertion is not an access token: the server accepts only tokens from its token endpoint. With a
        // client ID, the assertion is exchanged there (RFC 8693) for the access, ID and refresh tokens the session uses.
        val clientId = config?.clientId?.takeIf { it.isNotEmpty() }
        val tokens =
            if (clientId != null) {
                val body =
                    mutableMapOf<String, Any>(
                        "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                        "subject_token" to assertion,
                        "subject_token_type" to JWT_TOKEN_TYPE,
                        "client_id" to clientId,
                    )
                // No scope: the tokens take the assertion's own, and asking for others is refused (invalid_scope).
                httpClient!!.postForm<TokenResponse>("/oauth2/token", body)
            } else {
                TokenResponse(accessToken = assertion, tokenType = "Bearer")
            }
        tokenStore!!.save(tokens)
        try {
            val claims = decodeJwtToken(tokens.idToken ?: assertion)
            currentUser = User(claims.filterValues { it != null }.mapValues { it.value as Any })
        } catch (_: Exception) {
            // assertion is stored; user info will be fetched via getUser() on next access
        }
    }

    internal companion object {
        const val SESSIONS_PATH = "/users/me/sessions"
        const val PASSKEYS_PATH = "/users/me/passkeys"
        const val JWT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt"

        /** The session list path, with only the paging values the caller set. */
        fun sessionsPath(
            limit: Int?,
            offset: Int?,
        ): String {
            val query = listOfNotNull(limit?.let { "limit=$it" }, offset?.let { "offset=$it" }).joinToString("&")
            return if (query.isEmpty()) SESSIONS_PATH else "$SESSIONS_PATH?$query"
        }

        /** Addresses one session, rejecting a blank identifier and encoding it as a path segment. */
        fun sessionPath(sessionId: String): String {
            if (sessionId.isBlank()) throw IAMException(ThunderIDErrorCode.INVALID_INPUT, "sessionId is required")
            return "$SESSIONS_PATH/" + URLEncoder.encode(sessionId, Charsets.UTF_8.name()).replace("+", "%20")
        }
    }
}
