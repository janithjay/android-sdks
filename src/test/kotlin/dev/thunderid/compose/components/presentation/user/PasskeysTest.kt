// Copyright 2026 The ThunderID Authors
// SPDX-License-Identifier: Apache-2.0

package dev.thunderid.compose.components.presentation.user

import dev.thunderid.android.IAMException
import dev.thunderid.android.ThunderIDErrorCode
import dev.thunderid.compose.i18n.DefaultStrings
import dev.thunderid.compose.i18n.ThunderIDI18n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PasskeysTest {
    private fun error(code: ThunderIDErrorCode) = IAMException(code, "failed")

    @Test
    fun `a cancelled prompt has its own message, apart from a server refusal`() {
        assertEquals("error.cancelled", passkeyErrorKey(error(ThunderIDErrorCode.PASSKEY_CANCELLED), "error.add"))
        assertEquals("error.forbidden", passkeyErrorKey(error(ThunderIDErrorCode.FORBIDDEN), "error.add"))
        assertEquals("error.not_found", passkeyErrorKey(error(ThunderIDErrorCode.NOT_FOUND), "error.remove"))
        assertEquals("error.unsupported", passkeyErrorKey(error(ThunderIDErrorCode.PASSKEY_NOT_SUPPORTED), "error.add"))
    }

    @Test
    fun `any other failure uses the fallback`() {
        assertEquals("error.add", passkeyErrorKey(error(ThunderIDErrorCode.SERVER_ERROR), "error.add"))
        assertEquals("error.load", passkeyErrorKey(IllegalStateException("boom"), "error.load"))
    }

    @Test
    fun `a refused save of a name over the limit says the name is too long`() {
        val long = "x".repeat(PASSKEY_NAME_MAX_LENGTH + 1)
        assertEquals("error.name_too_long", passkeySaveErrorKey(error(ThunderIDErrorCode.INVALID_INPUT), long))
        assertEquals("error.add", passkeySaveErrorKey(error(ThunderIDErrorCode.INVALID_INPUT), "Phone"))
        assertEquals("error.add", passkeySaveErrorKey(error(ThunderIDErrorCode.INVALID_INPUT), "  Phone  "))
    }

    @Test
    fun `every message key the component resolves has an English default`() {
        val keys =
            listOf(
                "heading",
                "description",
                "loading",
                "empty",
                "unnamed",
                "add",
                "add.waiting",
                "add.created.heading",
                "add.created.description",
                "add.name.label",
                "add.name.placeholder",
                "add.skip",
                "add.save",
                "add.success",
                "cancel",
                "remove",
                "remove.label",
                "remove.confirm.heading",
                "remove.confirm.description",
                "remove.confirm.last",
                "remove.success",
                "error.load",
                "error.add",
                "error.remove",
                "error.cancelled",
                "error.unsupported",
                "error.name_too_long",
                "error.forbidden",
                "error.not_found",
            )
        keys.forEach { assertTrue("missing passkeys.$it", DefaultStrings.all.containsKey("passkeys.$it")) }
    }

    @Test
    fun `placeholders are substituted`() {
        assertEquals(
            "You won't be able to sign in with Work phone anymore.",
            ThunderIDI18n().passkeys("remove.confirm.description", "name" to "Work phone"),
        )
    }
}
