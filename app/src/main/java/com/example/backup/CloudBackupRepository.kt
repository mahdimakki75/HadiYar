package com.example.backup

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.R
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class CloudBackupDownload(
  val payloadJson: String,
  val email: String,
  val revision: Long,
  val studentCount: Int,
  val sessionCount: Int,
  val activityCount: Int,
  val clientUpdatedAtMs: Long,
  val serverUpdatedAtMs: Long,
)

data class PendingBackupSnapshot(
  val ownerUid: String,
  val payloadJson: String,
  val payloadHash: String,
  val studentCount: Int,
  val sessionCount: Int,
  val activityCount: Int,
  val clientUpdatedAtMs: Long,
)

class CloudBackupRepository(
  private val appContext: Context,
  private val db: FirebaseFirestore,
) {
  constructor(context: Context) : this(
    appContext = context.applicationContext,
    db =
      FirebaseFirestore.getInstance(
        context.applicationContext.getString(R.string.firestore_database_id),
      ),
  )

  private val prefs by lazy {
    appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  private val pendingFile: File
    get() = File(appContext.filesDir, PENDING_FILE_NAME)

  fun sha256(text: String): String = Companion.sha256(text)

  fun gzipAndBase64(json: String): String = Companion.gzipAndBase64(json)

  fun gunzipFromBase64(base64Str: String): String = Companion.gunzipFromBase64(base64Str)

  suspend fun savePendingSnapshot(
    ownerUid: String,
    payloadJson: String,
    studentCount: Int,
    sessionCount: Int,
    activityCount: Int,
    clientUpdatedAtMs: Long,
  ): String =
    withContext(Dispatchers.IO) {
      val hash = sha256(payloadJson)
      val lastUploadedUid = prefs.getString(KEY_LAST_UPLOADED_UID, null)
      val lastUploadedHash = prefs.getString(KEY_LAST_UPLOADED_HASH, null)
      if (lastUploadedUid == ownerUid && lastUploadedHash == hash && !pendingFile.exists()) {
        return@withContext hash
      }

      val tempFile = File(appContext.filesDir, "$PENDING_FILE_NAME.tmp")
      val envelope =
        JSONObject().apply {
          put("ownerUid", ownerUid)
          put("payloadHash", hash)
          put("studentCount", studentCount)
          put("sessionCount", sessionCount)
          put("activityCount", activityCount)
          put("clientUpdatedAtMs", clientUpdatedAtMs)
          put("payloadJson", payloadJson)
        }
      tempFile.writeText(envelope.toString(), StandardCharsets.UTF_8)
      if (pendingFile.exists()) {
        pendingFile.delete()
      }
      if (!tempFile.renameTo(pendingFile)) {
        pendingFile.writeText(envelope.toString(), StandardCharsets.UTF_8)
        tempFile.delete()
      }

      prefs
        .edit()
        .putString(KEY_PENDING_UID, ownerUid)
        .putString(KEY_PENDING_HASH, hash)
        .apply()
      hash
    }

  suspend fun readPendingSnapshot(): PendingBackupSnapshot? =
    withContext(Dispatchers.IO) {
      val file = pendingFile
      if (!file.exists()) return@withContext null
      try {
        val raw = file.readText(StandardCharsets.UTF_8)
        val obj = JSONObject(raw)
        val ownerUid = obj.optString("ownerUid", "")
        val payloadJson = obj.optString("payloadJson", "")
        val payloadHash = obj.optString("payloadHash", "")
        if (ownerUid.isBlank() || payloadJson.isBlank() || payloadHash.isBlank()) {
          return@withContext null
        }
        PendingBackupSnapshot(
          ownerUid = ownerUid,
          payloadJson = payloadJson,
          payloadHash = payloadHash,
          studentCount = obj.optInt("studentCount", 0).coerceIn(0, 10_000),
          sessionCount = obj.optInt("sessionCount", 0).coerceIn(0, 10_000),
          activityCount = obj.optInt("activityCount", 0).coerceIn(0, 5_000),
          clientUpdatedAtMs = obj.optLong("clientUpdatedAtMs", System.currentTimeMillis()).coerceAtLeast(0L),
        )
      } catch (e: Exception) {
        Log.e(TAG, "Failed to read pending backup snapshot", e)
        null
      }
    }

  fun hasPendingBackupFor(uid: String?): Boolean {
    if (uid.isNullOrBlank()) return false
    return pendingFile.exists() && prefs.getString(KEY_PENDING_UID, null) == uid
  }

  fun getLastSyncSuccessMs(uid: String?): Long {
    if (uid.isNullOrBlank()) return 0L
    if (prefs.getString(KEY_LAST_UPLOADED_UID, null) != uid) return 0L
    return prefs.getLong(KEY_LAST_SUCCESS_MS, 0L)
  }

  suspend fun clearPendingSnapshot() {
    withContext(Dispatchers.IO) {
      if (pendingFile.exists()) {
        pendingFile.delete()
      }
      prefs
        .edit()
        .remove(KEY_PENDING_UID)
        .remove(KEY_PENDING_HASH)
        .apply()
    }
  }

  suspend fun uploadPendingBackup(): Result<Long> {
    val currentUser = Firebase.auth.currentUser
      ?: return Result.failure(IllegalStateException("کاربر وارد حساب جیمیل نشده است."))
    val pending = readPendingSnapshot() ?: return Result.success(getLastSyncSuccessMs(currentUser.uid))
    if (pending.ownerUid != currentUser.uid) {
      clearPendingSnapshot()
      return Result.success(getLastSyncSuccessMs(currentUser.uid))
    }

    val uploadResult =
      uploadBackupForCurrentUser(
        payloadJson = pending.payloadJson,
        studentCount = pending.studentCount,
        sessionCount = pending.sessionCount,
        activityCount = pending.activityCount,
        clientUpdatedAtMs = pending.clientUpdatedAtMs,
        precomputedHash = pending.payloadHash,
      )

    if (uploadResult.isSuccess) {
      val currentPendingHash = prefs.getString(KEY_PENDING_HASH, null)
      if (currentPendingHash == null || currentPendingHash == pending.payloadHash) {
        clearPendingSnapshot()
      }
    }
    return uploadResult
  }

  suspend fun uploadBackupForCurrentUser(
    payloadJson: String,
    studentCount: Int,
    sessionCount: Int,
    activityCount: Int,
    clientUpdatedAtMs: Long,
    precomputedHash: String? = null,
  ): Result<Long> {
    val currentUser = Firebase.auth.currentUser
      ?: return Result.failure(IllegalStateException("برای بکاپ ابری ابتدا با اکانت جیمیل وارد شوید."))
    val uid = currentUser.uid
    val email = currentUser.email?.trim()?.take(254)
    val metaPath = "users/$uid/backup_meta/latest"
    val chunksPath = "users/$uid/backup_chunks"

    return try {
      val payloadHash = precomputedHash ?: sha256(payloadJson)
      val encoded =
        withContext(Dispatchers.Default) {
          gzipAndBase64(payloadJson)
        }
      val chunks = encoded.chunked(MAX_CHUNK_CHARS).ifEmpty { listOf("") }
      require(chunks.size <= MAX_CHUNKS) {
        "حجم اطلاعات بکاپ از سقف مجاز ابری بیشتر است."
      }

      val metaRef = db.collection("users").document(uid).collection("backup_meta").document("latest")
      val existingMetaSnap = metaRef.get().await()
      val existingRev = (existingMetaSnap.getLong("revision") ?: 0L).coerceAtLeast(0L)
      val existingHash = existingMetaSnap.getString("payloadHash")
      if (existingMetaSnap.exists() && existingHash == payloadHash) {
        val nowMs = System.currentTimeMillis()
        prefs
          .edit()
          .putString(KEY_LAST_UPLOADED_UID, uid)
          .putString(KEY_LAST_UPLOADED_HASH, payloadHash)
          .putLong(KEY_LAST_SUCCESS_MS, nowMs)
          .apply()
        return Result.success(nowMs)
      }

      val nextRevision = existingRev + 1L
      val chunksCollectionRef = db.collection("users").document(uid).collection("backup_chunks")
      val existingChunkIds =
        chunksCollectionRef.get().await().documents.map { it.id }.toSet()

      val batch = db.batch()
      val totalBytes = payloadJson.toByteArray(StandardCharsets.UTF_8).size.coerceIn(0, 25_000_000)

      chunks.forEachIndexed { index, chunkContent ->
        val chunkId = "chunk_$index"
        val chunkRef = chunksCollectionRef.document(chunkId)
        if (chunkId in existingChunkIds) {
          batch.update(
            chunkRef,
            mapOf(
              "revision" to nextRevision,
              "chunkIndex" to index.toLong(),
              "chunkCount" to chunks.size.toLong(),
              "chunkData" to chunkContent,
              "updatedAt" to FieldValue.serverTimestamp(),
            ),
          )
        } else {
          batch.set(
            chunkRef,
            mapOf(
              "userId" to uid,
              "revision" to nextRevision,
              "chunkIndex" to index.toLong(),
              "chunkCount" to chunks.size.toLong(),
              "chunkData" to chunkContent,
              "createdAt" to FieldValue.serverTimestamp(),
              "updatedAt" to FieldValue.serverTimestamp(),
            ),
          )
        }
      }

      val desiredChunkIds = (0 until chunks.size).map { "chunk_$it" }.toSet()
      existingChunkIds
        .filter { it !in desiredChunkIds }
        .forEach { staleId ->
          batch.delete(chunksCollectionRef.document(staleId))
        }

      if (existingMetaSnap.exists()) {
        val updateMap =
          mutableMapOf<String, Any>(
            "revision" to nextRevision,
            "chunkCount" to chunks.size.toLong(),
            "totalBytes" to totalBytes.toLong(),
            "studentCount" to studentCount.coerceIn(0, 10_000).toLong(),
            "sessionCount" to sessionCount.coerceIn(0, 10_000).toLong(),
            "activityCount" to activityCount.coerceIn(0, 5_000).toLong(),
            "payloadHash" to payloadHash,
            "clientUpdatedAtMs" to clientUpdatedAtMs.coerceAtLeast(0L),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        if (!email.isNullOrBlank()) {
          updateMap["email"] = email
        }
        batch.update(metaRef, updateMap)
      } else {
        val createMap =
          mutableMapOf<String, Any>(
            "userId" to uid,
            "revision" to nextRevision,
            "chunkCount" to chunks.size.toLong(),
            "totalBytes" to totalBytes.toLong(),
            "studentCount" to studentCount.coerceIn(0, 10_000).toLong(),
            "sessionCount" to sessionCount.coerceIn(0, 10_000).toLong(),
            "activityCount" to activityCount.coerceIn(0, 5_000).toLong(),
            "payloadHash" to payloadHash,
            "clientUpdatedAtMs" to clientUpdatedAtMs.coerceAtLeast(0L),
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
          )
        if (!email.isNullOrBlank()) {
          createMap["email"] = email
        }
        batch.set(metaRef, createMap)
      }

      batch.commit().await()

      val nowMs = System.currentTimeMillis()
      prefs
        .edit()
        .putString(KEY_LAST_UPLOADED_UID, uid)
        .putString(KEY_LAST_UPLOADED_HASH, payloadHash)
        .putLong(KEY_LAST_SUCCESS_MS, nowMs)
        .apply()

      Result.success(nowMs)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, "$metaPath|$chunksPath")
      Result.failure(e)
    }
  }

  suspend fun downloadLatestBackupForCurrentUser(): Result<CloudBackupDownload?> {
    val currentUser = Firebase.auth.currentUser
      ?: return Result.failure(IllegalStateException("کاربر وارد حساب جیمیل نشده است."))
    val uid = currentUser.uid
    val metaPath = "users/$uid/backup_meta/latest"
    val chunksPath = "users/$uid/backup_chunks"

    return try {
      val metaSnap =
        db.collection("users")
          .document(uid)
          .collection("backup_meta")
          .document("latest")
          .get()
          .await()

      if (!metaSnap.exists()) {
        return Result.success(null)
      }

      val revision = (metaSnap.getLong("revision") ?: 1L).coerceAtLeast(1L)
      val chunkCount = (metaSnap.getLong("chunkCount") ?: 1L).toInt().coerceIn(1, MAX_CHUNKS)
      val studentCount = (metaSnap.getLong("studentCount") ?: 0L).toInt().coerceAtLeast(0)
      val sessionCount = (metaSnap.getLong("sessionCount") ?: 0L).toInt().coerceAtLeast(0)
      val activityCount = (metaSnap.getLong("activityCount") ?: 0L).toInt().coerceAtLeast(0)
      val email = metaSnap.getString("email") ?: (currentUser.email ?: "")
      val clientUpdatedAtMs = (metaSnap.getLong("clientUpdatedAtMs") ?: 0L).coerceAtLeast(0L)
      val serverUpdatedAtMs =
        metaSnap
          .getTimestamp("updatedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
          ?.toDate()
          ?.time ?: System.currentTimeMillis()

      val chunkDocs =
        db.collection("users")
          .document(uid)
          .collection("backup_chunks")
          .get()
          .await()
          .documents

      val orderedChunks =
        chunkDocs
          .mapNotNull { doc ->
            val idx = (doc.getLong("chunkIndex") ?: -1L).toInt()
            val data = doc.getString("chunkData")
            val rev = doc.getLong("revision") ?: revision
            if (idx in 0 until chunkCount && !data.isNullOrEmpty() && rev == revision) {
              idx to data
            } else {
              null
            }
          }
          .sortedBy { it.first }

      if (orderedChunks.size != chunkCount) {
        return Result.failure(
          IllegalStateException("بخش‌هایی از بکاپ ابری کامل نیستند؛ لطفاً دوباره تلاش کنید."),
        )
      }

      val combinedBase64 = orderedChunks.joinToString(separator = "") { it.second }
      val jsonPayload =
        withContext(Dispatchers.Default) {
          gunzipFromBase64(combinedBase64)
        }

      val payloadHash = sha256(jsonPayload)
      prefs
        .edit()
        .putString(KEY_LAST_UPLOADED_UID, uid)
        .putString(KEY_LAST_UPLOADED_HASH, payloadHash)
        .putLong(KEY_LAST_SUCCESS_MS, serverUpdatedAtMs)
        .apply()

      Result.success(
        CloudBackupDownload(
          payloadJson = jsonPayload,
          email = email,
          revision = revision,
          studentCount = studentCount,
          sessionCount = sessionCount,
          activityCount = activityCount,
          clientUpdatedAtMs = clientUpdatedAtMs,
          serverUpdatedAtMs = serverUpdatedAtMs,
        ),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.GET, "$metaPath|$chunksPath")
      Result.failure(e)
    }
  }

  companion object {
    private const val TAG = "CloudBackupRepo"
    private const val PREFS_NAME = "cloud_backup_state"
    private const val PENDING_FILE_NAME = "pending_cloud_backup.json"
    private const val KEY_PENDING_UID = "pending_uid"
    private const val KEY_PENDING_HASH = "pending_hash"
    private const val KEY_LAST_UPLOADED_UID = "last_uploaded_uid"
    private const val KEY_LAST_UPLOADED_HASH = "last_uploaded_hash"
    private const val KEY_LAST_SUCCESS_MS = "last_success_ms"
    private const val MAX_CHUNK_CHARS = 380_000
    private const val MAX_CHUNKS = 50

    fun sha256(text: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
      return digest.joinToString("") { "%02x".format(it) }
    }

    fun gzipAndBase64(json: String): String {
      val bos = ByteArrayOutputStream()
      GZIPOutputStream(bos).use { gzip ->
        gzip.write(json.toByteArray(StandardCharsets.UTF_8))
      }
      return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    fun gunzipFromBase64(base64Str: String): String {
      val compressed = Base64.decode(base64Str, Base64.DEFAULT)
      GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
        return gzip.readBytes().toString(StandardCharsets.UTF_8)
      }
    }
  }
}
