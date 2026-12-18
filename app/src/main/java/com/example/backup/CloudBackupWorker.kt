package com.example.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class BackupSyncState {
  SIGNED_OUT,
  IDLE_SYNCED,
  WAITING_FOR_INTERNET,
  SYNCING,
  ERROR,
}

data class BackupStatusSnapshot(
  val state: BackupSyncState,
  val lastSyncMs: Long = 0L,
  val errorMessage: String? = null,
)

object BackupSyncCoordinator {
  private const val UNIQUE_WORK_NAME = "cloud_backup_pending_upload"
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var immediateJob: Job? = null

  private val _status = MutableStateFlow(BackupStatusSnapshot(BackupSyncState.SIGNED_OUT))
  val status = _status.asStateFlow()

  fun isInternetConnected(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
      caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
  }

  fun refreshStatus(context: Context) {
    val appCtx = context.applicationContext
    val user = Firebase.auth.currentUser
    if (user == null) {
      _status.value = BackupStatusSnapshot(BackupSyncState.SIGNED_OUT)
      return
    }
    val repo = CloudBackupRepository(appCtx)
    val lastSyncMs = repo.getLastSyncSuccessMs(user.uid)
    val hasPending = repo.hasPendingBackupFor(user.uid)
    _status.value =
      when {
        hasPending && !isInternetConnected(appCtx) ->
          BackupStatusSnapshot(BackupSyncState.WAITING_FOR_INTERNET, lastSyncMs)
        hasPending ->
          BackupStatusSnapshot(BackupSyncState.SYNCING, lastSyncMs)
        else ->
          BackupStatusSnapshot(BackupSyncState.IDLE_SYNCED, lastSyncMs)
      }
  }

  fun enqueueWorkWhenOnline(context: Context) {
    val appCtx = context.applicationContext
    val constraints =
      Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    val request =
      OneTimeWorkRequestBuilder<CloudBackupWorker>()
        .setConstraints(constraints)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .build()

    WorkManager.getInstance(appCtx)
      .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
  }

  fun cancelPendingWork(context: Context) {
    WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
  }

  fun queueAndTriggerBackup(
    context: Context,
    payloadJson: String,
    studentCount: Int,
    sessionCount: Int,
    activityCount: Int,
    clientUpdatedAtMs: Long,
    immediate: Boolean = false,
  ) {
    val appCtx = context.applicationContext
    val user = Firebase.auth.currentUser
    if (user == null) {
      _status.value = BackupStatusSnapshot(BackupSyncState.SIGNED_OUT)
      return
    }

    immediateJob?.cancel()
    immediateJob =
      scope.launch {
        val repo = CloudBackupRepository(appCtx)
        repo.savePendingSnapshot(
          ownerUid = user.uid,
          payloadJson = payloadJson,
          studentCount = studentCount,
          sessionCount = sessionCount,
          activityCount = activityCount,
          clientUpdatedAtMs = clientUpdatedAtMs,
        )

        enqueueWorkWhenOnline(appCtx)

        if (!isInternetConnected(appCtx)) {
          _status.value =
            BackupStatusSnapshot(
              state = BackupSyncState.WAITING_FOR_INTERNET,
              lastSyncMs = repo.getLastSyncSuccessMs(user.uid),
            )
          return@launch
        }

        if (!immediate) {
          delay(450L)
        }

        flushPendingNow(appCtx)
      }
  }

  fun flushPendingIfConnected(context: Context) {
    val appCtx = context.applicationContext
    val user = Firebase.auth.currentUser ?: run {
      _status.value = BackupStatusSnapshot(BackupSyncState.SIGNED_OUT)
      return
    }
    val repo = CloudBackupRepository(appCtx)
    if (!repo.hasPendingBackupFor(user.uid)) {
      refreshStatus(appCtx)
      return
    }
    if (!isInternetConnected(appCtx)) {
      _status.value =
        BackupStatusSnapshot(
          state = BackupSyncState.WAITING_FOR_INTERNET,
          lastSyncMs = repo.getLastSyncSuccessMs(user.uid),
        )
      enqueueWorkWhenOnline(appCtx)
      return
    }
    scope.launch {
      flushPendingNow(appCtx)
    }
  }

