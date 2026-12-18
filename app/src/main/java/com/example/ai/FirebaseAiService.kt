package com.example.ai

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.InvalidStateException
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.SerializationException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONArray

data class GeminiMessageTurn(
  val role: String,
  val text: String,
)

enum class GeminiModelOption(
  val modelId: String,
  val supportsMinimalThinking: Boolean,
) {
  HYDROGEN("gemini-4-hydrogen", supportsMinimalThinking = false),
  FLASH_LITE("gemini-3.5-flash-lite", supportsMinimalThinking = true),
  FLASH("gemini-3.8-flash", supportsMinimalThinking = false),
  ARGON("gemini-4-argon", supportsMinimalThinking = false);

  companion object {
    fun fromId(raw: String?): GeminiModelOption =
      entries.firstOrNull { it.modelId == raw } ?: HYDROGEN
  }
}

enum class GeminiPrecisionOption(val id: String) {
  FAST("fast"),
  STANDARD("standard"),
  MEDIUM("medium"),
  HIGH("high");

  fun resolveThinkingLevel(model: GeminiModelOption): ThinkingLevel =
    when (this) {
      FAST -> if (model.supportsMinimalThinking) ThinkingLevel.MINIMAL else ThinkingLevel.LOW
      STANDARD -> ThinkingLevel.LOW
      MEDIUM -> ThinkingLevel.MEDIUM
      HIGH -> ThinkingLevel.HIGH
    }

  fun resolveTemperature(): Float =
    when (this) {
      FAST -> 0.65f
      STANDARD -> 0.45f
      MEDIUM -> 0.35f
      HIGH -> 0.2f
    }

  fun timeoutMs(isFailover: Boolean): Long =
    when (this) {
      FAST, STANDARD -> if (isFailover) 20_000L else 22_000L
      MEDIUM -> if (isFailover) 22_000L else 25_000L
      HIGH -> if (isFailover) 25_000L else 30_000L
    }

  companion object {
    fun fromId(raw: String?): GeminiPrecisionOption =
      entries.firstOrNull { it.id == raw } ?: STANDARD
  }
}

object FirebaseAiService {

  private const val TAG = "FirebaseAiService"
  private const val TOTAL_FAILOVER_BUDGET_MS = 60_000L
  private const val MIN_ATTEMPT_BUDGET_MS = 6_000L
  private const val FAILOVER_RETRY_DELAY_MS = 450L

  private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
  private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
  private val TRANSIENT_SERVER_ERROR_PHRASES =
    listOf(
      "unavailable",
      "overloaded",
      "high demand",
      "spikes in demand",
      "resource exhausted",
      "resource_exhausted",
      "quota",
      "rate limit",
      "too many requests",
      "deadline exceeded",
      "try again later",
      "temporarily",
    )

  private val aiBackend by lazy {
    Firebase.ai(backend = GenerativeBackend.googleAI())
  }

  internal fun failoverChainFor(primary: GeminiModelOption): List<GeminiModelOption> =
    when (primary) {
      GeminiModelOption.HYDROGEN ->
        listOf(
          GeminiModelOption.HYDROGEN,
          GeminiModelOption.FLASH_LITE,
          GeminiModelOption.FLASH,
        )
      GeminiModelOption.FLASH_LITE ->
        listOf(
          GeminiModelOption.FLASH_LITE,
          GeminiModelOption.FLASH,
          GeminiModelOption.HYDROGEN,
        )
      GeminiModelOption.FLASH ->
        listOf(
          GeminiModelOption.FLASH,
          GeminiModelOption.FLASH_LITE,
          GeminiModelOption.HYDROGEN,
        )
      GeminiModelOption.ARGON ->
        listOf(
          GeminiModelOption.ARGON,
          GeminiModelOption.HYDROGEN,
          GeminiModelOption.FLASH_LITE,
          GeminiModelOption.FLASH,
        )
    }

  internal fun isNonRetryableMessage(message: String): Boolean {
    val lower = message.lowercase()
    return "app check" in lower ||
      "permission_denied" in lower ||
      "invalid argument" in lower ||
      NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(lower)
  }

