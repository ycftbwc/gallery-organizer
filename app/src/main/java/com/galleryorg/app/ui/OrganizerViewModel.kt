package com.galleryorg.app.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.galleryorg.app.data.AiEngineMode
import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.GeminiModels
import com.galleryorg.app.data.OrganizerProgress
import com.galleryorg.app.data.PreferencesStore
import com.galleryorg.app.service.OrganizerForegroundService
import com.galleryorg.app.service.OrganizerSessionManager
import com.galleryorg.app.storage.StorageVolumeRoot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class OrganizerUiState(
    val engineMode: AiEngineMode = AiEngineMode.LOCAL_FAST,
    val localModelReady: Boolean = false,
    val localModelSizeMb: Long = 0L,
    val isDownloadingLocalModel: Boolean = false,
    val localModelStatusText: String? = null,
    val apiKey: String = "",
    val selectedModel: String = GeminiModels.DEFAULT_MODEL,
    val inputTreeUri: String? = null,
    val inputDirLabel: String = "Not selected",
    val outputTreeUri: String? = null,
    val outputDirLabel: String = "Not selected",
    val mode: CategorizationMode = CategorizationMode.AUTO,
    val userCriteria: String = "",
    val batchSize: Int = 10,
    val hasAllFilesAccess: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val isIgnoringBatteryOptimizations: Boolean = false,
    val progress: OrganizerProgress = OrganizerProgress.Idle
)

class OrganizerViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = PreferencesStore(application)
    private val sessionManager = OrganizerSessionManager.getInstance(application)
    private val repository = sessionManager.repository
    private val localModelManager = sessionManager.localModelManager

    private val _uiState = MutableStateFlow(OrganizerUiState())
    val uiState: StateFlow<OrganizerUiState> = _uiState.asStateFlow()

    init {
        val savedApiKey = prefs.getApiKey() ?: ""
        val savedModel = prefs.getSelectedModel() ?: GeminiModels.DEFAULT_MODEL
        val savedBatchSize = prefs.getBatchSize().coerceIn(4, 12)
        val savedInputUri = prefs.getInputTreeUri()
        val savedOutputUri = prefs.getOutputTreeUri()

        val inputLabel = savedInputUri?.let {
            runCatching { repository.getDirectoryDisplayName(Uri.parse(it)) }.getOrNull()
        } ?: "Not selected"

        val outputLabel = savedOutputUri?.let {
            runCatching { repository.getDirectoryDisplayName(Uri.parse(it)) }.getOrNull()
        } ?: "Not selected"

        _uiState.value = OrganizerUiState(
            engineMode = prefs.getEngineMode(),
            localModelReady = localModelManager.isModelReady(),
            localModelSizeMb = localModelManager.getCachedSizeMb(),
            apiKey = savedApiKey,
            selectedModel = savedModel,
            inputTreeUri = savedInputUri,
            inputDirLabel = inputLabel,
            outputTreeUri = savedOutputUri,
            outputDirLabel = outputLabel,
            batchSize = savedBatchSize,
            hasAllFilesAccess = repository.hasAllFilesAccess(),
            hasNotificationPermission = checkNotificationPermission(),
            isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations(),
            progress = sessionManager.progress.value
        )

        viewModelScope.launch {
            sessionManager.progress.collect { nextProgress ->
                _uiState.update { it.copy(progress = nextProgress) }
                if (nextProgress is OrganizerProgress.ReadyForReview || nextProgress is OrganizerProgress.Error) {
                    refreshLocalModelState()
                }
            }
        }
    }

    private fun checkNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                getApplication(),
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkIgnoringBatteryOptimizations(): Boolean {
        val pm = getApplication<Application>().getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return pm.isIgnoringBatteryOptimizations(getApplication<Application>().packageName)
    }

    fun updateEngineMode(mode: AiEngineMode) {
        prefs.setEngineMode(mode)
        _uiState.update { it.copy(engineMode = mode) }
    }

    fun refreshLocalModelState() {
        _uiState.update {
            it.copy(
                localModelReady = localModelManager.isModelReady(),
                localModelSizeMb = localModelManager.getCachedSizeMb()
            )
        }
    }

    fun downloadLocalModel() {
        if (_uiState.value.isDownloadingLocalModel) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingLocalModel = true,
                    localModelStatusText = "Starting MobileCLIP2-S0 download (~107 MB)..."
                )
            }
            val result = localModelManager.ensureModelsDownloaded { dl ->
                val pct = if (dl.totalBytes > 0L) {
                    ((dl.downloadedBytes * 100L) / dl.totalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                val mbDone = dl.downloadedBytes / (1024.0 * 1024.0)
                val mbTotal = dl.totalBytes / (1024.0 * 1024.0)
                _uiState.update {
                    it.copy(
                        localModelStatusText = "Downloading ${dl.fileName} (${dl.fileIndex + 1}/${dl.totalFiles}): %.1f / %.1f MB ($pct%%)".format(mbDone, mbTotal)
                    )
                }
            }
            _uiState.update {
                it.copy(
                    isDownloadingLocalModel = false,
                    localModelReady = localModelManager.isModelReady(),
                    localModelSizeMb = localModelManager.getCachedSizeMb(),
                    localModelStatusText = if (result.isSuccess) {
                        "MobileCLIP2-S0 ready offline."
                    } else {
                        "Download failed: ${result.exceptionOrNull()?.message ?: "Unknown error"}"
                    }
                )
            }
        }
    }

    fun clearLocalModel() {
        localModelManager.clearModels()
        _uiState.update {
            it.copy(
                localModelReady = false,
                localModelSizeMb = 0L,
                localModelStatusText = "Cached local model deleted."
            )
        }
    }

    fun refreshStoragePermission() {
        _uiState.update {
            it.copy(
                hasAllFilesAccess = repository.hasAllFilesAccess(),
                hasNotificationPermission = checkNotificationPermission(),
                isIgnoringBatteryOptimizations = checkIgnoringBatteryOptimizations()
            )
        }
    }

    fun getStorageRoots(): List<StorageVolumeRoot> = repository.getStorageRoots()

    fun listSubdirectories(path: String): List<File> = repository.listSubdirectories(path)

    fun countImagesInDir(path: String): Int = repository.countImagesInDir(path)

    fun createSubdirectory(parentPath: String, name: String): Result<File> =
        repository.createSubdirectory(parentPath, name)

    fun setInputDirectoryPath(path: String) {
        val uri = Uri.fromFile(File(path))
        val uriString = uri.toString()
        prefs.setInputTreeUri(uriString)
        val label = repository.getDirectoryDisplayName(uri)
        _uiState.update {
            it.copy(
                inputTreeUri = uriString,
                inputDirLabel = label
            )
        }
    }

    fun setOutputDirectoryPath(path: String) {
        val uri = Uri.fromFile(File(path))
        val uriString = uri.toString()
        prefs.setOutputTreeUri(uriString)
        val label = repository.getDirectoryDisplayName(uri)
        _uiState.update {
            it.copy(
                outputTreeUri = uriString,
                outputDirLabel = label
            )
        }
    }

    fun updateApiKey(apiKey: String) {
        prefs.setApiKey(apiKey)
        _uiState.update { it.copy(apiKey = apiKey) }
    }

    fun updateSelectedModel(model: String) {
        prefs.setSelectedModel(model)
        _uiState.update { it.copy(selectedModel = model) }
    }

    fun updateBatchSize(batchSize: Int) {
        val clamped = batchSize.coerceIn(4, 12)
        prefs.setBatchSize(clamped)
        _uiState.update { it.copy(batchSize = clamped) }
    }

    fun updateMode(mode: CategorizationMode) {
        _uiState.update { it.copy(mode = mode) }
    }

    fun updateUserCriteria(criteria: String) {
        _uiState.update { it.copy(userCriteria = criteria) }
    }

    fun setInputDirectory(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Some providers may only grant read or temporary permissions
        }
        val uriString = uri.toString()
        prefs.setInputTreeUri(uriString)
        val label = runCatching { repository.getDirectoryDisplayName(uri) }.getOrDefault("Selected folder")
        _uiState.update {
            it.copy(
                inputTreeUri = uriString,
                inputDirLabel = label
            )
        }
    }

    fun setOutputDirectory(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Ignore if provider does not support persistable permissions
        }
        val uriString = uri.toString()
        prefs.setOutputTreeUri(uriString)
        val label = runCatching { repository.getDirectoryDisplayName(uri) }.getOrDefault("Selected folder")
        _uiState.update {
            it.copy(
                outputTreeUri = uriString,
                outputDirLabel = label
            )
        }
    }

    fun startOrganizing() {
        val state = _uiState.value
        if (state.engineMode == AiEngineMode.CLOUD_GEMINI && state.apiKey.isBlank()) {
            sessionManager.setError("Please enter your Gemini API key.")
            return
        }
        val inputUriStr = state.inputTreeUri
        val outputUriStr = state.outputTreeUri
        if (inputUriStr.isNullOrBlank() || outputUriStr.isNullOrBlank()) {
            sessionManager.setError("Please select both Input and Organized Photos directories.")
            return
        }
        if (inputUriStr == outputUriStr) {
            sessionManager.setError("Input and Output directories must be different.")
            return
        }
        if (state.mode == CategorizationMode.CUSTOM && state.userCriteria.isBlank()) {
            sessionManager.setError("Please enter custom categorization rules.")
            return
        }

        val appContext = getApplication<Application>()
        if (state.engineMode == AiEngineMode.LOCAL_FAST) {
            OrganizerForegroundService.startLocalFast(
                context = appContext,
                inputTreeUri = Uri.parse(inputUriStr),
                outputTreeUri = Uri.parse(outputUriStr),
                mode = state.mode,
                userCriteria = state.userCriteria.trim()
            )
        } else {
            OrganizerForegroundService.startCloudGemini(
                context = appContext,
                apiKey = state.apiKey.trim(),
                preferredModel = state.selectedModel,
                inputTreeUri = Uri.parse(inputUriStr),
                outputTreeUri = Uri.parse(outputUriStr),
                mode = state.mode,
                userCriteria = state.userCriteria.trim(),
                batchSize = state.batchSize
            )
        }
    }

    fun cancelOrganizing() {
        OrganizerForegroundService.cancel(getApplication())
        sessionManager.cancel()
    }

    fun acceptOrganization() {
        sessionManager.acceptOrganization()
    }

    fun rejectOrganization() {
        sessionManager.rejectOrganization()
    }

    fun resetToIdle() {
        sessionManager.resetToIdle()
    }
}
