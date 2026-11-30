// Copyright 2026 The ThunderID Authors
// SPDX-License-Identifier: Apache-2.0

package dev.thunderid.compose.components.presentation.user

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.thunderid.android.IAMException
import dev.thunderid.android.Passkey
import dev.thunderid.android.R
import dev.thunderid.android.ThunderIDErrorCode
import dev.thunderid.android.auth.PasskeyClient
import dev.thunderid.compose.LocalThunderID
import dev.thunderid.compose.components.exposeTestTagsAsResourceIds
import dev.thunderid.compose.i18n.ThunderIDI18n
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The longest passkey name the server accepts. */
internal const val PASSKEY_NAME_MAX_LENGTH = 64

private const val MESSAGE_TIMEOUT_MS = 5000L

/** Resolves a passkeys i18n key and substitutes `{name}` placeholders in one call. */
internal fun ThunderIDI18n.passkeys(
    key: String,
    vararg values: Pair<String, Any>,
): String = values.fold(resolve("passkeys.$key")) { text, (name, value) -> text.replace("{$name}", value.toString()) }

/**
 * The passkeys i18n key for [error]: a cancelled prompt, an unsupported device, a refusal (403) or a
 * missing passkey (404) each have their own message, anything else [fallback].
 */
internal fun passkeyErrorKey(
    error: Throwable,
    fallback: String,
): String =
    when ((error as? IAMException)?.code) {
        ThunderIDErrorCode.PASSKEY_CANCELLED -> "error.cancelled"
        ThunderIDErrorCode.PASSKEY_NOT_SUPPORTED -> "error.unsupported"
        ThunderIDErrorCode.FORBIDDEN -> "error.forbidden"
        ThunderIDErrorCode.NOT_FOUND -> "error.not_found"
        else -> fallback
    }

/** The key for a failed save: the server refuses a name longer than it accepts, which is never shortened here. */
internal fun passkeySaveErrorKey(
    error: Throwable,
    name: String,
): String =
    if ((error as? IAMException)?.code == ThunderIDErrorCode.INVALID_INPUT && name.trim().length > PASSKEY_NAME_MAX_LENGTH) {
        "error.name_too_long"
    } else {
        passkeyErrorKey(error, "error.add")
    }

/** State passed to a custom UI given to [Passkeys]. Its actions apply the passkey rules, so the UI does not repeat them. */
@Stable
class PasskeysState {
    var passkeys by mutableStateOf<List<Passkey>>(emptyList())
        internal set
    var isLoading by mutableStateOf(false)
        internal set

    /** The device is creating a passkey. */
    var adding by mutableStateOf(false)
        internal set

    /** The device has created a passkey that is waiting for a name. */
    var naming by mutableStateOf(false)
        internal set
    var saving by mutableStateOf(false)
        internal set
    var removingPasskeyId by mutableStateOf<String?>(null)
        internal set
    var error by mutableStateOf<String?>(null)
        internal set
    var success by mutableStateOf<String?>(null)
        internal set

    internal var onAdd: () -> Unit = {}
    internal var onSave: (String) -> Unit = {}
    internal var onRemove: (String) -> Unit = {}
    internal var onRefresh: () -> Unit = {}

    /** Asks the device to create a passkey. */
    fun add() = onAdd()

    /** Saves the created passkey; an empty or blank [name] saves it without one. */
    fun save(name: String) = onSave(name)

    fun remove(passkeyId: String) = onRemove(passkeyId)

    fun refresh() = onRefresh()
}

/**
 * The signed-in user's passkeys, wired to `/users/me/passkeys` and the device's passkey provider
 * through Credential Manager. Lists them, adds one (the device creates it, then the user may name
 * it) and removes one after asking.
 *
 * The server decides the relying party a passkey belongs to, from the passkey step in this
 * application's sign-in flow, so a passkey added here signs the user in to this app. Android has no
 * call yet to tell the passkey provider about a removed passkey, so it stays in the provider until
 * the user deletes it there.
 *
 * Without [content], it renders [BasePasskeys]. With it, the custom UI receives a [PasskeysState].
 */
