// Saved panels, the same shapes as the web app's store.ts, so a panel mapped on one platform loads on another.
// Each map lives on this phone first (SharedPreferences), so it works offline, and is synced to Firestore
// under the user's anonymous account. A six-digit share code lets a family member load it on another device.
// What is stored: the key names and boxes, and a 160x90 greyscale thumbnail used to recognise the panel
// again. Never a colour photo of the home.
package tech.tahcin.fingertip.data

import android.content.Context
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.firestore
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import tech.tahcin.fingertip.core.PanelMap

class SavedPanel(val id: String, val name: String, val map: PanelMap, val ref: String, val savedAt: Long)

class Store(context: Context) {
    private val prefs = context.getSharedPreferences("fingertip.panels", Context.MODE_PRIVATE)
    private val db by lazy { Firebase.firestore }

    private suspend fun user(): FirebaseUser? = try {
        Firebase.auth.currentUser ?: Firebase.auth.signInAnonymously().await().user
    } catch (_: Exception) {
        null
    }

    fun listLocal(): List<SavedPanel> = try {
        val arr = JSONArray(prefs.getString("list", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            PanelMap.fromJson(o.getString("map"))?.let {
                SavedPanel(o.getString("id"), o.getString("name"), it, o.getString("ref"), o.getLong("savedAt"))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun writeLocal(list: List<SavedPanel>) {
        val arr = JSONArray()
        for (p in list.take(20)) {
            arr.put(JSONObject().put("id", p.id).put("name", p.name).put("map", p.map.toJson()).put("ref", p.ref).put("savedAt", p.savedAt))
        }
        prefs.edit().putString("list", arr.toString()).apply()
    }

    suspend fun savePanel(p: SavedPanel) {
        writeLocal(listOf(p) + listLocal().filter { it.id != p.id })
        try {
            val u = user() ?: return
            db.collection("users").document(u.uid).collection("panels").document(p.id).set(
                mapOf(
                    "id" to p.id, "name" to p.name, "map" to p.map.toJson(), "ref" to p.ref, "savedAt" to p.savedAt,
                    "updated" to FieldValue.serverTimestamp(),
                ),
            ).await()
        } catch (_: Exception) {
            // Offline: Firestore queues the write.
        }
    }

    /** Shares a panel with a six-digit code a family member can type on another device. */
    suspend fun sharePanel(p: SavedPanel): String? {
        val u = user() ?: return null
        val code = (100000 + (Math.random() * 900000).toInt()).toString()
        db.collection("shares").document(code).set(
            mapOf(
                "owner" to u.uid, "name" to p.name, "map" to p.map.toJson(), "ref" to p.ref, "savedAt" to p.savedAt,
                "created" to FieldValue.serverTimestamp(),
            ),
        ).await()
        return code
    }

    /** Null when no panel has that code or it has expired (the rules deny it). */
    suspend fun loadShared(code: String): SavedPanel? {
        user()
        val c = code.filter { it.isDigit() }
        if (c.length != 6) return null
        val s = try {
            db.collection("shares").document(c).get().await()
        } catch (e: FirebaseFirestoreException) {
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) return null
            throw e
        }
        if (!s.exists()) return null
        val map = PanelMap.fromJson(s.getString("map") ?: return null) ?: return null
        val p = SavedPanel("shared-$c", s.getString("name") ?: map.name, map, s.getString("ref") ?: "", s.getLong("savedAt") ?: 0L)
        writeLocal(listOf(p) + listLocal().filter { it.id != p.id })
        return p
    }
}
