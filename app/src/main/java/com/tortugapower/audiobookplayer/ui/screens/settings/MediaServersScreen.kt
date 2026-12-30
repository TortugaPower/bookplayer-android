@file:OptIn(ExperimentalMaterial3Api::class)

package com.tortugapower.audiobookplayer.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.ui.screens.settings.connection.ConnectionFlowSheet
import com.tortugapower.audiobookplayer.viewmodel.ConnectionFlowMode
import com.tortugapower.audiobookplayer.viewmodel.ExternalServerViewModel
import java.util.Locale

/**
 * The media servers, one section per integration, each with an add button: the saved ones, then the account's
 * others, to sign in to. Adding a server or signing in to one runs the connection flow ([ConnectionFlowSheet]); on
 * success the sheet has already hidden itself and the server's library opens through [onServerClick].
 */
@Composable
fun MediaServersScreen(
    viewModel: ExternalServerViewModel,
    externalServerRepository: ExternalServerRepository,
    onBack: () -> Unit,
    onServerClick: (ExternalServerEntity) -> Unit,
) {
    val servers by viewModel.servers.collectAsState()
    val offered by viewModel.offered.collectAsState()
    val addressOf by viewModel.addressOf.collectAsState()
    var connecting by remember { mutableStateOf<Pair<ExternalServiceType, ConnectionFlowMode>?>(null) }
    var removing by remember { mutableStateOf<ExternalServerEntity?>(null) }
    var showServerInfo by remember { mutableStateOf<ExternalServerEntity?>(null) }
    var isEditing by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(id = R.string.media_servers_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(id = R.string.common_close))
                    }
                },
                actions = {
                    if (isEditing) {
                        TextButton(onClick = { isEditing = false }) {
                            Text(stringResource(id = R.string.common_done))
                        }
                    } else {
                        IconButton(onClick = { isEditing = true }) {
                            Icon(Icons.Default.Edit, contentDescription = stringResource(id = R.string.media_servers_edit_button_description))
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            ExternalServiceType.values().forEach { type ->
                item {
                    ServerTypeSection(
                        type = type,
                        servers = servers.filter { it.type == type },
                        offered = offered.filter { it.type == type },
                        addressOf = addressOf,
                        isEditing = isEditing,
                        onAddClick = { connecting = type to ConnectionFlowMode.AddServer },
                        onDeleteClick = { removing = it },
                        onServerClick = onServerClick,
                        onSignInClick = { connecting = type to ConnectionFlowMode.Reauth(it) },
                        onInfoClick = { showServerInfo = it }
                    )
                }
            }
        }
    }

    showServerInfo?.let { info ->
        // Keep the sheet on the live row so a rename shows immediately.
        val live = servers.find { it.id == info.id } ?: info
        ServerInfoSheet(
            server = live,
            onDismiss = { showServerInfo = null },
            onRename = { name -> viewModel.renameServer(live, name) },
            onLogout = { removing = live }
        )
    }

    removing?.let { server ->
        RemoveServerDialog(
            server = server,
            address = addressOf(server),
            everywhere = viewModel.removesEverywhere(server),
            onRemove = {
                viewModel.removeServer(server)
                removing = null
                showServerInfo = null
            },
            onDismiss = { removing = null }
        )
    }

    connecting?.let { (type, mode) ->
        ConnectionFlowSheet(
            type = type,
            mode = mode,
            externalServerRepository = externalServerRepository,
            onDismiss = { connecting = null },
            onSignedIn = { server ->
                // The sheet has finished hiding by now, so presenting the library can't race it.
                connecting = null
                onServerClick(server)
            },
        )
    }
}

