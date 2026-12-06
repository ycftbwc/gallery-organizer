package com.galleryorg.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galleryorg.app.data.AiEngineMode
import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.GeminiModels
import com.galleryorg.app.data.OrganizerProgress
import com.galleryorg.app.storage.StorageVolumeRoot
import java.io.File
import kotlin.math.roundToInt

private enum class FolderPickerTarget {
    INPUT,
    OUTPUT
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryOrganizerScreen(
    viewModel: OrganizerViewModel,
    onExitApp: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshStoragePermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val inputDirLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.setInputDirectory(uri)
        }
    }

    val outputDirLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.setOutputDirectory(uri)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshStoragePermission()
        viewModel.startOrganizing()
    }

    val enableNotifOnlyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshStoragePermission()
    }

    var directPickerTarget by remember { mutableStateOf<FolderPickerTarget?>(null) }

    directPickerTarget?.let { target ->
        val roots = remember(uiState.hasAllFilesAccess) { viewModel.getStorageRoots() }
        val initialUri = if (target == FolderPickerTarget.INPUT) uiState.inputTreeUri else uiState.outputTreeUri
        val initialPath = remember(initialUri, roots) {
            val parsed = initialUri?.let { Uri.parse(it) }
            val filePath = if (parsed?.scheme == "file") parsed.path else null
            if (filePath != null && File(filePath).isDirectory) {
                filePath
            } else {
                roots.firstOrNull()?.path ?: "/storage/emulated/0"
            }
        }
        DirectFolderPickerDialog(
            title = if (target == FolderPickerTarget.INPUT) {
                "Select Input Folder"
            } else {
                "Select Organized Output Folder"
            },
            roots = roots,
            initialPath = initialPath,
            listSubdirectories = viewModel::listSubdirectories,
            countImagesInDir = viewModel::countImagesInDir,
            createSubdirectory = viewModel::createSubdirectory,
            onDismiss = { directPickerTarget = null },
            onFolderSelected = { chosenPath ->
                if (target == FolderPickerTarget.INPUT) {
                    viewModel.setInputDirectoryPath(chosenPath)
                } else {
                    viewModel.setOutputDirectoryPath(chosenPath)
                }
                directPickerTarget = null
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Gallery Organizer") },
                actions = {
                    IconButton(onClick = onExitApp) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = "Exit App"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (val progress = uiState.progress) {
                is OrganizerProgress.Idle,
                is OrganizerProgress.Error -> {
                    if (progress is OrganizerProgress.Error) {
                        ErrorBannerCard(
                            message = progress.message,
                            logs = progress.logs,
                            onDismiss = { viewModel.resetToIdle() },
                            onExitApp = onExitApp
                        )
                    }

                    EngineSelectorCard(
                        engineMode = uiState.engineMode,
                        onEngineModeChange = viewModel::updateEngineMode
                    )

                    if (uiState.engineMode == AiEngineMode.LOCAL_FAST) {
                        LocalModelCard(
                            modelReady = uiState.localModelReady,
                            cachedSizeMb = uiState.localModelSizeMb,
                            isDownloading = uiState.isDownloadingLocalModel,
                            statusText = uiState.localModelStatusText,
                            onDownloadClick = viewModel::downloadLocalModel,
                            onClearClick = viewModel::clearLocalModel
                        )
                    } else {
                        ApiKeyCard(
                            apiKey = uiState.apiKey,
                            onApiKeyChange = viewModel::updateApiKey
                        )

                        ModelAndBatchCard(
                            selectedModel = uiState.selectedModel,
                            onModelSelected = viewModel::updateSelectedModel,
                            batchSize = uiState.batchSize,
                            onBatchSizeChange = viewModel::updateBatchSize
                        )
                    }

                    DirectoryPickerCard(
                        title = "Input Directory (Source Photos)",
                        dirLabel = uiState.inputDirLabel,
                        onPickDirectory = {
                            if (uiState.hasAllFilesAccess) {
                                directPickerTarget = FolderPickerTarget.INPUT
                            } else {
                                inputDirLauncher.launch(null)
                            }
                        }
                    )

                    DirectoryPickerCard(
                        title = "Organized Photos Directory (Output)",
                        dirLabel = uiState.outputDirLabel,
                        onPickDirectory = {
                            if (uiState.hasAllFilesAccess) {
                                directPickerTarget = FolderPickerTarget.OUTPUT
                            } else {
                                outputDirLauncher.launch(null)
                            }
                        }
                    )

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        StorageAccessCard(
                            hasAllFilesAccess = uiState.hasAllFilesAccess,
                            onRequestAllFilesAccess = {
                                val pkgUri = Uri.parse("package:${context.packageName}")
                                val appIntent = Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    pkgUri
                                )
                                val fallbackIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                runCatching { context.startActivity(appIntent) }
                                    .onFailure { runCatching { context.startActivity(fallbackIntent) } }
                            }
                        )
                    }

                    BackgroundExecutionCard(
                        hasNotificationPermission = uiState.hasNotificationPermission,
                        isIgnoringBatteryOptimizations = uiState.isIgnoringBatteryOptimizations,
                        onRequestNotifications = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                enableNotifOnlyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onRequestUnrestrictedBattery = {
                            val pkgUri = Uri.parse("package:${context.packageName}")
                            val reqIntent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                pkgUri
                            )
                            val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            runCatching { context.startActivity(reqIntent) }
                                .onFailure { runCatching { context.startActivity(fallbackIntent) } }
                        }
                    )

                    CategorizationModeCard(
                        mode = uiState.mode,
                        userCriteria = uiState.userCriteria,
                        onModeChange = viewModel::updateMode,
                        onCriteriaChange = viewModel::updateUserCriteria
                    )

                    Button(
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !uiState.hasNotificationPermission
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.startOrganizing()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Start Organizing")
                    }
                }

                is OrganizerProgress.Scanning -> {
                    ScanningCard(
                        foundCount = progress.foundCount,
                        onCancel = viewModel::cancelOrganizing
                    )
                }

                is OrganizerProgress.Processing -> {
                    ProcessingCard(
                        progress = progress,
                        onCancel = viewModel::cancelOrganizing
                    )
                }

                is OrganizerProgress.ReadyForReview -> {
                    ReviewCard(
                        progress = progress,
                        onAccept = viewModel::acceptOrganization,
                        onReject = viewModel::rejectOrganization
                    )
                }

                is OrganizerProgress.Finalizing -> {
                    FinalizingCard(message = progress.message)
                }

                is OrganizerProgress.Completed -> {
                    CompletedCard(
                        message = progress.message,
                        deletedCount = progress.deletedCount,
                        onOrganizeMore = viewModel::resetToIdle,
                        onExitApp = onExitApp
                    )
                }
            }
        }
    }
}