@Composable
fun Passkeys(
    modifier: Modifier = Modifier,
    title: String? = null,
    onAdd: ((Passkey) -> Unit)? = null,
    onRemove: ((String) -> Unit)? = null,
    content: (@Composable (PasskeysState) -> Unit)? = null,
) {
    val thunderState = LocalThunderID.current
    val client = thunderState.client
    val i18n = thunderState.i18n
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val passkeyClient = remember { PasskeyClient() }
    val state = remember { PasskeysState() }
    // The created credential and its session token, kept only until the registration is finished.
    var pending by remember { mutableStateOf<Pair<Map<String, String>, String>?>(null) }

    suspend fun load() {
        state.isLoading = true
        try {
            state.passkeys = client.getUserPasskeys().passkeys
        } catch (e: Exception) {
            state.error = i18n.passkeys(passkeyErrorKey(e, "error.load"))
        } finally {
            state.isLoading = false
        }
    }

    state.onRefresh = { scope.launch { load() } }
    state.onAdd = add@{
        if (state.adding || state.naming || state.saving) return@add
        state.error = null
        state.success = null
        scope.launch {
            state.adding = true
            try {
                val start = client.startUserPasskeyRegistration()
                val credential = passkeyClient.register(context, start.publicKeyCredentialCreationOptions.toString())
                pending = credential to start.sessionToken
                state.naming = true
            } catch (e: Exception) {
                state.error = i18n.passkeys(passkeyErrorKey(e, "error.add"))
            } finally {
                state.adding = false
            }
        }
    }
    state.onSave = save@{ name ->
        val (credential, sessionToken) = pending ?: return@save
        if (state.saving) return@save
        state.error = null
        scope.launch {
            state.saving = true
            try {
                val passkey = client.finishUserPasskeyRegistration(credential, sessionToken, name)
                state.success = i18n.passkeys("add.success")
                onAdd?.invoke(passkey)
                load()
            } catch (e: Exception) {
                // A registration can't be finished once it fails, so it is dropped and the error shown.
                state.error = i18n.passkeys(passkeySaveErrorKey(e, name))
            } finally {
                pending = null
                state.naming = false
                state.saving = false
            }
        }
    }
    state.onRemove = remove@{ passkeyId ->
        if (state.removingPasskeyId != null) return@remove
        state.error = null
        state.success = null
        scope.launch {
            state.removingPasskeyId = passkeyId
            try {
                client.deleteUserPasskey(passkeyId)
                state.success = i18n.passkeys("remove.success")
                onRemove?.invoke(passkeyId)
                load()
            } catch (e: Exception) {
                state.error = i18n.passkeys(passkeyErrorKey(e, "error.remove"))
            } finally {
                state.removingPasskeyId = null
            }
        }
    }

    LaunchedEffect(Unit) { load() }
    LaunchedEffect(state.success) {
        if (state.success != null) {
            delay(MESSAGE_TIMEOUT_MS)
            state.success = null
        }
    }
    LaunchedEffect(state.error) {
        if (state.error != null) {
            delay(MESSAGE_TIMEOUT_MS)
            state.error = null
        }
    }

    if (content != null) {
        Box(modifier = modifier) { content(state) }
    } else {
        BasePasskeys(
            passkeys = state.passkeys,
            loading = state.isLoading,
            adding = state.adding,
            naming = state.naming,
            saving = state.saving,
            removingPasskeyId = state.removingPasskeyId,
            error = state.error,
            success = state.success,
            onAdd = state::add,
            onSave = state::save,
            onRemove = state::remove,
            modifier = modifier,
            title = title,
        )
    }
}

/**
 * Styled passkeys list (Account Components design), drawn from what it is given; it makes no requests.
 * A card lists each passkey with a remove button, which asks first and warns about the last one; an
 * Add a passkey row starts [onAdd]; once [naming], a dialog asks for an optional name, and dismissing
 * it saves the passkey without one.
 *
 * [title] overrides the "Passkeys" heading; pass an empty string to omit it.
 */