@Composable
fun ServerTypeSection(
    type: ExternalServiceType,
    servers: List<ExternalServerEntity>,
    offered: List<ExternalServerEntity>,
    addressOf: (ExternalServerEntity) -> String?,
    isEditing: Boolean,
    onAddClick: () -> Unit,
    onDeleteClick: (ExternalServerEntity) -> Unit,
    onServerClick: (ExternalServerEntity) -> Unit,
    onSignInClick: (ExternalServerEntity) -> Unit,
    onInfoClick: (ExternalServerEntity) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = type.name.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            IconButton(onClick = onAddClick) {
                Icon(
                    Icons.Default.AddCircle,
                    contentDescription = stringResource(id = R.string.media_servers_add_button_description),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (servers.isEmpty() && offered.isEmpty()) {
            Text(
                text = stringResource(id = R.string.media_servers_no_servers_added),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.padding(vertical = 8.dp)
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                servers.forEach { server ->
                    ServerItem(
                        server = server,
                        address = addressOf(server),
                        isEditing = isEditing,
                        onDeleteClick = { onDeleteClick(server) },
                        onClick = { onServerClick(server) },
                        onInfoClick = { onInfoClick(server) }
                    )
                }
                offered.forEach { server ->
                    ServerItem(
                        server = server,
                        address = addressOf(server),
                        isEditing = isEditing,
                        onDeleteClick = { onDeleteClick(server) },
                        onClick = { onSignInClick(server) },
                        onInfoClick = null
                    )
                }
            }
        }
    }
}

/** One server's row, with its [address] when it needs one. Without [onInfoClick] it isn't signed in to here, and says Sign In instead. */
@Composable
fun ServerItem(
    server: ExternalServerEntity,
    address: String?,
    isEditing: Boolean,
    onDeleteClick: () -> Unit,
    onClick: () -> Unit,
    onInfoClick: (() -> Unit)?
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isEditing) {
                IconButton(onClick = onDeleteClick) {
                    Icon(Icons.Default.RemoveCircle, contentDescription = stringResource(id = R.string.media_servers_delete_button_description), tint = MaterialTheme.colorScheme.error)
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = server.name.ifBlank { server.url },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                if (address != null) {
                    Text(text = address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    text = server.username ?: stringResource(id = R.string.media_servers_anonymous_username),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (onInfoClick != null) {
                IconButton(onClick = onInfoClick) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = stringResource(id = R.string.media_servers_info_button_description),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            } else {
                Text(
                    text = stringResource(id = R.string.media_servers_add_server_sign_in_button),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/**
 * Read-only connection details, as on iOS: Server (name, URL), Login (username), the custom headers in
 * full, and Log out — which is deletion. The one thing that can be edited here is the display name
 * ([onRename]); address, account and headers change only through the connection flow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerInfoSheet(
    server: ExternalServerEntity,
    onDismiss: () -> Unit,
    onRename: ((String) -> Unit)? = null,
    onLogout: (() -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showRename by remember { mutableStateOf(false) }

    if (showRename && onRename != null) {
        RenameConnectionDialog(
            currentName = server.name,
            onDismiss = { showRename = false },
            onSave = { name ->
                onRename(name)
                showRename = false
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(id = R.string.common_close), color = MaterialTheme.colorScheme.primary)
                }
                
                Text(
                    text = stringResource(id = R.string.media_servers_connection_details_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                
                Spacer(modifier = Modifier.width(64.dp))
            }

            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                // Server Details Section
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        text = stringResource(id = R.string.media_servers_server_section_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (onRename != null) Modifier.clickable { showRename = true } else Modifier),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(id = R.string.media_servers_name_label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(server.name, fontWeight = FontWeight.Medium)
                                    if (onRename != null) {
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Icon(
                                            Icons.Default.Edit,
                                            contentDescription = stringResource(id = R.string.media_servers_rename_connection),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(thickness = 0.5.dp)
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(stringResource(id = R.string.media_servers_url_label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(server.url, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Text(
                        text = stringResource(id = R.string.media_servers_login_section_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(stringResource(id = R.string.media_servers_username_label), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(server.username ?: stringResource(id = R.string.media_servers_anonymous_username), fontWeight = FontWeight.Medium)
                            }
                        }
                    }

                    if (!server.customHeaders.isNullOrEmpty()) {
                        Text(
                            text = stringResource(id = R.string.media_servers_custom_headers_section_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                server.customHeaders!!.forEach { (key, value) ->
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(key, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(value, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }

                    if (onLogout != null) {
                        // Signing out is deletion, as on iOS: the connection this screen describes no
                        // longer exists afterwards, so the presenter dismisses the sheet.
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            TextButton(onClick = onLogout, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(id = R.string.common_logout), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Asks before a server is removed, from the account's other devices too when [everywhere] */
@Composable
fun RemoveServerDialog(
    server: ExternalServerEntity,
    address: String?,
    everywhere: Boolean,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(id = R.string.media_servers_remove_title, address ?: server.name.ifBlank { server.url })) },
        text = {
            Text(stringResource(id = if (everywhere) R.string.media_servers_remove_message_everywhere else R.string.media_servers_remove_message))
        },
        confirmButton = {
            TextButton(onClick = onRemove) {
                Text(stringResource(id = R.string.common_remove), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(id = R.string.common_cancel)) }
        }
    )
}

/** Renames a saved connection. Save is enabled only for a non-blank name that differs from the current one. */
@Composable
private fun RenameConnectionDialog(currentName: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(currentName) }
    val canSave = name.isNotBlank() && name.trim() != currentName
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(id = R.string.media_servers_rename_connection)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(id = R.string.media_servers_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim()) }, enabled = canSave) { Text(stringResource(id = R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(id = R.string.common_cancel)) }
        }
    )
}
