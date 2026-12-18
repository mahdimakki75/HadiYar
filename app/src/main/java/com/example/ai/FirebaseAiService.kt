package com.example.ai

import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.InvalidStateException
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.SerializationException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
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
      FAST, STANDARD -> if (isFailover) 35_000L else 25_000L
      MEDIUM -> if (isFailover) 45_000L else 35_000L
      HIGH -> if (isFailover) 60_000L else 50_000L
    }

  companion object {
    fun fromId(raw: String?): GeminiPrecisionOption =
      entries.firstOrNull { it.id == raw } ?: STANDARD
  }
}

object FirebaseAiService {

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

  private suspend fun executeOnModel(
    modelOption: GeminiModelOption,
    precisionOption: GeminiPrecisionOption,
    turns: List<GeminiMessageTurn>,
    timeoutMs: Long,
  ): String {
    val config =
      generationConfig {
        temperature = precisionOption.resolveTemperature()
        thinkingConfig =
          thinkingConfig {
            thinkingLevel = precisionOption.resolveThinkingLevel(modelOption)
          }
      }

    val generativeModel =
      Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
        modelName = modelOption.modelId,
        generationConfig = config,
      )

    val response =
      withTimeout(timeoutMs) {
        val contents = buildContents(turns)
        generativeModel.generateContent(contents)
      }

    return response.text?.trim().orEmpty().ifBlank {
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

    return try {
      val text =
        executeOnModel(
          modelOption = primaryModel,
          precisionOption = precision,
          turns = turns,
          timeoutMs = precision.timeoutMs(isFailover = false),
        )
      Result.success(text)
    } catch (e: CancellationException) {
      if (e is TimeoutCancellationException) {
        attemptFailover(primaryModel, precision, turns, e)
      } else {
        throw e
      }
    } catch (e: QuotaExceededException) {
      Result.failure(
        IllegalStateException(
          "سهمیه استفاده از مدل ${primaryModel.modelId} موقتاً تکمیل شده یا نیاز به ارتقای سرویس دارد.",
          e,
        ),
      )
    } catch (e: InvalidStateException) {
      Result.failure(e)
    } catch (e: SerializationException) {
      Result.failure(e)
    } catch (e: Exception) {
      val msg = e.message?.lowercase().orEmpty()
      val isNonRetryableClientError =
        msg.contains("http 400") ||
          msg.contains("http 403") ||
          msg.contains("permission_denied") ||
          msg.contains("invalid argument")
      if (isNonRetryableClientError) {
        Result.failure(e)
      } else {
        attemptFailover(primaryModel, precision, turns, e)
      }
    }
  }

  private suspend fun attemptFailover(
    primaryModel: GeminiModelOption,
    precision: GeminiPrecisionOption,
    turns: List<GeminiMessageTurn>,
    originalError: Throwable,
  ): Result<String> {
    val fallbackModel = GeminiModelOption.FLASH_LITE
    if (primaryModel == fallbackModel) {
      return Result.failure(originalError)
    }
    return try {
      val text =
        executeOnModel(
          modelOption = fallbackModel,
          precisionOption = precision,
          turns = turns,
          timeoutMs = precision.timeoutMs(isFailover = true),
        )
      Result.success(text)
    } catch (e: CancellationException) {
      if (e is TimeoutCancellationException) {
        Result.failure(
          IllegalStateException("زمان انتظار پاسخ از هوش مصنوعی به پایان رسید؛ اتصال اینترنت را بررسی کنید.", e),
        )
      } else {
        throw e
      }
    } catch (e: Exception) {
      Result.failure(originalError)
    }
  }
}
