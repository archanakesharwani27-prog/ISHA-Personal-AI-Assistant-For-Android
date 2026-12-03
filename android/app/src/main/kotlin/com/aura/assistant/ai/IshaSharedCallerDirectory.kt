package com.aura.assistant.ai

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Privacy-preserving Firestore community caller directory (`caller_directory/{digits}`).
 *
 * Allows authenticated ISHA users to look up a single normalized number (`get` only, no `list`)
 * and contribute opt-in verified business labels or spam alerts. Private personal contacts
 * are NEVER uploaded automatically without explicit user action.
 */
object IshaSharedCallerDirectory {

    private const val TAG = "IshaSharedCallerDir"
    private const val COLLECTION = "caller_directory"
    private const val TIMEOUT_MS = 1800L

    data class CommunityRecord(
        val label: String?,
        val category: String?,
        val spamVotes: Long
    )

    private fun docId(normalizedNumber: String): String = normalizedNumber.filter(Char::isDigit)

    private fun isFirebaseReady(context: Context): Boolean {
        return try {
            FirebaseApp.getApps(context.applicationContext).isNotEmpty() &&
                FirebaseAuth.getInstance().currentUser != null
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun lookup(context: Context, normalizedNumber: String): CommunityRecord? = withContext(Dispatchers.IO) {
        if (!isFirebaseReady(context)) return@withContext null
        val id = docId(normalizedNumber)
        if (id.length < 7) return@withContext null
        return@withContext try {
            val snap = Tasks.await(
                FirebaseFirestore.getInstance().collection(COLLECTION).document(id).get(),
                TIMEOUT_MS,
                TimeUnit.MILLISECONDS
            )
            if (!snap.exists()) return@withContext null
            val label = snap.getString("label")?.takeIf(IshaCallerVault::isValidCallerName)
            val category = snap.getString("category")?.trim()?.takeIf { it.isNotEmpty() }
            val spamVotes = snap.getLong("spamVotes") ?: 0L
            if (label == null && spamVotes <= 0L) null else CommunityRecord(label, category, spamVotes)
        } catch (e: Exception) {
            Log.d(TAG, "Community lookup skipped: ${e.message}")
            null
        }
    }

    suspend fun contributeLabel(
        context: Context,
        normalizedNumber: String,
        label: String?,
        category: String = "Verified Business",
        reportSpam: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isFirebaseReady(context)) return@withContext false
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@withContext false
        val id = docId(normalizedNumber)
        if (id.length < 7) return@withContext false
        val cleanLabel = label?.trim()?.takeIf(IshaCallerVault::isValidCallerName)
        if (cleanLabel == null && !reportSpam) return@withContext false

        return@withContext try {
            val payload = hashMapOf<String, Any>(
                "number" to normalizedNumber,
                "category" to category.take(48),
                "updatedBy" to uid,
                "updatedAt" to FieldValue.serverTimestamp(),
                "spamVotes" to if (reportSpam) 1L else 0L
            )
            if (cleanLabel != null) {
                payload["label"] = cleanLabel.take(120)
            } else {
                payload["label"] = ""
            }
            Tasks.await(
                FirebaseFirestore.getInstance().collection(COLLECTION).document(id)
                    .set(payload, SetOptions.merge()),
                2500L,
                TimeUnit.MILLISECONDS
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Community contribute skipped: ${e.message}")
            false
        }
    }
}
