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
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import com.tortugapower.audiobookplayer.logic.ServerAddress
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.ui.screens.settings.connection.ConnectionFlowSheet
import com.tortugapower.audiobookplayer.viewmodel.ConnectionFlowMode
import com.tortugapower.audiobookplayer.viewmodel.ExternalServerViewModel
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The saved media servers, one section per integration, each with an add button. Adding a server
 * runs the connection flow ([ConnectionFlowSheet]); on success the sheet has already hidden itself
 * and the new server's library opens through [onServerClick]. Below a section's servers come the ones
 * saved to the user's BookPlayer account but not connected here: tapping one asks only for its password.
 *
 * @param initialAddServerType opens the add-server flow for that integration as soon as the screen
 *   appears — the "connect your server" prompt deep-links here for a synced-down book whose server
 *   isn't configured on this device.
 */
@Composable
fun MediaServersScreen(
    viewModel: ExternalServerViewModel,
    externalServerRepository: ExternalServerRepository,
    onBack: () -> Unit,
    onServerClick: (ExternalServerEntity) -> Unit,
    initialAddServerType: ExternalServiceType? = null,
    /**
     * A server was connected here (added, or signed in to from the account's list). True when that was handled (the
     * book a prompt sent the user here for plays), so its library doesn't open.
     */
    onServerConnected: suspend (ExternalServerEntity) -> Boolean = { false },
) {
    val scope = rememberCoroutineScope()
    val servers by viewModel.servers.collectAsState()
    val savedElsewhere by viewModel.savedElsewhere.collectAsState()
    var addServerType by remember { mutableStateOf<ExternalServiceType?>(null) }
    var restoring by remember { mutableStateOf<SavedIntegration?>(null) }
    var showServerInfo by remember { mutableStateOf<ExternalServerEntity?>(null) }
    var isEditing by remember { mutableStateOf(false) }
    // A removal waits for the user's yes: with sync on, it takes the server off every device
    var removing by remember { mutableStateOf<ServerRemoval?>(null) }
    val removalReachesAccount by viewModel.removalReachesAccount.collectAsState()

    LaunchedEffect(initialAddServerType) {
        if (initialAddServerType != null) addServerType = initialAddServerType
    }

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
                        saved = savedElsewhere.filter { it.type == type },
                        isEditing = isEditing,
                        onAddClick = { addServerType = type },
                        onDeleteClick = { removing = ServerRemoval.Connected(it) },
                        onServerClick = onServerClick,
                        onInfoClick = { showServerInfo = it },
                        onSavedClick = { restoring = it },
                        onSavedRemove = { removing = ServerRemoval.Saved(it) },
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
            onLogout = { removing = ServerRemoval.Connected(live) }
        )
    }

    removing?.let { removal ->
        RemoveServerDialog(
            name = when (removal) {
                is ServerRemoval.Connected -> removal.server.name
                is ServerRemoval.Saved -> ServerAddress.parse(removal.saved.url)?.displayAddress ?: removal.saved.url
            },
            // Only a server on the account is offered as saved, so removing one always reaches it
            reachesAccount = removal is ServerRemoval.Saved || removalReachesAccount,
            onConfirm = {
                when (removal) {
                    is ServerRemoval.Connected -> {
                        viewModel.deleteServer(removal.server)
                        if (showServerInfo?.id == removal.server.id) showServerInfo = null
                    }
                    is ServerRemoval.Saved -> viewModel.removeSaved(removal.saved)
                }
                removing = null
            },
            onDismiss = { removing = null },
        )
    }

    restoring?.let { saved ->
        ConnectionFlowSheet(
            type = saved.type,
            mode = ConnectionFlowMode.Restore(saved),
            externalServerRepository = externalServerRepository,
            onDismiss = { restoring = null },
            onSignedIn = { server ->
                restoring = null
                scope.launch { if (!onServerConnected(server)) onServerClick(server) }
            },
        )
    }

    addServerType?.let { type ->
        ConnectionFlowSheet(
            type = type,
            mode = ConnectionFlowMode.AddServer,
            externalServerRepository = externalServerRepository,
            onDismiss = { addServerType = null },
            onSignedIn = { server ->
                // The sheet has finished hiding by now, so presenting the library can't race it.
                addServerType = null
                scope.launch { if (!onServerConnected(server)) onServerClick(server) }
            },
        )
    }
}

@Composable
fun ServerTypeSection(
    type: ExternalServiceType,
    servers: List<ExternalServerEntity>,
    isEditing: Boolean,
    onAddClick: () -> Unit,
    onDeleteClick: (ExternalServerEntity) -> Unit,
    onServerClick: (ExternalServerEntity) -> Unit,
    onInfoClick: (ExternalServerEntity) -> Unit,
    saved: List<SavedIntegration> = emptyList(),
    onSavedClick: (SavedIntegration) -> Unit = {},
    onSavedRemove: (SavedIntegration) -> Unit = {},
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

        if (servers.isEmpty() && saved.isEmpty()) {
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
                        isEditing = isEditing,
                        onDeleteClick = { onDeleteClick(server) },
                        onClick = { onServerClick(server) },
                        onInfoClick = { onInfoClick(server) }
                    )
                }
                saved.forEach { entry ->
                    SavedServerItem(
                        saved = entry,
                        isEditing = isEditing,
                        onClick = { onSavedClick(entry) },
                        onRemoveClick = { onSavedRemove(entry) },
                    )
                }
            }
        }
    }
}

@Composable
fun ServerItem(
    server: ExternalServerEntity,
    isEditing: Boolean,
    onDeleteClick: () -> Unit,
    onClick: () -> Unit,
    onInfoClick: () -> Unit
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
                    text = server.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = server.username ?: stringResource(id = R.string.media_servers_anonymous_username),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(onClick = onInfoClick) {
                Icon(
                    Icons.Default.Info,
                    contentDescription = stringResource(id = R.string.media_servers_info_button_description),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        }
    }
}

/**
 * A server saved to the user's BookPlayer account but not connected here: signing in asks only for its password.
 * Removed in edit mode, it leaves the account, and so every device.
 */
@Composable
private fun SavedServerItem(saved: SavedIntegration, isEditing: Boolean, onClick: () -> Unit, onRemoveClick: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(id = R.string.media_servers_add_server_sign_in_button), onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isEditing) {
                IconButton(onClick = onRemoveClick) {
                    Icon(Icons.Default.RemoveCircle, contentDescription = stringResource(id = R.string.media_servers_delete_button_description), tint = MaterialTheme.colorScheme.error)
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    // The API keeps no name: the address names it until the server reports one at sign-in
                    text = ServerAddress.parse(saved.url)?.displayAddress ?: saved.url,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = saved.username ?: stringResource(id = R.string.media_servers_anonymous_username),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(id = R.string.media_servers_saved_sign_in_again),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.width(16.dp))

            // Decorative: the row's text says it needs a sign-in
            Icon(
                Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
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

/** A removal the user is asked to confirm: a server connected here, or one saved only to the account */
private sealed interface ServerRemoval {
    data class Connected(val server: ExternalServerEntity) : ServerRemoval
    data class Saved(val saved: SavedIntegration) : ServerRemoval
}

/**
 * Asks before a server is removed. With sync on, the removal leaves the BookPlayer account too, and with it every
 * other device, which then needs the password and header values to connect again.
 */
@Composable
private fun RemoveServerDialog(name: String, reachesAccount: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.media_servers_remove_title, name)) },
        text = {
            Text(
                stringResource(
                    if (reachesAccount) R.string.media_servers_remove_synced_message else R.string.media_servers_remove_message
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.common_remove), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