@Composable
private fun EngineSelectorCard(
    engineMode: AiEngineMode,
    onEngineModeChange: (AiEngineMode) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "AI Processing Engine",
                style = MaterialTheme.typography.titleMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = engineMode == AiEngineMode.LOCAL_FAST,
                    onClick = { onEngineModeChange(AiEngineMode.LOCAL_FAST) },
                    label = { Text("Fast Local (Offline)") }
                )
                FilterChip(
                    selected = engineMode == AiEngineMode.CLOUD_GEMINI,
                    onClick = { onEngineModeChange(AiEngineMode.CLOUD_GEMINI) },
                    label = { Text("Cloud Gemini") }
                )
            }
            Text(
                text = if (engineMode == AiEngineMode.LOCAL_FAST) {
                    "Runs Apple MobileCLIP2-S0 directly on your phone. Zero API key, zero rate limits, and super fast."
                } else {
                    "Uses your Gemini Free Tier API key for cloud reasoning and custom prompt flexibility."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LocalModelCard(
    modelReady: Boolean,
    cachedSizeMb: Long,
    isDownloading: Boolean,
    statusText: String?,
    onDownloadClick: () -> Unit,
    onClearClick: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "On-Device Vision-Language Model",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = if (modelReady) {
                    "MobileCLIP2-S0 ready offline (${cachedSizeMb} MB cached)"
                } else {
                    "Requires one-time download (~107 MB). Automatically downloads on Start if not cached."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (modelReady) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (isDownloading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!modelReady) {
                    OutlinedButton(
                        onClick = onDownloadClick,
                        enabled = !isDownloading
                    ) {
                        Text(if (isDownloading) "Downloading..." else "Download Model")
                    }
                } else {
                    OutlinedButton(
                        onClick = onClearClick,
                        enabled = !isDownloading
                    ) {
                        Text("Clear Cached Model")
                    }
                }
            }
        }
    }
}

@Composable
private fun ApiKeyCard(
    apiKey: String,
    onApiKeyChange: (String) -> Unit
) {
    var keyVisible by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Gemini API Key",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text("API Key") },
                singleLine = true,
                visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { keyVisible = !keyVisible }) {
                        Icon(
                            imageVector = if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (keyVisible) "Hide API Key" else "Show API Key"
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "Your API key stays on this device and is only sent directly to Google Gemini.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelAndBatchCard(
    selectedModel: String,
    onModelSelected: (String) -> Unit,
    batchSize: Int,
    onBatchSizeChange: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Model & Batch Settings",
                style = MaterialTheme.typography.titleMedium
            )

            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = !expanded }
            ) {
                OutlinedTextField(
                    value = selectedModel,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Gemini Model") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    modifier = Modifier
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth()
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    GeminiModels.FALLBACK_CHAIN.forEach { model ->
                        DropdownMenuItem(
                            text = { Text(model) },
                            onClick = {
                                onModelSelected(model)
                                expanded = false
                            }
                        )
                    }
                }
            }

            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Batch Size",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "$batchSize images/request",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Slider(
                    value = batchSize.toFloat(),
                    onValueChange = { onBatchSizeChange(it.roundToInt()) },
                    valueRange = 4f..20f,
                    steps = 15
                )
            }
        }
    }
}

