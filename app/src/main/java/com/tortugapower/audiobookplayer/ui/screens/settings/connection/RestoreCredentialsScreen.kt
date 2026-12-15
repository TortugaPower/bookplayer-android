package com.tortugapower.audiobookplayer.ui.screens.settings.connection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.viewmodel.ConnectionFlowUiState
import kotlinx.coroutines.delay

/**
 * A restore whose server has custom headers (iOS `SavedServerSignInView`'s credentials step). The account keeps their
 * names only, and the server can't be reached without their values: this asks for them along with the password, then
 * connects and signs in. The password is optional: without it the flow goes on from the step the server offers.
 */
@Composable
fun RestoreCredentialsScreen(
    state: ConnectionFlowUiState,
    onCancel: () -> Unit,
    onHeaderChanged: (id: Long, key: String, value: String) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onPasswordChanged: (String) -> Unit,
    onSignIn: () -> Unit,
) {
    val asked = state.headers.filter { it.key in state.headersToAsk }
    val firstHeaderFocus = remember { FocusRequester() }
    val usernameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        // The header values come first; a beat after the sheet lands, so the keyboard doesn't fight it
        delay(100)
        if (asked.isNotEmpty()) firstHeaderFocus.requestFocus()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            FlowHeader(title = integrationDisplayName(state.type), navigation = FlowNavigation.CANCEL, onNavigate = onCancel)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowSectionLabel(stringResource(R.string.media_servers_add_server_custom_headers_label))
                    FlowCard {
                        asked.forEachIndexed { index, entry ->
                            TextField(
                                value = entry.value,
                                onValueChange = { onHeaderChanged(entry.id, entry.key, it) },
                                // The header's name labels its field, for TalkBack too
                                label = { Text(entry.key) },
                                placeholder = { Text(stringResource(R.string.media_servers_add_server_header_value_placeholder)) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (index == 0) Modifier.focusRequester(firstHeaderFocus) else Modifier),
                                colors = transparentFieldColors(),
                                // Often a proxy's credentials
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                enabled = !state.isLoading,
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Next,
                                ),
                            )
                            if (index < asked.size - 1) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp), thickness = 0.5.dp)
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.media_servers_restore_headers_footer),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowSectionLabel(stringResource(R.string.media_servers_login_section_title))
                    FlowCard {
                        TextField(
                            value = state.username,
                            onValueChange = onUsernameChanged,
                            placeholder = { Text(stringResource(R.string.media_servers_add_server_username_placeholder)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(usernameFocus)
                                .semantics { contentType = ContentType.Username },
                            colors = transparentFieldColors(),
                            singleLine = true,
                            enabled = !state.isLoading,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next,
                            ),
                            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                        )
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp), thickness = 0.5.dp)
                        TextField(
                            value = state.password,
                            onValueChange = onPasswordChanged,
                            placeholder = { Text(stringResource(R.string.media_servers_add_server_password_placeholder)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(passwordFocus)
                                .semantics { contentType = ContentType.Password },
                            colors = transparentFieldColors(),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            enabled = !state.isLoading,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (state.canRestoreSignIn) onSignIn() }),
                        )
                    }
                }

                FlowPrimaryButton(
                    title = stringResource(R.string.media_servers_add_server_sign_in_button),
                    enabled = state.canRestoreSignIn,
                    onClick = onSignIn,
                )

                Spacer(modifier = Modifier.height(24.dp))
            }
        }

        if (state.isLoading) FlowLoadingOverlay()
    }
}
