package com.galleryorg.app.service

import android.content.Context
import android.net.Uri
import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.GeminiApiClient
import com.galleryorg.app.data.ImageProcessor
import com.galleryorg.app.data.OrganizerProgress
import com.galleryorg.app.engine.OrganizerEngine
import com.galleryorg.app.local.LocalModelManager
import com.galleryorg.app.storage.SafGalleryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class OrganizerSessionManager private constructor(appContext: Context) {

    private val context = appContext.applicationContext
    val repository = SafGalleryRepository(context)
    val localModelManager = LocalModelManager(context)
    private val imageProcessor = ImageProcessor(context.contentResolver)
    private val geminiApiClient = GeminiApiClient()
    private val engine = OrganizerEngine(repository, imageProcessor, geminiApiClient, localModelManager)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _progress = MutableStateFlow<OrganizerProgress>(OrganizerProgress.Idle)
    val progress: StateFlow<OrganizerProgress> = _progress.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun startLocalFast(
        inputTreeUri: Uri,
        outputTreeUri: Uri,
        mode: CategorizationMode,
        userCriteria: String
    ) {
        activeJob?.cancel()
        _progress.value = OrganizerProgress.Scanning(0)
        activeJob = scope.launch {
            try {
                engine.organizeLocalFast(
                    inputTreeUri = inputTreeUri,
                    outputTreeUri = outputTreeUri,
                    mode = mode,
                    userCriteria = userCriteria
                ).collect { next ->
                    _progress.value = next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = OrganizerProgress.Error(e.message ?: "Unexpected local engine error.")
            }
        }
    }

    fun startCloudGemini(
        apiKey: String,
        preferredModel: String,
        inputTreeUri: Uri,
        outputTreeUri: Uri,
        mode: CategorizationMode,
        userCriteria: String,
        batchSize: Int
    ) {
        activeJob?.cancel()
        _progress.value = OrganizerProgress.Scanning(0)
        activeJob = scope.launch {
            try {
                engine.organize(
                    apiKey = apiKey,
                    preferredModel = preferredModel,
                    inputTreeUri = inputTreeUri,
                    outputTreeUri = outputTreeUri,
                    mode = mode,
                    userCriteria = userCriteria,
                    batchSize = batchSize
                ).collect { next ->
                    _progress.value = next
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = OrganizerProgress.Error(e.message ?: "Unexpected error.")
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _progress.value = OrganizerProgress.Idle
    }

    fun acceptOrganization() {
        val current = _progress.value
        if (current !is OrganizerProgress.ReadyForReview) return

        activeJob?.cancel()
        activeJob = scope.launch {
            _progress.value = OrganizerProgress.Finalizing("Deleting original files...")
            try {
                val deletedCount = engine.acceptAndDeleteOriginals(current.summary)
                _progress.value = OrganizerProgress.Completed(
                    message = "Organization accepted! Original photos removed.",
                    deletedCount = deletedCount
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = OrganizerProgress.Error(e.message ?: "Failed to delete original files.")
            }
        }
    }

    fun rejectOrganization() {
        val current = _progress.value
        if (current !is OrganizerProgress.ReadyForReview) return

        activeJob?.cancel()
        activeJob = scope.launch {
            _progress.value = OrganizerProgress.Finalizing("Removing organized copies...")
            try {
                val deletedCount = engine.rejectAndCleanupOrganized(current.summary)
                _progress.value = OrganizerProgress.Completed(
                    message = "Organization rejected. Organized copies removed; originals untouched.",
                    deletedCount = deletedCount
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = OrganizerProgress.Error(e.message ?: "Failed to remove organized copies.")
            }
        }
    }

    fun setError(message: String) {
        if (!isRunning()) {
            _progress.value = OrganizerProgress.Error(message)
        }
    }

    fun resetToIdle() {
        if (!isRunning()) {
            _progress.value = OrganizerProgress.Idle
        }
    }

    companion object {
        @Volatile
        private var instance: OrganizerSessionManager? = null

        fun getInstance(context: Context): OrganizerSessionManager {
            return instance ?: synchronized(this) {
                instance ?: OrganizerSessionManager(context).also { instance = it }
            }
        }
    }
}