@Composable
private fun DirectoryPickerCard(
    title: String,
    dirLabel: String,
    onPickDirectory: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = dirLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(onClick = onPickDirectory) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Choose")
            }
        }
    }
}

@Composable
private fun StorageAccessCard(
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "All Files Access (Optional)",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (hasAllFilesAccess) {
                        "Granted — direct file I/O enabled (can help on SD cards)."
                    } else {
                        "Not granted — enable if your SD card blocks SAF writes."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasAllFilesAccess) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(onClick = onRequestAllFilesAccess) {
                Text(if (hasAllFilesAccess) "Settings" else "Grant")
            }
        }
    }
}

@Composable
private fun BackgroundExecutionCard(
    hasNotificationPermission: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    onRequestNotifications: () -> Unit,
    onRequestUnrestrictedBattery: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Background & Notifications",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = "Organizing runs in a foreground service with live notification progress so you can leave the app.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (hasNotificationPermission) "Notifications: Enabled" else "Notifications: Needed for progress bar",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasNotificationPermission) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f)
                    )
                    if (!hasNotificationPermission) {
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(onClick = onRequestNotifications) {
                            Text("Allow")
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isIgnoringBatteryOptimizations) {
                        "Battery: Unrestricted (anti-kill active)"
                    } else {
                        "Battery: Optimized (may pause on some phones)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isIgnoringBatteryOptimizations) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(onClick = onRequestUnrestrictedBattery) {
                    Text(if (isIgnoringBatteryOptimizations) "Configured" else "Unrestrict")
                }
            }
        }
    }
}

@Composable
private fun CategorizationModeCard(
    mode: CategorizationMode,
    userCriteria: String,
    onModeChange: (CategorizationMode) -> Unit,
    onCriteriaChange: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Categorization Mode",
                style = MaterialTheme.typography.titleMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = mode == CategorizationMode.AUTO,
                    onClick = { onModeChange(CategorizationMode.AUTO) },
                    label = { Text("Auto-Categorize") }
                )
                FilterChip(
                    selected = mode == CategorizationMode.CUSTOM,
                    onClick = { onModeChange(CategorizationMode.CUSTOM) },
                    label = { Text("Custom Rules") }
                )
            }

            if (mode == CategorizationMode.CUSTOM) {
                OutlinedTextField(
                    value = userCriteria,
                    onValueChange = onCriteriaChange,
                    label = { Text("Custom Categories / Rules") },
                    placeholder = { Text("e.g., Receipts, Family, Travel, Screenshots") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "Photos that do not match any of your custom rules will be placed in an \"Other\" folder.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ScanningCard(
    foundCount: Int,
    onCancel: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator()
            Text(
                text = "Scanning Input Directory...",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Found $foundCount images so far",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(onClick = onCancel) {
                Text("Cancel")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProcessingCard(
    progress: OrganizerProgress.Processing,
    onCancel: () -> Unit
) {
    val fraction = (progress.percent.coerceIn(0, 100)) / 100f

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${progress.percent}%",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        text = progress.activeModel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${progress.processedCount} / ${progress.totalCount} photos",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Batch ${progress.currentBatch} / ${progress.totalBatches}",
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Text(
                text = progress.statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Running in background — you can leave the app or lock your screen and track progress in notifications.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }

            if (progress.logs.isNotEmpty()) {
                LogPanel(title = "Activity & Error Log", logs = progress.logs)
            }

            if (progress.categoryCounts.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "Categories Found",
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    progress.categoryCounts.forEach { (category, count) ->
                        AssistChip(
                            onClick = {},
                            label = { Text("$category: $count") }
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Cancel")
            }
        }
    }
}

@Composable
private fun ReviewCard(
    progress: OrganizerProgress.ReadyForReview,
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    var showConfirmDeleteDialog by remember { mutableStateOf(false) }
    val summary = progress.summary

    if (showConfirmDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDeleteDialog = false },
            title = { Text("Delete Original Photos?") },
            text = {
                Text(
                    "This will permanently delete the ${summary.succeeded} original photos from the input directory. " +
                        "The organized copies in the output directory will be kept."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmDeleteDialog = false
                        onAccept()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Delete Originals")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDeleteDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "100% Complete — Ready for Review",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            Text(
                text = "Processed ${summary.totalProcessed} photos: ${summary.succeeded} succeeded, ${summary.failed} failed.",
                style = MaterialTheme.typography.bodyMedium
            )

            if (summary.failureSamples.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Failure details:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        summary.failureSamples.forEach { sample ->
                            Text(
                                text = "• $sample",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }

            if (summary.logs.isNotEmpty()) {
                LogPanel(title = "Run Log", logs = summary.logs)
            }

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Your original photos are still safe and untouched. Review the organized folders before deciding.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }

            if (summary.categoryCounts.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "Category Breakdown",
                    style = MaterialTheme.typography.labelLarge
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    summary.categoryCounts.entries.sortedByDescending { it.value }.forEach { (category, count) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(text = category, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "$count",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            HorizontalDivider()

            Button(
                onClick = { showConfirmDeleteDialog = true },
                enabled = summary.succeeded > 0,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                )
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteForever,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Accept & Delete Originals")
            }

            OutlinedButton(
                onClick = onReject,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (summary.succeeded > 0) "Reject & Delete Organized" else "Back")
            }
        }
    }
}

@Composable
private fun FinalizingCard(message: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator()
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

@Composable
private fun CompletedCard(
    message: String,
    deletedCount: Int,
    onOrganizeMore: () -> Unit,
    onExitApp: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Done",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = "Files removed: $deletedCount",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = onOrganizeMore,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Organize More")
                }
                OutlinedButton(
                    onClick = onExitApp,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Exit App")
                }
            }
        }
    }
}


@Composable
private fun ErrorBannerCard(
    message: String,
    logs: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onExitApp: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Error",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            SelectionContainer {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            if (logs.isNotEmpty()) {
                LogPanel(title = "Run Log", logs = logs)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Dismiss")
                }
                TextButton(onClick = onExitApp) {
                    Text("Exit App")
                }
            }
        }
    }
}