  suspend fun flushPendingNow(context: Context): Result<Long> {
    val appCtx = context.applicationContext
    val user = Firebase.auth.currentUser
    if (user == null) {
      _status.value = BackupStatusSnapshot(BackupSyncState.SIGNED_OUT)
      return Result.failure(IllegalStateException("وارد حساب جیمیل نشده‌اید."))
    }
    val repo = CloudBackupRepository(appCtx)
    if (!repo.hasPendingBackupFor(user.uid)) {
      val lastMs = repo.getLastSyncSuccessMs(user.uid)
      _status.value = BackupStatusSnapshot(BackupSyncState.IDLE_SYNCED, lastMs)
      return Result.success(lastMs)
    }

    _status.value =
      BackupStatusSnapshot(
        state = BackupSyncState.SYNCING,
        lastSyncMs = repo.getLastSyncSuccessMs(user.uid),
      )

    val res = repo.uploadPendingBackup()
    res.fold(
      onSuccess = { syncedAt ->
        cancelPendingWork(appCtx)
        _status.value = BackupStatusSnapshot(BackupSyncState.IDLE_SYNCED, syncedAt)
      },
      onFailure = { error ->
        val online = isInternetConnected(appCtx)
        _status.value =
          if (!online) {
            BackupStatusSnapshot(
              state = BackupSyncState.WAITING_FOR_INTERNET,
              lastSyncMs = repo.getLastSyncSuccessMs(user.uid),
            )
          } else {
            BackupStatusSnapshot(
              state = BackupSyncState.ERROR,
              lastSyncMs = repo.getLastSyncSuccessMs(user.uid),
              errorMessage = error.localizedMessage ?: "خطا در بکاپ ابری",
            )
          }
      },
    )
    return res
  }

  internal fun notifySynced(syncedAtMs: Long) {
    _status.value = BackupStatusSnapshot(BackupSyncState.IDLE_SYNCED, syncedAtMs)
  }

  internal fun notifyWaiting(lastMs: Long) {
    _status.value = BackupStatusSnapshot(BackupSyncState.WAITING_FOR_INTERNET, lastMs)
  }

  internal fun notifyError(lastMs: Long, message: String) {
    _status.value = BackupStatusSnapshot(BackupSyncState.ERROR, lastMs, message)
  }
}

class CloudBackupWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  override suspend fun doWork(): Result {
    if (com.google.firebase.FirebaseApp.getApps(applicationContext).isEmpty()) {
      com.google.firebase.FirebaseApp.initializeApp(applicationContext)
    }
    val user = Firebase.auth.currentUser
    if (user == null) {
      BackupSyncCoordinator.refreshStatus(applicationContext)
      return Result.success()
    }

    val repo = CloudBackupRepository(applicationContext)
    if (!repo.hasPendingBackupFor(user.uid)) {
      BackupSyncCoordinator.refreshStatus(applicationContext)
      return Result.success()
    }

    return try {
      val uploadResult = repo.uploadPendingBackup()
      if (uploadResult.isSuccess) {
        BackupSyncCoordinator.notifySynced(uploadResult.getOrDefault(System.currentTimeMillis()))
        Result.success()
      } else {
        val lastMs = repo.getLastSyncSuccessMs(user.uid)
        if (!BackupSyncCoordinator.isInternetConnected(applicationContext)) {
          BackupSyncCoordinator.notifyWaiting(lastMs)
        } else {
          BackupSyncCoordinator.notifyError(
            lastMs,
            uploadResult.exceptionOrNull()?.localizedMessage ?: "خطا در همگام‌سازی پس‌زمینه",
          )
        }
        Result.retry()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      Result.retry()
    }
  }
}
