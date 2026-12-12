package com.tortugapower.audiobookplayer.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import com.tortugapower.audiobookplayer.logic.ServerAddress
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.ui.screens.settings.connection.ConnectionFlowSheet
import com.tortugapower.audiobookplayer.viewmodel.ConnectionFlowMode

/** Whether the user's BookPlayer account has the server a [MissingServerPrompt] is about */
private sealed interface SavedLookup {
    data object Checking : SavedLookup
    data class Found(val saved: SavedIntegration) : SavedLookup
    data object NotFound : SavedLookup
}

/**
 * The prompt for a streamed book whose server isn't set up on this device ([missing], from a play attempt). It first
 * looks for the server another device saved to the user's BookPlayer account for the book's hostId (IntegrationSync):
 * - found, it says so and Sign In opens only the sign-in sheet, which connects to the saved address by itself and asks
 *   for the password; signed in, [onSignedIn] gets the prompt, to play the book;
 * - not found (or the API can't say), Connect opens the full add-server flow ([onConnectNew]).
 */
@Composable
fun MissingServerPrompt(
    missing: ExternalServiceUtils.MissingServer?,
    externalServerRepository: ExternalServerRepository,
    /** Finds the saved connection for a hostId, or null when there's none (or the API can't say) */
    findSaved: suspend (hostId: String, type: ExternalServiceType) -> SavedIntegration?,
    onDismiss: () -> Unit,
    /** The prompt was answered by connecting its server, from the full flow: [MissingServer] is kept to play the book */
    onConnectNew: (ExternalServiceUtils.MissingServer) -> Unit,
    /** Signed in to the saved server from the prompt */
    onSignedIn: (ExternalServiceUtils.MissingServer) -> Unit,
) {
    // Outlives the dialog: the dialog closes as the sign-in sheet opens
    var restoring by remember { mutableStateOf<Pair<SavedIntegration, ExternalServiceUtils.MissingServer>?>(null) }

    if (missing != null) {
        // Cancelled with the dialog
        val lookup by produceState<SavedLookup>(SavedLookup.Checking, missing) {
            value = missing.hostId?.let { findSaved(it, missing.type) }?.let { SavedLookup.Found(it) } ?: SavedLookup.NotFound
        }
        val providerName = when (missing.type) {
            ExternalServiceType.JELLYFIN -> "Jellyfin"
            ExternalServiceType.AUDIOBOOKSHELF -> "Audiobookshelf"
        }
        val found = (lookup as? SavedLookup.Found)?.saved
        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text(
                    if (found != null) stringResource(id = R.string.external_server_sign_in_title, providerName)
                    else stringResource(id = R.string.external_server_missing_title)
                )
            },
            text = {
                when (val current = lookup) {
                    SavedLookup.Checking -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // Decorative: the text says what's happening
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(id = R.string.external_server_checking_account))
                    }
                    is SavedLookup.Found -> Text(
                        stringResource(
                            id = R.string.external_server_sign_in_message,
                            providerName,
                            ServerAddress.parse(current.saved.url)?.displayAddress ?: current.saved.url,
                        )
                    )
                    SavedLookup.NotFound -> Text(
                        missing.address?.let { stringResource(id = R.string.external_server_missing_message_address, providerName, it) }
                            ?: stringResource(id = R.string.external_server_missing_message, providerName)
                    )
                }
            },
            confirmButton = {
                if (found != null) {
                    TextButton(onClick = {
                        onDismiss()
                        restoring = found to missing
                    }) {
                        Text(stringResource(id = R.string.media_servers_add_server_sign_in_button))
                    }
                } else {
                    TextButton(
                        enabled = lookup == SavedLookup.NotFound,
                        onClick = {
                            onDismiss()
                            onConnectNew(missing)
                        },
                    ) {
                        Text(stringResource(id = R.string.external_server_missing_connect))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(id = R.string.common_cancel))
                }
            }
        )
    }

    restoring?.let { (saved, prompt) ->
        ConnectionFlowSheet(
            type = saved.type,
            mode = ConnectionFlowMode.Restore(saved),
            externalServerRepository = externalServerRepository,
            onDismiss = { restoring = null },
            onSignedIn = {
                restoring = null
                onSignedIn(prompt)
            },
        )
    }
}
