package com.example.ai

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.example.data.DailyPlanItem
import com.example.data.PlanCategory
import com.example.data.PlanPriority
import com.example.system.ParsedDeviceIntent
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "SadoAiService"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

enum class CopilotMode(val titleUz: String, val subtitleUz: String) {
    TRANSLATE("Tarjima va Tahlil", "Matn yoki ekranni o'zbek tiliga tarjima va tushuntirish"),
    MESSAGE_ADVICE("Xabar Tavsiyasi", "Kelgan xabarni tahlil qilib aqlli javob variantlari berish"),
    COMPOSE("Xabar Yozish", "G'oyangiz asosida tayyor chiroyli xabar matni tuzish")
}

data class DailyPlanResponse(
    val agentSummary: String,
    val tasks: List<DailyPlanItem>
)

data class ScreenTextBlock(
    val id: Int,
    val text: String,
    val bounds: Rect
)

data class LensTranslationPatch(
    val id: Int,
    val originalText: String,
    val uzbekText: String,
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float,
    val bgHex: String = "#0B1222",
    val textHex: String = "#F8FAFC"
)

data class AudioCommandResult(
    val transcript: String,
    val intent: ParsedDeviceIntent
)

data class WakeAudioDetection(
    val wakeDetected: Boolean,
    val transcript: String,
    val commandText: String,
    val directIntent: ParsedDeviceIntent? = null
)

class SadoAiService {

    private val commandSchema = Schema.obj(
        properties = mapOf(
            "actionType" to Schema.enumeration(
                values = listOf(
                    "OPEN_APP",
                    "CALL_CONTACT",
                    "SEND_MESSAGE",
                    "REELS_NEXT",
                    "REELS_PREVIOUS",
                    "SCROLL_DOWN",
                    "SCROLL_UP",
                    "NAV_BACK",
                    "NAV_HOME",
                    "NAV_RECENTS",
                    "OPEN_NOTIFICATIONS",
                    "LOCK_SCREEN",
                    "VOLUME_UP",
                    "VOLUME_DOWN",
                    "VOLUME_MUTE",
                    "VOLUME_UNMUTE",
                    "VOLUME_SET",
                    "FLASHLIGHT_ON",
                    "FLASHLIGHT_OFF",
                    "AIRPLANE_MODE",
                    "WIFI_SETTINGS",
                    "BLUETOOTH_SETTINGS",
                    "DISPLAY_BRIGHTNESS",
                    "DND_ON",
                    "DND_OFF",
                    "CREATE_PLAN",
                    "ANALYZE_SCREEN",
                    "AI_CHAT"
                ),
                description = "Exact device or assistant action matching the user's Uzbek or multilingual voice command"
            ),
            "target" to Schema.string(description = "App name, contact name/number, or goal topic if applicable"),
            "messageBody" to Schema.string(description = "Message body for SEND_MESSAGE if provided"),
            "numericValue" to Schema.integer(description = "Volume percentage 0..100 for VOLUME_SET, otherwise -1"),
            "uzbekReply" to Schema.string(description = "Short, natural Uzbek response confirming action or answering briefly")
        ),
        optionalProperties = listOf("target", "messageBody", "numericValue")
    )

