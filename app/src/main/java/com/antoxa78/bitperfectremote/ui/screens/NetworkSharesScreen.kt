package com.antoxa78.bitperfectremote.ui.screens

import androidx.activity.compose.BackHandler
import kotlinx.coroutines.CancellationException
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.antoxa78.bitperfectremote.data.BrowseEntry
import com.antoxa78.bitperfectremote.data.MpdCommandException
import com.antoxa78.bitperfectremote.ui.ActionBarButtonHeight
import com.antoxa78.bitperfectremote.ui.ActionBarButtonLabel
import com.antoxa78.bitperfectremote.ui.ActionBarButtonPadding
import com.antoxa78.bitperfectremote.ui.PlayerViewModel
import com.antoxa78.bitperfectremote.ui.browseEntryIcon
import com.antoxa78.bitperfectremote.ui.onSurfaceAccentColor
import com.antoxa78.bitperfectremote.ui.smbHost
import com.antoxa78.bitperfectremote.ui.smbLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun normalizePath(path: String): String {
    val trimmed = path.trim()
    if (trimmed.endsWith("://")) return trimmed
    return trimmed.trimEnd('/')
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun NetworkSharesScreen(viewModel: PlayerViewModel, onBack: () -> Unit) {
    val libraryClient = viewModel.libraryClient

    val pathHistory = remember { mutableStateListOf("") }
    val currentPath = pathHistory.lastOrNull() ?: ""

    var entries by remember { mutableStateOf<List<BrowseEntry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    // File/folder currently being queued, so only that row shows a spinner.
    var addingFile by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var selectedForDialog by remember { mutableStateOf<BrowseEntry?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }

    val scope = rememberCoroutineScope()
    val isConnected by viewModel.isConnected.collectAsState()

    fun navigateUp() {
        if (pathHistory.size > 1) {
            pathHistory.removeAt(pathHistory.size - 1)
        } else {
            onBack()
        }
    }

    fun openFolder(path: String) {
        val normalized = normalizePath(path)
        if (normalized != currentPath) {
            pathHistory.add(normalized)
        }
    }

    // Applies the [Replace All] / [Add To Playlist] bottom-bar actions to the
    // currently viewed folder. The share root has no folder to queue, so we
    // guide the user to open one first.
    fun queueCurrentFolder(replace: Boolean) {
        if (currentPath.isEmpty()) {
            snackbarMessage = "Open a folder first"
            return
        }
        scope.launch {
            isBusy = true
            try {
                libraryClient.loadFolderToQueue(currentPath, replace)
                snackbarMessage = if (replace) "Replaced playlist" else "Added to playlist"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbarMessage = "Failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                isBusy = false
            }
        }
    }

    BackHandler { navigateUp() }

    LaunchedEffect(currentPath, reloadTick, isConnected) {
        if (!isConnected) return@LaunchedEffect
        isLoading = true
        loadError = null
        try {
            viewModel.ensureBrowserConnected()
            val loaded = libraryClient.lsinfo(currentPath)
            entries = if (currentPath.isEmpty()) {
                // Only the shared folders the player exposes, not local storage.
                loaded.filter { it.file.contains("://") }
            } else {
                loaded
            }
            loadError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: MpdCommandException) {
            // The server refused the listing: it is connected, so show the reason as-is
            // instead of treating this as a lost connection.
            entries = emptyList()
            loadError = e.reason
        } catch (e: Exception) {
            if (e is java.io.IOException || e.message?.contains("Not connected", true) == true) {
                scope.launch {
                    if (viewModel.reconnectBrowser()) {
                        reloadTick++
                    }
                }
            }
            entries = emptyList()
            loadError = e.message ?: "Failed to list directory"
        }
        isLoading = false
    }

    LaunchedEffect(snackbarMessage) {
        if (snackbarMessage != null) {
            delay(2500)
            snackbarMessage = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (currentPath.isEmpty()) "Network Shares" else smbLabel(currentPath),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (currentPath.isNotEmpty()) {
                            Text(
                                text = currentPath,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { navigateUp() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (isConnected) {
                        IconButton(onClick = { reloadTick++ }, enabled = !isLoading) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (isConnected) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 8.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // The three actions share one fixed height and an equal share of
                        // the row, so the bar keeps the same size in both browser menus
                        // and at every folder level. Going up one folder level is handled
                        // by the top-bar back arrow and the system back button.
                        OutlinedButton(
                            onClick = onBack,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = onSurfaceAccentColor()
                            ),
                            contentPadding = ActionBarButtonPadding,
                            modifier = Modifier
                                .weight(1f)
                                .height(ActionBarButtonHeight)
                        ) {
                            ActionBarButtonLabel("Player")
                        }
                        FilledTonalButton(
                            onClick = { queueCurrentFolder(replace = true) },
                            enabled = !isBusy && addingFile == null && currentPath.isNotEmpty(),
                            contentPadding = ActionBarButtonPadding,
                            modifier = Modifier
                                .weight(1f)
                                .height(ActionBarButtonHeight)
                        ) {
                            ActionBarButtonLabel("Replace All")
                        }
                        Button(
                            onClick = { queueCurrentFolder(replace = false) },
                            enabled = !isBusy && addingFile == null && currentPath.isNotEmpty(),
                            contentPadding = ActionBarButtonPadding,
                            modifier = Modifier
                                .weight(1f)
                                .height(ActionBarButtonHeight)
                        ) {
                            ActionBarButtonLabel("Add to Playlist")
                        }
                    }
                }
            }
        }
    ) { paddingValues ->
        Box(modifier = Modifier.padding(paddingValues).fillMaxSize()) {
            when {
                !isConnected -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.WifiOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Not connected to MPD server.\nWaiting for reconnection...",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(onClick = onBack) {
                            Text("Back to Player")
                        }
                    }
                }
                isLoading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = onSurfaceAccentColor()
                    )
                }
                loadError != null -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Failed to browse:\n${loadError}",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(onClick = { reloadTick++ }) {
                            Text("Retry")
                        }
                    }
                }
                entries.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.FolderOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "No network shares available.\n\nAdd shares in the Bitperfect player's\n'Network Shares' menu, then refresh.",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row {
                            OutlinedButton(
                                onClick = onBack,
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = onSurfaceAccentColor()
                                )
                            ) {
                                Icon(Icons.Default.PlayCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Player")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(onClick = { reloadTick++ }) {
                                Text("Refresh")
                            }
                        }
                    }
                }
                else -> {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(entries) { entry ->
                            ListItem(
                                headlineContent = {
                                    Text(
                                        // At the root level each entry is a share mount point;
                                        // show the share name with the server host (hostname or
                                        // IP) as supporting text. Inside a share, show the
                                        // folder/file name as usual.
                                        text = if (entry.isDirectory) entry.title.ifBlank { smbLabel(entry.file) } else entry.title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                supportingContent = {
                                    if (currentPath.isEmpty()) {
                                        Text(
                                            text = smbHost(entry.file),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                leadingContent = {
                                    Icon(
                                        imageVector = browseEntryIcon(entry),
                                        contentDescription = null,
                                        tint = if (entry.isDirectory) onSurfaceAccentColor() else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                trailingContent = {
                                    if (!entry.isDirectory) {
                                        IconButton(onClick = {
                                            scope.launch {
                                                addingFile = entry.file
                                                try {
                                                    libraryClient.addUri(entry.file, entry.isStoredPlaylist)
                                                    snackbarMessage = "Added to queue"
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    snackbarMessage = "Add failed: ${e.message ?: e.javaClass.simpleName}"
                                                } finally {
                                                    addingFile = null
                                                }
                                            }
                                        }) {
                                            if (addingFile == entry.file) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                    color = onSurfaceAccentColor()
                                                )
                                            } else {
                                                Icon(Icons.Default.Add, contentDescription = "Add to Queue")
                                            }
                                        }
                                    } else {
                                        Icon(Icons.Default.ChevronRight, contentDescription = null)
                                    }
                                },
                                modifier = Modifier.combinedClickable(
                                    onClick = {
                                        if (entry.isDirectory) {
                                            openFolder(entry.file)
                                        } else {
                                            scope.launch {
                                                addingFile = entry.file
                                                try {
                                                    libraryClient.loadFolderToQueue(entry.file, replace = true, storedPlaylist = entry.isStoredPlaylist)
                                                    snackbarMessage = "Playing ${entry.title}"
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    snackbarMessage = "Failed: ${e.message ?: e.javaClass.simpleName}"
                                                } finally {
                                                    addingFile = null
                                                }
                                            }
                                        }
                                    },
                                    onLongClick = {
                                        selectedForDialog = entry
                                    }
                                )
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }

            selectedForDialog?.let { folder ->
                AlertDialog(
                    onDismissRequest = { selectedForDialog = null },
                    shape = RoundedCornerShape(28.dp),
                    icon = {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(56.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.FolderSpecial,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    },
                    title = {
                        Text(
                            text = folder.title,
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    text = {
                        Text(
                            text = "Choose how to queue this item:",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    confirmButton = {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        addingFile = folder.file
                                        try {
                                            libraryClient.loadFolderToQueue(folder.file, replace = false, storedPlaylist = folder.isStoredPlaylist)
                                            snackbarMessage = "Added to playlist"
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            snackbarMessage = "Failed: ${e.message ?: e.javaClass.simpleName}"
                                        } finally {
                                            addingFile = null
                                        }
                                    }
                                    selectedForDialog = null
                                },
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Add to Playlist", style = MaterialTheme.typography.labelLarge)
                            }

                            FilledTonalButton(
                                onClick = {
                                    scope.launch {
                                        addingFile = folder.file
                                        try {
                                            libraryClient.loadFolderToQueue(folder.file, replace = true, storedPlaylist = folder.isStoredPlaylist)
                                            snackbarMessage = "Replaced playlist"
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            snackbarMessage = "Failed: ${e.message ?: e.javaClass.simpleName}"
                                        } finally {
                                            addingFile = null
                                        }
                                    }
                                    selectedForDialog = null
                                },
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.QueuePlayNext, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Replace Playlist", style = MaterialTheme.typography.labelLarge)
                            }

                            TextButton(
                                onClick = { selectedForDialog = null },
                                modifier = Modifier.fillMaxWidth().height(40.dp)
                            ) {
                                Text("Cancel", color = MaterialTheme.colorScheme.outline)
                            }
                        }
                    }
                )
            }

            snackbarMessage?.let { message ->
                Snackbar(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                ) {
                    Text(message)
                }
            }

            if (addingFile != null || isBusy) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.align(Alignment.Center).padding(24.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = onSurfaceAccentColor()
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = "Adding files to player...\nThis can take a while for large folders.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}