@Composable
private fun LogPanel(
    title: String,
    logs: List<String>
) {
    val logScrollState = rememberScrollState()
    androidx.compose.runtime.LaunchedEffect(logs.size) {
        logScrollState.animateScrollTo(logScrollState.maxValue)
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp, max = 200.dp)
        ) {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .verticalScroll(logScrollState)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    logs.forEach { line ->
                        val isError = line.startsWith("ERROR:") || line.contains("Rate limited") || line.contains("unavailable")
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectFolderPickerDialog(
    title: String,
    roots: List<StorageVolumeRoot>,
    initialPath: String,
    listSubdirectories: (String) -> List<File>,
    countImagesInDir: (String) -> Int,
    createSubdirectory: (String, String) -> Result<File>,
    onDismiss: () -> Unit,
    onFolderSelected: (String) -> Unit
) {
    var currentPath by remember { mutableStateOf(initialPath) }
    var refreshNonce by remember { mutableStateOf(0) }
    var showNewFolderInput by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<String?>(null) }

    val subfolders = remember(currentPath, refreshNonce) { listSubdirectories(currentPath) }
    val imageCount = remember(currentPath, refreshNonce) { countImagesInDir(currentPath) }
    val activeRoot = roots.firstOrNull { currentPath == it.path || currentPath.startsWith("${it.path}/") }
    val canGoUp = activeRoot != null && currentPath != activeRoot.path

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (roots.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        roots.forEach { root ->
                            FilterChip(
                                selected = activeRoot?.path == root.path,
                                onClick = {
                                    currentPath = root.path
                                    folderError = null
                                },
                                label = { Text(root.label) }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(
                        onClick = {
                            val parent = File(currentPath).parentFile?.absolutePath
                            if (parent != null && canGoUp) {
                                currentPath = parent
                                folderError = null
                            }
                        },
                        enabled = canGoUp
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Parent folder"
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentPath,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "$imageCount photo(s) in this folder",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(onClick = {
                        showNewFolderInput = !showNewFolderInput
                        folderError = null
                    }) {
                        Icon(
                            imageVector = Icons.Default.CreateNewFolder,
                            contentDescription = "New Folder"
                        )
                    }
                }

                if (showNewFolderInput) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = newFolderName,
                            onValueChange = { newFolderName = it },
                            label = { Text("Folder name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            createSubdirectory(currentPath, newFolderName).onSuccess { created ->
                                currentPath = created.absolutePath
                                newFolderName = ""
                                showNewFolderInput = false
                                folderError = null
                                refreshNonce++
                            }.onFailure { err ->
                                folderError = err.message
                            }
                        }) {
                            Text("Create")
                        }
                    }
                }

                folderError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                HorizontalDivider()

                if (subfolders.isEmpty()) {
                    Text(
                        text = "No subfolders",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                    ) {
                        items(subfolders, key = { it.absolutePath }) { folder ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        currentPath = folder.absolutePath
                                        folderError = null
                                    }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = folder.name,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onFolderSelected(currentPath) }) {
                Text("Select This Folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
