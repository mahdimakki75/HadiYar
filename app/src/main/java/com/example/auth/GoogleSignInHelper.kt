package com.example.auth

import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

private const val TAG = "GoogleSignInHelper"

tailrec fun Context?.findActivity(): ComponentActivity? =
  when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
  }

object GoogleSignInHelper {

  suspend fun signInInteractive(context: Context): Result<FirebaseUser> {
    val activity =
      context.findActivity()
        ?: return Result.failure(IllegalStateException("Activity context required for sign-in"))

    return try {
      val serverClientId = activity.getString(R.string.default_web_client_id)
      val option = GetSignInWithGoogleOption.Builder(serverClientId).build()
      val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
      val credentialManager = CredentialManager.create(activity)
      val result = credentialManager.getCredential(activity, request)
      val credential = result.credential

      if (credential is CustomCredential &&
        credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
      ) {
        val googleIdToken = GoogleIdTokenCredential.createFrom(credential.data)
        val firebaseCred = GoogleAuthProvider.getCredential(googleIdToken.idToken, null)
        val authResult = Firebase.auth.signInWithCredential(firebaseCred).await()
        val user =
          authResult.user
            ?: return Result.failure(IllegalStateException("ورود با گوگل تکمیل نشد."))
        Result.success(user)
      } else {
        Result.failure(IllegalStateException("نوع اعتبارنامه گوگل نامعتبر است."))
      }
    } catch (e: GetCredentialCancellationException) {
      Result.failure(e)
    } catch (e: NoCredentialException) {
      Result.failure(
        IllegalStateException("هیچ حساب جیمیل فعالی روی دستگاه یافت نشد.", e),
      )
    } catch (e: GoogleIdTokenParsingException) {
      Log.w(TAG, "Failed to parse Google ID token", e)
      Result.failure(e)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Google sign-in failed", e)
      Result.failure(e)
    }
  }

  suspend fun trySilentSignIn(context: Context): FirebaseUser? {
    Firebase.auth.currentUser?.let { return it }
    val activity = context.findActivity() ?: return null

    return try {
      val serverClientId = activity.getString(R.string.default_web_client_id)
      val googleIdOption =
        GetGoogleIdOption.Builder()
          .setFilterByAuthorizedAccounts(true)
          .setServerClientId(serverClientId)
          .setAutoSelectEnabled(true)
          .build()
      val request = GetCredentialRequest.Builder().addCredentialOption(googleIdOption).build()
      val credentialManager = CredentialManager.create(activity)
      val result = credentialManager.getCredential(activity, request)
      val credential = result.credential
      if (credential is CustomCredential &&
        credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
      ) {
        val googleIdToken = GoogleIdTokenCredential.createFrom(credential.data)
        val firebaseCred = GoogleAuthProvider.getCredential(googleIdToken.idToken, null)
        Firebase.auth.signInWithCredential(firebaseCred).await().user
      } else {
        null
      }
    } catch (_: NoCredentialException) {
      null
    } catch (_: GetCredentialCancellationException) {
      null
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "Silent sign-in skipped", e)
      null
    }
  }

  suspend fun signOut(context: Context) {
    withContext(NonCancellable) {
      try {
        CredentialManager.create(context.applicationContext)
          .clearCredentialState(ClearCredentialStateRequest())
      } catch (e: Exception) {
        Log.w(TAG, "Credential state clear failed", e)
      }
      Firebase.auth.signOut()
    }
  }
}