  internal fun isTransientErrorMessage(message: String): Boolean {
    val lower = message.lowercase()
    if (isNonRetryableMessage(lower)) return false
    return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(lower) ||
      TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in lower }
  }

  internal fun isTransientAiFailure(e: Throwable): Boolean {
    if (e is TimeoutCancellationException ||
      e is RequestTimeoutException ||
      e is QuotaExceededException
    ) {
      return true
    }
    if (e is InvalidStateException || e is SerializationException) {
      return false
    }
    val combined =
      buildString {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 4) {
          if (!cur.message.isNullOrBlank()) {
            append(cur.message).append(' ')
          }
          cur = cur.cause
          depth++
        }
      }
    if (e is ServerException) {
      return isTransientErrorMessage(combined)
    }
    return isTransientErrorMessage(combined)
  }

  private fun buildContents(turns: List<GeminiMessageTurn>): List<Content> =
    turns.map { turn ->
      val role = if (turn.role == "model") "model" else "user"
      content(role = role) { text(turn.text) }
    }

  private fun parseTurns(payloadJsonOrPrompt: String): List<GeminiMessageTurn> {
    val trimmed = payloadJsonOrPrompt.trim()
    if (trimmed.startsWith("[")) {
      return try {
        val arr = JSONArray(trimmed)
        buildList {
          for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val role = item.optString("role", "user")
            val text = item.optString("text", "")
            if (text.isNotBlank()) add(GeminiMessageTurn(role, text))
          }
        }.ifEmpty { listOf(GeminiMessageTurn("user", payloadJsonOrPrompt)) }
      } catch (_: Exception) {
        listOf(GeminiMessageTurn("user", payloadJsonOrPrompt))
      }
    }
    return listOf(GeminiMessageTurn("user", payloadJsonOrPrompt))
  }

  private fun createModel(
    modelOption: GeminiModelOption,
    precisionOption: GeminiPrecisionOption,
  ): GenerativeModel {
    val config =
      generationConfig {
        temperature = precisionOption.resolveTemperature()
        thinkingConfig =
          thinkingConfig {
            thinkingLevel = precisionOption.resolveThinkingLevel(modelOption)
          }
      }
    return aiBackend.generativeModel(
      modelName = modelOption.modelId,
      generationConfig = config,
    )
  }

  private suspend fun executeOnModel(
    modelOption: GeminiModelOption,
    precisionOption: GeminiPrecisionOption,
    turns: List<GeminiMessageTurn>,
    timeoutMs: Long,
  ): String {
    val generativeModel = createModel(modelOption, precisionOption)
    val accumulatedText = StringBuilder()

    withTimeout(timeoutMs) {
      val contents = buildContents(turns)
      generativeModel.generateContentStream(contents).collect { chunk ->
        val delta = chunk.text
        if (!delta.isNullOrEmpty()) {
          accumulatedText.append(delta)
        }
      }
    }

    return accumulatedText.toString().trim().ifBlank {
      throw IllegalStateException("پاسخ متنی از جمنای دریافت نشد.")
    }
  }

  suspend fun generateContent(
    modelId: String?,
    precisionId: String?,
    payloadJsonOrPrompt: String,
  ): Result<String> {
    val primaryModel = GeminiModelOption.fromId(modelId)
    val precision = GeminiPrecisionOption.fromId(precisionId)
    val turns = parseTurns(payloadJsonOrPrompt)
    val chain = failoverChainFor(primaryModel)

    val startNs = System.nanoTime()
    var lastError: Throwable? = null
    var sawTimeout = false

    for ((index, candidateModel) in chain.withIndex()) {
      currentCoroutineContext().ensureActive()

      val isFailover = index > 0
      val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
      val remainingBudgetMs = TOTAL_FAILOVER_BUDGET_MS - elapsedMs
      if (isFailover && remainingBudgetMs < MIN_ATTEMPT_BUDGET_MS) {
        break
      }

      val attemptTimeoutMs =
        if (isFailover) {
          minOf(precision.timeoutMs(isFailover = true), remainingBudgetMs)
        } else {
          precision.timeoutMs(isFailover = false)
        }

      try {
        val text =
          executeOnModel(
            modelOption = candidateModel,
            precisionOption = precision,
            turns = turns,
            timeoutMs = attemptTimeoutMs,
          )
        if (isFailover) {
          Log.i(TAG, "AI failover succeeded on ${candidateModel.modelId} (primary=${primaryModel.modelId})")
        }
        return Result.success(text)
      } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        sawTimeout = true
        lastError = e
        Log.w(TAG, "Model ${candidateModel.modelId} timed out after ${attemptTimeoutMs}ms", e)
      } catch (e: CancellationException) {
        throw e
      } catch (e: InvalidStateException) {
        Log.e(TAG, "Non-retryable InvalidStateException on ${candidateModel.modelId}", e)
        return Result.failure(e)
      } catch (e: SerializationException) {
        Log.e(TAG, "Non-retryable SerializationException on ${candidateModel.modelId}", e)
        return Result.failure(e)
      } catch (e: Exception) {
        if (!isTransientAiFailure(e)) {
          Log.e(TAG, "Non-retryable AI failure on ${candidateModel.modelId}", e)
          return Result.failure(formatNonRetryableFailure(e))
        }
        lastError = e
        Log.w(TAG, "Transient failure on ${candidateModel.modelId}; trying next model if available", e)
      }

      if (index < chain.lastIndex) {
        currentCoroutineContext().ensureActive()
        delay(FAILOVER_RETRY_DELAY_MS)
      }
    }

    val finalError = lastError
    Log.e(TAG, "All AI failover candidates failed (primary=${primaryModel.modelId})", finalError)
    return Result.failure(formatExhaustedFailure(finalError, sawTimeout))
  }

  private fun formatNonRetryableFailure(e: Throwable): Throwable {
    val msg = e.message.orEmpty()
    val lower = msg.lowercase()
    return when {
      "app check" in lower || "403" in lower ->
        IllegalStateException(
          "احراز اصالت درخواست توسط سرویس گوگل تایید نشد (App Check / 403). لطفاً آخرین نسخه برنامه را بررسی کرده یا دوباره تلاش کنید.",
          e,
        )
      "400" in lower || "invalid argument" in lower ->
        IllegalStateException(
          "درخواست ارسالی به هوش مصنوعی نامعتبر بود. لطفاً متن ورودی یا تنظیمات مدل را بررسی کنید.",
          e,
        )
      else -> e
    }
  }

  private fun formatExhaustedFailure(lastError: Throwable?, sawTimeout: Boolean): Throwable {
    if (sawTimeout && (lastError is TimeoutCancellationException || lastError is RequestTimeoutException)) {
      return IllegalStateException(
        "زمان انتظار پاسخ از هوش مصنوعی به پایان رسید؛ لطفاً اتصال اینترنت خود را بررسی کرده و دوباره تلاش کنید.",
        lastError,
      )
    }
    if (lastError != null && isTransientAiFailure(lastError)) {
      return IllegalStateException(
        "سرورهای هوش مصنوعی جمنای در حال حاضر با ترافیک بالا و شلوغی موقت مواجه هستند. لطفاً چند لحظه دیگر دوباره تلاش کنید.",
        lastError,
      )
    }
    return lastError ?: IllegalStateException("خطا در ارتباط با سرویس هوش مصنوعی جمنای")
  }
}