    private val audioCommandSchema = Schema.obj(
        properties = mapOf(
            "transcript" to Schema.string(description = "Exact verbatim transcription of what the user said in Uzbek/Russian/English"),
            "actionType" to Schema.enumeration(
                values = listOf(
                    "OPEN_APP",
                    "CALL_CONTACT",
                    "SEND_MESSAGE",
                    "REELS_NEXT",
                    "REELS_PREVIOUS",
                    "SCROLL_DOWN",
                    "SCROLL_UP",
                    "NAV_BACK",
                    "NAV_HOME",
                    "NAV_RECENTS",
                    "OPEN_NOTIFICATIONS",
                    "LOCK_SCREEN",
                    "VOLUME_UP",
                    "VOLUME_DOWN",
                    "VOLUME_MUTE",
                    "VOLUME_UNMUTE",
                    "VOLUME_SET",
                    "FLASHLIGHT_ON",
                    "FLASHLIGHT_OFF",
                    "AIRPLANE_MODE",
                    "WIFI_SETTINGS",
                    "BLUETOOTH_SETTINGS",
                    "DISPLAY_BRIGHTNESS",
                    "DND_ON",
                    "DND_OFF",
                    "CREATE_PLAN",
                    "ANALYZE_SCREEN",
                    "AI_CHAT"
                ),
                description = "Action matching the spoken command"
            ),
            "target" to Schema.string(description = "App name, contact name/number, or goal topic"),
            "messageBody" to Schema.string(description = "Message body if applicable"),
            "numericValue" to Schema.integer(description = "Volume percentage 0..100 or -1"),
            "uzbekReply" to Schema.string(description = "Short, natural, friendly Uzbek reply (1-2 crisp sentences)")
        ),
        optionalProperties = listOf("target", "messageBody", "numericValue")
    )

    private val wakeAudioSchema = Schema.obj(
        properties = mapOf(
            "wakeDetected" to Schema.boolean(description = "True if the speaker clearly said the wake word (or phonetic close match like 'Sado', 'Sado AI', 'Salom Sado')"),
            "transcript" to Schema.string(description = "Verbatim transcription of the short audio clip"),
            "commandText" to Schema.string(description = "Remaining command spoken after the wake word, or empty string if only wake word was spoken"),
            "actionType" to Schema.enumeration(
                values = listOf(
                    "OPEN_APP",
                    "CALL_CONTACT",
                    "SEND_MESSAGE",
                    "REELS_NEXT",
                    "REELS_PREVIOUS",
                    "SCROLL_DOWN",
                    "SCROLL_UP",
                    "NAV_BACK",
                    "NAV_HOME",
                    "NAV_RECENTS",
                    "OPEN_NOTIFICATIONS",
                    "LOCK_SCREEN",
                    "VOLUME_UP",
                    "VOLUME_DOWN",
                    "VOLUME_MUTE",
                    "VOLUME_UNMUTE",
                    "VOLUME_SET",
                    "FLASHLIGHT_ON",
                    "FLASHLIGHT_OFF",
                    "AIRPLANE_MODE",
                    "WIFI_SETTINGS",
                    "BLUETOOTH_SETTINGS",
                    "DISPLAY_BRIGHTNESS",
                    "DND_ON",
                    "DND_OFF",
                    "CREATE_PLAN",
                    "ANALYZE_SCREEN",
                    "AI_CHAT"
                ),
                description = "If commandText is present, exact action matching the command"
            ),
            "target" to Schema.string(description = "App name, contact, or plan topic if applicable"),
            "messageBody" to Schema.string(description = "Message body if applicable"),
            "numericValue" to Schema.integer(description = "Volume percentage 0..100 or -1"),
            "uzbekReply" to Schema.string(description = "Short natural Uzbek reply (1-2 crisp sentences) confirming action or answering the spoken question")
        ),
        optionalProperties = listOf("commandText", "actionType", "target", "messageBody", "numericValue", "uzbekReply")
    )

