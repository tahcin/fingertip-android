package tech.tahcin.fingertip.ai

import com.google.firebase.Firebase
import com.google.firebase.remoteconfig.remoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import kotlinx.coroutines.tasks.await

// Remote Config lets us switch the cloud model without shipping a new APK.
object CloudConfig {
    const val DEFAULT_CLOUD_MODEL = "gemini-3.5-flash-lite"
    const val FALLBACK_CLOUD_MODEL = "gemini-3.5-flash-lite"
    /** Model for the on-device-first jobs when they fall back to the cloud (same as the web app). */
    const val LIGHT_CLOUD_MODEL = "gemini-3.5-flash-lite"

    @Volatile
    var cloudModelName: String = DEFAULT_CLOUD_MODEL
        private set

    suspend fun load(): String {
        cloudModelName = try {
            val rc = Firebase.remoteConfig
            rc.setConfigSettingsAsync(remoteConfigSettings { minimumFetchIntervalInSeconds = 600 }).await()
            rc.setDefaultsAsync(mapOf("cloud_model" to DEFAULT_CLOUD_MODEL)).await()
            rc.fetchAndActivate().await()
            rc.getString("cloud_model").ifBlank { DEFAULT_CLOUD_MODEL }
        } catch (_: Exception) {
            DEFAULT_CLOUD_MODEL
        }
        return cloudModelName
    }
}
