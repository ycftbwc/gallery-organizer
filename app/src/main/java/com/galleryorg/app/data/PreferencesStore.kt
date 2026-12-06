package com.galleryorg.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class PreferencesStore(context: Context) {

    private val prefs: SharedPreferences = createPreferences(context.applicationContext)

    private fun createPreferences(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun getApiKey(): String = prefs.getString(KEY_API_KEY, "") ?: ""

    fun setApiKey(apiKey: String) {
        prefs.edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun getSelectedModel(): String {
        val saved = prefs.getString(KEY_SELECTED_MODEL, null)
        return if (saved.isNullOrBlank()) GeminiModels.DEFAULT_MODEL else saved
    }

    fun setSelectedModel(model: String) {
        prefs.edit().putString(KEY_SELECTED_MODEL, model.ifBlank { GeminiModels.DEFAULT_MODEL }).apply()
    }

    fun getInputTreeUri(): String? = prefs.getString(KEY_INPUT_TREE_URI, null)

    fun setInputTreeUri(uri: String?) {
        prefs.edit().apply {
            if (uri == null) remove(KEY_INPUT_TREE_URI) else putString(KEY_INPUT_TREE_URI, uri)
        }.apply()
    }

    fun getOutputTreeUri(): String? = prefs.getString(KEY_OUTPUT_TREE_URI, null)

    fun setOutputTreeUri(uri: String?) {
        prefs.edit().apply {
            if (uri == null) remove(KEY_OUTPUT_TREE_URI) else putString(KEY_OUTPUT_TREE_URI, uri)
        }.apply()
    }

    fun getBatchSize(): Int {
        return prefs.getInt(KEY_BATCH_SIZE, DEFAULT_BATCH_SIZE).coerceIn(MIN_BATCH_SIZE, MAX_BATCH_SIZE)
    }

    fun setBatchSize(size: Int) {
        prefs.edit().putInt(KEY_BATCH_SIZE, size.coerceIn(MIN_BATCH_SIZE, MAX_BATCH_SIZE)).apply()
    }

    fun getEngineMode(): AiEngineMode {
        val raw = prefs.getString(KEY_ENGINE_MODE, null)
        return AiEngineMode.entries.firstOrNull { it.name == raw } ?: AiEngineMode.LOCAL_FAST
    }

    fun setEngineMode(mode: AiEngineMode) {
        prefs.edit().putString(KEY_ENGINE_MODE, mode.name).apply()
    }

    companion object {
        private const val ENCRYPTED_PREFS_NAME = "gallery_organizer_secure_prefs"
        private const val FALLBACK_PREFS_NAME = "gallery_organizer_prefs"

        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_SELECTED_MODEL = "selected_model"
        private const val KEY_INPUT_TREE_URI = "input_tree_uri"
        private const val KEY_OUTPUT_TREE_URI = "output_tree_uri"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_ENGINE_MODE = "engine_mode"

        private const val DEFAULT_BATCH_SIZE = 12
        private const val MIN_BATCH_SIZE = 4
        private const val MAX_BATCH_SIZE = 20
    }
}