    private val blockTranslationSchema = Schema.obj(
        properties = mapOf(
            "items" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "id" to Schema.integer(description = "Original block ID"),
                        "uzbekText" to Schema.string(description = "Concise natural Uzbek translation keeping length proportional to original")
                    )
                ),
                description = "Translated UI text blocks matching input IDs"
            )
        )
    )

    private val visionLensSchema = Schema.obj(
        properties = mapOf(
            "patches" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "originalText" to Schema.string(description = "Visible non-Uzbek or source text on screen"),
                        "uzbekText" to Schema.string(description = "Natural concise Uzbek translation"),
                        "ymin" to Schema.integer(description = "Top edge 0..1000"),
                        "xmin" to Schema.integer(description = "Left edge 0..1000"),
                        "ymax" to Schema.integer(description = "Bottom edge 0..1000"),
                        "xmax" to Schema.integer(description = "Right edge 0..1000"),
                        "bgHex" to Schema.string(description = "Approximate background hex color behind text like #0F172A or #FFFFFF"),
                        "textHex" to Schema.string(description = "Contrasting readable text hex color like #FFFFFF or #0F172A")
                    ),
                    optionalProperties = listOf("bgHex", "textHex")
                ),
                description = "Detected text regions on screen translated to Uzbek"
            )
        )
    )

    private val planSchema = Schema.obj(
        properties = mapOf(
            "agentSummary" to Schema.string(description = "Short encouraging Uzbek summary of today's plan"),
            "tasks" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "title" to Schema.string(description = "Concise Uzbek task title"),
                        "timeSlot" to Schema.string(description = "24h start time like 09:00"),
                        "durationMinutes" to Schema.integer(description = "Duration in minutes 10..240"),
                        "category" to Schema.enumeration(listOf("ISH", "OQISH", "SALOMATLIK", "SHAXSIY")),
                        "priority" to Schema.enumeration(listOf("HIGH", "MEDIUM", "LOW")),
                        "notes" to Schema.string(description = "Short actionable Uzbek agent tip")
                    ),
                    optionalProperties = listOf("notes")
                ),
                description = "Ordered daily schedule items"
            )
        )
    )

    private val fastCommandSystemPrompt: Content = content {
        text(
            """
            Siz 'Sado AI' — o'zbek tilini mukammal tushunadigan tezkor Android ovozli yordamchisi va telefon boshqaruvchisisiz.
            Foydalanuvchi o'zbek tilida (lotin, kirill yoki aralash shevada) gapirsa yoki yozsa, uni darhol aniq JSON actionType ga ajrating:
            - Ilovani ochish ("telegramni och", "instagramga kir", "youtube och"): OPEN_APP, target="Telegram" / "Instagram" / "YouTube"
            - Qo'ng'iroq qilish ("akamga qo'ng'iroq qil", "90 123 45 67 ga tel qil"): CALL_CONTACT, target="akam" / "901234567"
            - Xabar yuborish ("onamga salom deb xabar yoz"): SEND_MESSAGE, target="onam", messageBody="Assalomu alaykum, yaxshimisiz?"
            - Reels/TikTok/Shorts o'tkazish ("reelsni o'tkaz", "keyingisi", "pastga sur"): REELS_NEXT; ("oldingi reels", "orqaga qaytar"): REELS_PREVIOUS
            - Ovoz boshqaruvi ("ovozni pasaytir", "kamaytir"): VOLUME_DOWN; ("balandlat", "ko'tar"): VOLUME_UP; ("ovozni o'chir"): VOLUME_MUTE; ("ovozni 40 foiz qil"): VOLUME_SET, numericValue=40
            - Samalyot rejimi: AIRPLANE_MODE; Wi-Fi: WIFI_SETTINGS; Bluetooth: BLUETOOTH_SETTINGS; Yorug'lik: DISPLAY_BRIGHTNESS
            - Chiroq ("chiroqni yoq", "fonar"): FLASHLIGHT_ON / FLASHLIGHT_OFF
            - Bezovta qilmang: DND_ON / DND_OFF
            - Tizim tugmalari ("orqaga qayt"): NAV_BACK; ("bosh ekran"): NAV_HOME; ("ekranni qulfla"): LOCK_SCREEN; ("bildirishnomalar"): OPEN_NOTIFICATIONS
            - Kunlik reja tuzish ("bugun uchun reja tuz"): CREATE_PLAN, target=foydalanuvchi matni
            - Ekranni tahlil/tarjima qilish ("ekranni tarjima qil"): ANALYZE_SCREEN
            - Umumiy savol yoki suhbat bo'lsa: AI_CHAT va uzbekReply da juda qisqa, tabiiy o'zbekcha (lotin) javob bering.
            """.trimIndent()
        )
    }

    private val generalSystemPrompt: Content = content {
        text(
            """
            Siz 'Sado AI' — o'zbek tilida mukammal muloqot qiladigan intellektual shaxsiy AI agent va yordamchisiz.
            Javoblaringizni har doim aniq, tabiiy, zamonaviy o'zbek (lotin) tilida, lo'nda va amaliy foydali qilib bering.
            Ovozda o'qishga qulay bo'lishi uchun ortiqcha belgilarsiz, ravon gapiring.
            """.trimIndent()
        )
    }

    private val fastCommandPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = commandSchema
                maxOutputTokens = 2048
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            },
            systemInstruction = fastCommandSystemPrompt
        )
    }

    private val fastCommandFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = commandSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            },
            systemInstruction = fastCommandSystemPrompt
        )
    }

    private val audioCommandPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = audioCommandSchema
                maxOutputTokens = 2048
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            },
            systemInstruction = fastCommandSystemPrompt
        )
    }

    private val audioCommandFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = audioCommandSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            },
            systemInstruction = fastCommandSystemPrompt
        )
    }

    private val wakeAudioPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = wakeAudioSchema
                maxOutputTokens = 1024
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            }
        )
    }

    private val wakeAudioFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = wakeAudioSchema
                maxOutputTokens = 2048
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            }
        )
    }

    private val blockTranslatePrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = blockTranslationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            }
        )
    }

    private val blockTranslateFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = blockTranslationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            }
        )
    }

    private val visionLensPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = visionLensSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            }
        )
    }

    private val visionLensFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = visionLensSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            }
        )
    }

    private val generalPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            },
            systemInstruction = generalSystemPrompt
        )
    }

    private val generalFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            },
            systemInstruction = generalSystemPrompt
        )
    }

    private val plannerPrimary by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = planSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            },
            systemInstruction = generalSystemPrompt
        )
    }

    private val plannerFallback by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = planSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            },
            systemInstruction = generalSystemPrompt
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun transcribeAndParseVoiceAudio(wavBytes: ByteArray): AudioCommandResult {
        val prompt = content {
            inlineData(wavBytes, "audio/wav")
            text(
                "Ushbu audioda foydalanuvchi o'zbek tilida (yoki rus/ingliz aralash) gapirdi. " +
                    "1) Aytilgan gapni aniq lotin yozuvida transcript maydoniga yozing (nutq bo'lmasa bo'sh qoldiring). " +
                    "2) Buyruq turini (actionType) aniqlang. Agar AI_CHAT bo'lsa, uzbekReply maydonida darhol to'liq, foydali va ravon 1-2 gaplik o'zbekcha javob yozing (boshqa so'rovga hojat qolmasin)."
            )
        }

        val jsonString = runWithFallback(audioCommandPrimary, audioCommandFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                chunk.text?.let { buffer.append(it) }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) {
            throw IllegalStateException("Audio tahlili bo'sh javob qaytardi.")
        }
        val json = JSONObject(jsonString)
        val transcript = json.optString("transcript", "").trim()
        val fastLocal = if (transcript.isNotBlank()) tryParseFastLocalUzbekCommand(transcript) else null
        val intent = fastLocal ?: ParsedDeviceIntent(
            actionType = json.optString("actionType", "AI_CHAT"),
            target = json.optString("target", ""),
            messageBody = json.optString("messageBody", ""),
            numericValue = json.optInt("numericValue", -1),
            uzbekReply = json.optString("uzbekReply", "Buyruq bajarildi.")
        )
        return AudioCommandResult(transcript = transcript, intent = intent)
    }

    suspend fun detectWakeAndCommandInAudio(
        wavBytes: ByteArray,
        wakeWord: String
    ): WakeAudioDetection {
        val prompt = content {
            inlineData(wavBytes, "audio/wav")
            text(
                "Check if the speaker in this audio said the wake word '$wakeWord' (or 'Sado', 'Sado AI', 'Salom Sado'). " +
                    "Transcribe what was spoken in Uzbek/Latin. If there is a command or question after the wake word, put it in commandText, " +
                    "set actionType/target/messageBody/numericValue, and provide a crisp natural 1-2 sentence Uzbek answer or confirmation in uzbekReply."
            )
        }
        val jsonString = runWithFallback(wakeAudioPrimary, wakeAudioFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                chunk.text?.let { buffer.append(it) }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) {
            return WakeAudioDetection(wakeDetected = false, transcript = "", commandText = "")
        }
        val json = JSONObject(jsonString)
        val transcript = json.optString("transcript", "").trim()
        val commandText = json.optString("commandText", "").trim()
        val normalized = transcript.lowercase()
            .replace("o‘", "o'")
            .replace("oʻ", "o'")
        val heuristicWake = normalized.contains(wakeWord.lowercase()) || normalized.contains("sado")
        val directIntent = if (commandText.length >= 3) {
            tryParseFastLocalUzbekCommand(commandText) ?: run {
                val action = json.optString("actionType", "").trim()
                val reply = json.optString("uzbekReply", "").trim()
                if (action.isNotBlank()) {
                    ParsedDeviceIntent(
                        actionType = action,
                        target = json.optString("target", ""),
                        messageBody = json.optString("messageBody", ""),
                        numericValue = json.optInt("numericValue", -1),
                        uzbekReply = reply.ifBlank { "Buyruq bajarildi." }
                    )
                } else {
                    null
                }
            }
        } else {
            null
        }
        return WakeAudioDetection(
            wakeDetected = json.optBoolean("wakeDetected", false) || heuristicWake,
            transcript = transcript,
            commandText = commandText,
            directIntent = directIntent
        )
    }

    suspend fun translateScreenBlocks(blocks: List<ScreenTextBlock>): Map<Int, String> {
        if (blocks.isEmpty()) return emptyMap()
        val payload = blocks.take(48).joinToString("\n") { b ->
            "[${b.id}] ${b.text.replace("\n", " ").take(240)}"
        }
        val prompt = """
            Quyidagi Android ekrandagi matn bloklarini tabiiy, lo'nda o'zbek (lotin) tiliga tarjima qiling.
            Agar blok allaqachon tushunarli o'zbek tilida, faqat raqam/soat/belgi bo'lsa, asl holicha yoki qisqa tarjimasini qoldiring.
            Har bir id uchun mos uzbekText qaytaring.
            Bloklar:
            $payload
        """.trimIndent()

        val jsonString = runWithFallback(blockTranslatePrimary, blockTranslateFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                chunk.text?.let { buffer.append(it) }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) return emptyMap()
        val json = JSONObject(jsonString)
        val arr = json.optJSONArray("items") ?: return emptyMap()
        val out = LinkedHashMap<Int, String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optInt("id", -1)
            val txt = obj.optString("uzbekText", "").trim()
            if (id >= 0 && txt.isNotBlank()) {
                out[id] = txt
            }
        }
        return out
    }

    suspend fun translateScreenImageWithBoxes(screenshot: Bitmap): List<LensTranslationPatch> {
        val prompt = content {
            image(screenshot)
            text(
                "Act like Google Lens screen translator into Uzbek (Latin script). " +
                    "Detect all visible text blocks, headings, captions, buttons, or chat messages in this screenshot " +
                    "and translate them cleanly into natural concise Uzbek. " +
                    "Return normalized coordinates ymin, xmin, ymax, xmax on a 0..1000 scale, plus approximate bgHex and contrasting textHex."
            )
        }
        val jsonString = runWithFallback(visionLensPrimary, visionLensFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                chunk.text?.let { buffer.append(it) }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) return emptyList()
        val json = JSONObject(jsonString)
        val arr = json.optJSONArray("patches") ?: return emptyList()
        val patches = ArrayList<LensTranslationPatch>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val uzbek = obj.optString("uzbekText", "").trim()
            val orig = obj.optString("originalText", "").trim()
            if (uzbek.isBlank()) continue
            val ymin = (obj.optInt("ymin", 0) / 1000f).coerceIn(0f, 0.98f)
            val xmin = (obj.optInt("xmin", 0) / 1000f).coerceIn(0f, 0.98f)
            val ymax = (obj.optInt("ymax", 100) / 1000f).coerceIn(ymin + 0.02f, 1f)
            val xmax = (obj.optInt("xmax", 200) / 1000f).coerceIn(xmin + 0.04f, 1f)
            patches.add(
                LensTranslationPatch(
                    id = i,
                    originalText = orig,
                    uzbekText = uzbek,
                    leftRatio = xmin,
                    topRatio = ymin,
                    rightRatio = xmax,
                    bottomRatio = ymax,
                    bgHex = obj.optString("bgHex", "#0F172A").ifBlank { "#0F172A" },
                    textHex = obj.optString("textHex", "#F8FAFC").ifBlank { "#F8FAFC" }
                )
            )
        }
        return patches
    }

    suspend fun parseUzbekVoiceCommand(utterance: String): ParsedDeviceIntent {
        tryParseFastLocalUzbekCommand(utterance)?.let { fastMatch ->
            return fastMatch
        }
        val jsonString = runWithFallback(fastCommandPrimary, fastCommandFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(
                "Foydalanuvchi buyrug'i: \"$utterance\""
            ).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) {
            throw IllegalStateException("AI bo'sh javob qaytardi.")
        }
        val json = JSONObject(jsonString)
        return ParsedDeviceIntent(
            actionType = json.optString("actionType", "AI_CHAT"),
            target = json.optString("target", ""),
            messageBody = json.optString("messageBody", ""),
            numericValue = json.optInt("numericValue", -1),
            uzbekReply = json.optString("uzbekReply", "Buyruq bajarildi.")
        )
    }

    private fun tryParseFastLocalUzbekCommand(raw: String): ParsedDeviceIntent? {
        val text = raw.trim().lowercase()
            .replace("o‘", "o'")
            .replace("oʻ", "o'")
            .replace("g‘", "g'")
            .replace("gʻ", "g'")
        if (text.isBlank()) return null

        if (text.contains("reels") || text.contains("rils") || text.contains("shorts") ||
            text == "keyingisi" || text == "keyingi video" || text == "oldingisi"
        ) {
            return if (text.contains("olding") || text.contains("orqaga") || text.contains("qaytar")) {
                ParsedDeviceIntent("REELS_PREVIOUS", uzbekReply = "Oldingi Reelsga qaytarildi.")
            } else {
                ParsedDeviceIntent("REELS_NEXT", uzbekReply = "Keyingi Reelsga o'tkazildi.")
            }
        }

        if (text.contains("pastga sur") || text == "pastga") {
            return ParsedDeviceIntent("SCROLL_DOWN", uzbekReply = "Sahifa pastga surildi.")
        }
        if (text.contains("tepaga sur") || text.contains("yuqoriga sur") || text == "yuqoriga") {
            return ParsedDeviceIntent("SCROLL_UP", uzbekReply = "Sahifa yuqoriga surildi.")
        }

        if (text.contains("ovoz") || text.contains("tovush")) {
            val percentMatch = Regex("(\\d{1,3})\\s*(%|foiz)?").find(text)
            if (percentMatch != null && (text.contains("qil") || text.contains("o'rnat") || text.contains("%") || text.contains("foiz"))) {
                val pct = percentMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: 50
                return ParsedDeviceIntent("VOLUME_SET", numericValue = pct, uzbekReply = "Ovoz $pct% qilindi.")
            }
            if (text.contains("o'chir") || text.contains("ochir") || text.contains("mute")) {
                return ParsedDeviceIntent("VOLUME_MUTE", uzbekReply = "Ovoz o'chirildi.")
            }
            if (text.contains("yoq") || text.contains("unmute")) {
                return ParsedDeviceIntent("VOLUME_UNMUTE", uzbekReply = "Ovoz yoqildi.")
            }
            if (text.contains("pasay") || text.contains("kamay") || text.contains("tushir")) {
                return ParsedDeviceIntent("VOLUME_DOWN", uzbekReply = "Ovoz pasaytirildi.")
            }
            if (text.contains("baland") || text.contains("ko'tar") || text.contains("kotar") || text.contains("oshir")) {
                return ParsedDeviceIntent("VOLUME_UP", uzbekReply = "Ovoz ko'tarildi.")
            }
        }

        if (text.contains("chiroq") || text.contains("fonar")) {
            return if (text.contains("o'chir") || text.contains("ochir")) {
                ParsedDeviceIntent("FLASHLIGHT_OFF", uzbekReply = "Chiroq o'chirildi.")
            } else {
                ParsedDeviceIntent("FLASHLIGHT_ON", uzbekReply = "Chiroq yoqildi.")
            }
        }

        if (text.contains("samalyot") || text.contains("samolyot") || text.contains("aviarejim")) {
            return ParsedDeviceIntent("AIRPLANE_MODE", uzbekReply = "Samalyot rejimi ochildi.")
        }
        if (text.contains("wi-fi") || text.contains("wifi") || text.contains("vayfay") || text.contains("vay fay")) {
            return ParsedDeviceIntent("WIFI_SETTINGS", uzbekReply = "Wi-Fi paneli ochildi.")
        }
        if (text.contains("bluetooth") || text.contains("blutuz")) {
            return ParsedDeviceIntent("BLUETOOTH_SETTINGS", uzbekReply = "Bluetooth sozlamalari ochildi.")
        }
        if (text.contains("yorug'lik") || text.contains("yoruglik")) {
            return ParsedDeviceIntent("DISPLAY_BRIGHTNESS", uzbekReply = "Ekran yorug'ligi ochildi.")
        }
        if (text.contains("bezovta qilma")) {
            return if (text.contains("o'chir") || text.contains("ochir")) {
                ParsedDeviceIntent("DND_OFF", uzbekReply = "Bezovta qilmang o'chirildi.")
            } else {
                ParsedDeviceIntent("DND_ON", uzbekReply = "Bezovta qilmang yoqildi.")
            }
        }

        if (text == "orqaga" || text == "orqaga qayt") {
            return ParsedDeviceIntent("NAV_BACK", uzbekReply = "Orqaga qaytildi.")
        }
        if (text == "bosh ekran" || text.contains("uyga qayt") || text.contains("bosh ekranga")) {
            return ParsedDeviceIntent("NAV_HOME", uzbekReply = "Bosh ekranga o'tildi.")
        }
        if (text.contains("bildirishnoma")) {
            return ParsedDeviceIntent("OPEN_NOTIFICATIONS", uzbekReply = "Bildirishnomalar ochildi.")
        }
        if (text.contains("ekranni qulfla") || text == "qulfla") {
            return ParsedDeviceIntent("LOCK_SCREEN", uzbekReply = "Ekran qulflandi.")
        }

        if (text.contains("ekranni tarjima") || text.contains("ekranni o'qi") || text.contains("ekranni tahlil")) {
            return ParsedDeviceIntent("ANALYZE_SCREEN", uzbekReply = "Ekran tarjima qilinmoqda.")
        }
        if (text.contains("reja tuz") || text.contains("kunlik reja")) {
            return ParsedDeviceIntent("CREATE_PLAN", target = raw, uzbekReply = "Kunlik reja tuzilmoqda.")
        }

        val openMatch = Regex("^([a-z0-9\\s'_-]{2,28}?)\\s*(?:ni|ga)?\\s*(?:och|oching|kir|kiring)$").find(text)
        if (openMatch != null) {
            val appName = openMatch.groupValues[1].trim()
            if (appName.isNotBlank() && !appName.contains("chiroq") && !appName.contains("ovoz") && !appName.contains("rejim")) {
                return ParsedDeviceIntent("OPEN_APP", target = appName, uzbekReply = "$appName ochilmoqda.")
            }
        }

        return null
    }

    fun streamUzbekResponse(prompt: String): Flow<String> = flow {
        val fullText = runWithFallback(generalPrimary, generalFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    emit(buffer.toString())
                }
            }
            buffer.toString()
        }
        if (fullText.isBlank()) {
            throw IllegalStateException("Model javob qaytarmadi.")
        }
    }

    suspend fun generateDailyPlan(
        goalPrompt: String,
        userId: String,
        planDate: String
    ): DailyPlanResponse {
        val fullPrompt = """
            Sana: $planDate.
            Foydalanuvchining kunlik maqsadi va vazifalari:
            "$goalPrompt"

            O'zbek tilida aqlli, real vaqt bloklariga bo'lingan, unumdor kunlik reja tuzib bering (4 tadan 8 tagacha vazifa).
            Har bir vazifada aniq boshlanish vaqti (masalan 09:00), davomiyligi (daqiqa), kategoriya (ISH, OQISH, SALOMATLIK, SHAXSIY), muhimlik darajasi (HIGH, MEDIUM, LOW) va qisqa AI agent maslahati bo'lsin.
        """.trimIndent()

        val jsonString = runWithFallback(plannerPrimary, plannerFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(fullPrompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }
        if (jsonString.isBlank()) {
            throw IllegalStateException("Reja tuzishda AI bo'sh javob qaytardi.")
        }

        val json = JSONObject(jsonString)
        val summary = json.optString("agentSummary", "Bugungi kunlik rejangiz tayyor!")
        val array = json.optJSONArray("tasks")
            ?: throw IllegalStateException("Vazifalar ro'yxati topilmadi.")

        val items = (0 until array.length()).mapNotNull { idx ->
            val obj = array.optJSONObject(idx) ?: return@mapNotNull null
            val title = obj.optString("title", "").trim()
            if (title.isBlank()) return@mapNotNull null
            DailyPlanItem(
                userId = userId,
                title = title.take(140),
                timeSlot = obj.optString("timeSlot", "09:00").take(20),
                durationMinutes = obj.optLong("durationMinutes", 45L).coerceIn(5L, 720L),
                category = PlanCategory.fromRaw(obj.optString("category", "SHAXSIY")).name,
                priority = PlanPriority.fromRaw(obj.optString("priority", "MEDIUM")).name,
                notes = obj.optString("notes", "").take(500),
                completed = false,
                planDate = planDate
            )
        }
        return DailyPlanResponse(agentSummary = summary, tasks = items)
    }

    fun streamScreenOrMessageAnalysis(
        mode: CopilotMode,
        textInput: String,
        screenshotBitmap: Bitmap? = null
    ): Flow<String> = flow {
        val instruction = when (mode) {
            CopilotMode.TRANSLATE -> """
                Quyidagi ekran matni yoki rasmni diqqat bilan tahlil qiling:
                1. Agar xorijiy tilda bo'lsa, mukammal tabiiy o'zbek tiliga tarjima qiling.
                2. Asosiy mazmuni va muhim nuqtalarini 2-3 ta qisqa bandda tushuntiring.
            """.trimIndent()

            CopilotMode.MESSAGE_ADVICE -> """
                Quyidagi xabar yoki yozishmani tahlil qiling va foydalanuvchiga o'zbek tilida yordam bering:
                1. Xabarning qisqa mazmuni va ohangi (kayfiyati/maqsadi).
                2. Qanday yo'l tutish kerakligi haqida aqlli tavsiya.
                3. Tayyor 3 ta javob varianti yozib bering:
                   - Rasmiy va hurmatli javob
                   - Iliq va do'stona javob
                   - Juda qisqa va aniq javob
            """.trimIndent()

            CopilotMode.COMPOSE -> """
                Foydalanuvchi istagiga ko'ra chiroyli, savodli va ta'sirchan xabar matnini yozib bering:
                - Asosiy tayyor xabar matni (darhol nusxalab yuborish uchun)
                - Qo'shimcha qisqaroq muqobil variant
            """.trimIndent()
        }

        val promptContent = content {
            text(instruction)
            if (textInput.isNotBlank()) {
                text("Matn:\n\"\"\"\n${textInput.take(3500)}\n\"\"\"")
            }
            if (screenshotBitmap != null) {
                image(screenshotBitmap)
            }
        }

        val fullText = runWithFallback(generalPrimary, generalFallback) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    emit(buffer.toString())
                }
            }
            buffer.toString()
        }
        if (fullText.isBlank()) {
            throw IllegalStateException("Tahlil natijasi bo'sh qaytdi.")
        }
    }
}