@Composable
fun BasePasskeys(
    passkeys: List<Passkey>,
    loading: Boolean,
    adding: Boolean,
    naming: Boolean,
    saving: Boolean,
    removingPasskeyId: String?,
    error: String?,
    success: String?,
    onAdd: () -> Unit,
    onSave: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
) {
    val i18n = LocalThunderID.current.i18n
    var confirmRemove by remember { mutableStateOf<Passkey?>(null) }

    fun displayName(passkey: Passkey): String = passkey.name?.takeIf { it.isNotBlank() } ?: i18n.passkeys("unnamed")

    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp).exposeTestTagsAsResourceIds(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val heading = title ?: i18n.passkeys("heading")
        if (heading.isNotEmpty()) {
            Text(
                heading.uppercase(),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
        Text(
            i18n.passkeys("description"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
        )
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                when {
                    loading && passkeys.isEmpty() -> {
                        PasskeyMessageRow(i18n.passkeys("loading"))
                    }

                    passkeys.isEmpty() -> {
                        PasskeyMessageRow(i18n.passkeys("empty"))
                    }

                    else -> {
                        passkeys.forEachIndexed { index, passkey ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                )
                            }
                            PasskeyRow(
                                name = displayName(passkey),
                                removing = removingPasskeyId == passkey.id,
                                enabled = removingPasskeyId == null,
                                removeLabel = i18n.passkeys("remove.label", "name" to displayName(passkey)),
                                onRemove = { confirmRemove = passkey },
                            )
                        }
                    }
                }
            }
        }
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(enabled = !adding && !naming && !saving, onClick = onAdd)
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .testTag("thunderid-action-addPasskey"),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_plus),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    i18n.passkeys("add"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (adding || saving) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
        val message = error ?: success ?: if (adding) i18n.passkeys("add.waiting") else null
        if (message != null) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
        }
    }

    if (naming) {
        PasskeyNameDialog(i18n = i18n, saving = saving, onSave = onSave)
    }

    confirmRemove?.let { passkey ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            modifier = Modifier.exposeTestTagsAsResourceIds(),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_provider_passkey),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(i18n.passkeys("remove.confirm.heading")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(i18n.passkeys("remove.confirm.description", "name" to displayName(passkey)))
                    if (passkeys.size == 1) {
                        Text(i18n.passkeys("remove.confirm.last"), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = null
                        onRemove(passkey.id)
                    },
                    modifier = Modifier.testTag("thunderid-action-confirmRemovePasskey"),
                ) {
                    Text(i18n.passkeys("remove"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = null }) { Text(i18n.passkeys("cancel")) }
            },
        )
    }
}

@Composable
private fun PasskeyMessageRow(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
    )
}

@Composable
private fun PasskeyRow(
    name: String,
    removing: Boolean,
    enabled: Boolean,
    removeLabel: String,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_provider_passkey),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (removing) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                IconButton(onClick = onRemove, enabled = enabled, modifier = Modifier.testTag("thunderid-action-removePasskey")) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = removeLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/** Names the passkey the device just created. Skipping or dismissing saves it without a name, so none is left only on the device. */
@Composable
private fun PasskeyNameDialog(
    i18n: ThunderIDI18n,
    saving: Boolean,
    onSave: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!saving) onSave("") },
        modifier = Modifier.exposeTestTagsAsResourceIds(),
        icon = {
            Icon(
                painter = painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(i18n.passkeys("add.created.heading")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(i18n.passkeys("add.created.description"))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(i18n.passkeys("add.name.label")) },
                    placeholder = { Text(i18n.passkeys("add.name.placeholder")) },
                    supportingText = { Text("${name.length}/$PASSKEY_NAME_MAX_LENGTH") },
                    isError = name.trim().length > PASSKEY_NAME_MAX_LENGTH,
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth().testTag("thunderid-field-passkeyName"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name) },
                enabled = !saving && name.isNotBlank(),
                modifier = Modifier.testTag("thunderid-action-savePasskey"),
            ) { Text(i18n.passkeys("add.save")) }
        },
        dismissButton = {
            TextButton(
                onClick = { onSave("") },
                enabled = !saving,
                modifier = Modifier.testTag("thunderid-action-skipPasskeyName"),
            ) { Text(i18n.passkeys("add.skip")) }
        },
    )
}
