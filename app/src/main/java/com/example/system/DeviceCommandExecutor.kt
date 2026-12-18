package com.example.system

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

private const val TAG = "DeviceCommandExecutor"

data class ParsedDeviceIntent(
    val actionType: String,
    val target: String = "",
    val messageBody: String = "",
    val numericValue: Int = -1,
    val uzbekReply: String = ""
)

data class ExecutionOutcome(
    val executed: Boolean,
    val statusMessage: String,
    val requiresAccessibility: Boolean = false
)

class DeviceCommandExecutor(private val context: Context) {

    val appContext: Context get() = context.applicationContext

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun execute(intent: ParsedDeviceIntent): ExecutionOutcome {
        return when (intent.actionType) {
            "OPEN_APP" -> openAppByName(intent.target)
            "CALL_CONTACT" -> dialContactOrNumber(intent.target)
            "SEND_MESSAGE" -> sendMessage(intent.target, intent.messageBody)
            "REELS_NEXT" -> runAccessibilityGesture("Keyingi Reels/video o'tkazildi.") {
                it.swipeNextReel()
            }
            "REELS_PREVIOUS" -> runAccessibilityGesture("Oldingi Reels/videoga qaytarildi.") {
                it.swipePreviousReel()
            }
            "SCROLL_DOWN" -> runAccessibilityGesture("Sahifa pastga surildi.") { it.scrollDown() }
            "SCROLL_UP" -> runAccessibilityGesture("Sahifa yuqoriga surildi.") { it.scrollUp() }
            "NAV_BACK" -> runAccessibilityGesture("Orqaga qaytildi.") { it.navigateBack() }
            "NAV_HOME" -> runAccessibilityGesture("Bosh ekranga o'tildi.") { it.navigateHome() }
            "NAV_RECENTS" -> runAccessibilityGesture("Oxirgi ilovalar ochildi.") { it.openRecents() }
            "OPEN_NOTIFICATIONS" -> runAccessibilityGesture("Bildirishnomalar paneli ochildi.") {
                it.openNotifications()
            }
            "LOCK_SCREEN" -> runAccessibilityGesture("Ekran qulflandi.") { it.lockScreen() }
            "VOLUME_UP" -> adjustVolume(AudioManager.ADJUST_RAISE, "Ovoz ko'tarildi.")
            "VOLUME_DOWN" -> adjustVolume(AudioManager.ADJUST_LOWER, "Ovoz pasaytirildi.")
            "VOLUME_MUTE" -> adjustVolume(AudioManager.ADJUST_MUTE, "Ovoz o'chirildi.")
            "VOLUME_UNMUTE" -> adjustVolume(AudioManager.ADJUST_UNMUTE, "Ovoz yoqildi.")
            "VOLUME_SET" -> setVolumePercent(intent.numericValue)
            "FLASHLIGHT_ON" -> setFlashlight(true)
            "FLASHLIGHT_OFF" -> setFlashlight(false)
            "AIRPLANE_MODE" -> openAirplaneSettings()
            "WIFI_SETTINGS" -> openWifiPanel()
            "BLUETOOTH_SETTINGS" -> openBluetoothSettings()
            "DISPLAY_BRIGHTNESS" -> openDisplaySettings()
            "DND_ON" -> setDoNotDisturb(true)
            "DND_OFF" -> setDoNotDisturb(false)
            else -> ExecutionOutcome(
                executed = false,
                statusMessage = intent.uzbekReply
            )
        }
    }

    fun getCurrentMediaVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur * 100) / max
    }

    fun setVolumePercent(percent: Int): ExecutionOutcome {
        return try {
            val clamped = percent.coerceIn(0, 100)
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetVol = (max * clamped) / 100
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, AudioManager.FLAG_SHOW_UI)
            ExecutionOutcome(true, "Media ovozi $clamped% ga o'rnatildi.")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to set stream volume", e)
            ExecutionOutcome(false, "Ovozni o'zgartirib bo'lmadi: qurilma ruxsat bermadi.")
        }
    }

    private fun adjustVolume(direction: Int, message: String): ExecutionOutcome {
        return try {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                direction,
                AudioManager.FLAG_SHOW_UI
            )
            ExecutionOutcome(true, message)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to adjust stream volume", e)
            ExecutionOutcome(false, "Ovozni o'zgartirib bo'lmadi: qurilma ruxsat bermadi.")
        }
    }

    fun setFlashlight(enabled: Boolean): ExecutionOutcome {
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (cameraId != null) {
                cameraManager.setTorchMode(cameraId, enabled)
                ExecutionOutcome(true, if (enabled) "Chiroq yoqildi." else "Chiroq o'chirildi.")
            } else {
                ExecutionOutcome(false, "Qurilmada chiroq (flash) topilmadi.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Flashlight error", e)
            ExecutionOutcome(false, "Chiroqni boshqarib bo'lmadi: ${e.localizedMessage}")
        }
    }

    fun openAirplaneSettings(): ExecutionOutcome {
        SadoAccessibilityService.instance?.openQuickSettings()
        val intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return launchSettingsIntent(
            intent,
            "Samalyot rejimi sozlamalari ochildi (Android xavfsizligi sababli tugmani bir marta bosib tasdiqlang)."
        )
    }

    fun openWifiPanel(): ExecutionOutcome {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        return launchSettingsIntent(intent, "Wi-Fi va internet paneli ochildi.")
    }

    fun openBluetoothSettings(): ExecutionOutcome {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return launchSettingsIntent(intent, "Bluetooth sozlamalari ochildi.")
    }

    fun openDisplaySettings(): ExecutionOutcome {
        val intent = Intent(Settings.ACTION_DISPLAY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return launchSettingsIntent(intent, "Ekran va yorug'lik sozlamalari ochildi.")
    }

    fun setDoNotDisturb(enabled: Boolean): ExecutionOutcome {
        return if (notificationManager.isNotificationPolicyAccessGranted) {
            notificationManager.setInterruptionFilter(
                if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            ExecutionOutcome(
                true,
                if (enabled) "Bezovta qilmang rejimi yoqildi." else "Bezovta qilmang rejimi o'chirildi."
            )
        } else {
            val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            launchSettingsIntent(
                intent,
                "Bezovta qilmang rejimini boshqarish uchun ruxsat oynasi ochildi."
            )
        }
    }

    private fun launchSettingsIntent(intent: Intent, successMessage: String): ExecutionOutcome {
        return try {
            context.startActivity(intent)
            ExecutionOutcome(true, successMessage)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open settings", e)
            ExecutionOutcome(false, "Tizim sozlamalarini ochib bo'lmadi.")
        }
    }

    private fun runAccessibilityGesture(
        successMessage: String,
        block: (SadoAccessibilityService) -> Boolean
    ): ExecutionOutcome {
        val service = SadoAccessibilityService.instance
            ?: return ExecutionOutcome(
                executed = false,
                statusMessage = if (SadoAccessibilityService.isEnabledInSystemSettings(context)) {
                    "Maxsus imkoniyatlarda Sado AI yoqilgan, lekin APK yangilangani uchun tizim xizmatni qayta ulamadi. Sozlamadan Sado AI ni bir marta o'chirib, qayta yoqing."
                } else {
                    "Bu amal uchun Sado Boshqaruv (Accessibility) xizmatini yoqish kerak."
                },
                requiresAccessibility = true
            )
        val ok = block(service)
        return if (ok) {
            ExecutionOutcome(true, successMessage)
        } else {
            ExecutionOutcome(false, "Amalni bajarish imkoni bo'lmadi.")
        }
    }

    fun listInstalledAppLabels(limit: Int = 32): String {
        return try {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = pm.queryIntentActivities(mainIntent, 0)
            activities.mapNotNull { info ->
                val label = info.loadLabel(pm).toString().trim()
                val pkg = info.activityInfo?.packageName.orEmpty()
                if (label.isNotBlank() && pkg != context.packageName) label else null
            }.distinct().take(limit).joinToString(", ")
        } catch (_: Throwable) {
            ""
        }
    }

    fun findPackageForAppName(rawQuery: String): String? {
        val cleaned = normalizeUzbekTarget(rawQuery)
        if (cleaned.isBlank()) return null
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(mainIntent, 0)
        return activities
            .map { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString()
                val pkg = resolveInfo.activityInfo.packageName
                val score = matchAppScore(cleaned, label.lowercase(), pkg.lowercase())
                Triple(pkg, label, score)
            }
            .filter { it.third > 0 }
            .maxByOrNull { it.third }
            ?.first
    }

    fun openAppByName(rawQuery: String): ExecutionOutcome {
        val cleaned = normalizeUzbekTarget(rawQuery)
        if (cleaned.isBlank()) {
            return ExecutionOutcome(false, "Qaysi ilovani ochishni aniqlab bo'lmadi.")
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(mainIntent, 0)

        val matched = activities
            .map { resolveInfo ->
                val label = resolveInfo.loadLabel(pm).toString()
                val pkg = resolveInfo.activityInfo.packageName
                val score = matchAppScore(cleaned, label.lowercase(), pkg.lowercase())
                Triple(pkg, label, score)
            }
            .filter { it.third > 0 }
            .maxByOrNull { it.third }

        if (matched != null) {
            val launchIntent = pm.getLaunchIntentForPackage(matched.first)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (launchIntent != null) {
                return try {
                    context.startActivity(launchIntent)
                    ExecutionOutcome(true, "${matched.second} ilovasi ochildi.")
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to launch package ${matched.first}", e)
                    ExecutionOutcome(false, "${matched.second} ilovasini ochib bo'lmadi.")
                }
            }
        }
        return ExecutionOutcome(false, "«$rawQuery» nomli ilova qurilmada topilmadi.")
    }

    private fun matchAppScore(query: String, label: String, pkg: String): Int {
        if (label == query) return 100
        if (label.startsWith(query)) return 85
        if (label.contains(query)) return 70
        if (query.contains(label) && label.length >= 2) return 60
        if (pkg.contains(query) && query.length >= 2) return 45

        val aliases = mapOf(
            "sozlamalar" to listOf("settings", "sozlama"),
            "kamera" to listOf("camera"),
            "galereya" to listOf("gallery", "photos"),
            "telefon" to listOf("phone", "dialer"),
            "xabarlar" to listOf("messages", "sms"),
            "kalkulyator" to listOf("calculator"),
            "taqvim" to listOf("calendar"),
            "soat" to listOf("clock"),
            "brauzer" to listOf("chrome", "browser"),
            "xarita" to listOf("maps"),
            "vatsap" to listOf("whatsapp"),
            "aka" to listOf("aka")
        )
        for ((uzKey, engList) in aliases) {
            if (query.contains(uzKey) && engList.any { label.contains(it) || pkg.contains(it) }) {
                return 75
            }
        }
        return 0
    }

    private fun dialContactOrNumber(rawTarget: String): ExecutionOutcome {
        val cleaned = normalizeUzbekTarget(rawTarget)
        val digits = cleaned.filter { it.isDigit() || it == '+' }
        val phoneNumber = if (digits.length >= 3) {
            digits
        } else {
            findContactPhone(cleaned)
        }
        return try {
            if (!phoneNumber.isNullOrBlank()) {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber")).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(dialIntent)
                ExecutionOutcome(true, "$rawTarget raqamiga qo'ng'iroq oynasi ochildi.")
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(dialIntent)
                ExecutionOutcome(
                    true,
                    "Kontaktlarni izlash ruxsati berilmagan; qo'ng'iroq oynasi ochildi."
                )
            } else {
                ExecutionOutcome(false, "«$rawTarget» kontakti topilmadi.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open dialer", e)
            ExecutionOutcome(false, "Qo'ng'iroq ilovasini ochib bo'lmadi.")
        }
    }

    private fun sendMessage(rawTarget: String, body: String): ExecutionOutcome {
        val cleaned = normalizeUzbekTarget(rawTarget)
        val digits = cleaned.filter { it.isDigit() || it == '+' }
        val phoneNumber = if (digits.length >= 3) digits else findContactPhone(cleaned)

        return try {
            if (!phoneNumber.isNullOrBlank()) {
                val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phoneNumber")).apply {
                    putExtra("sms_body", body)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(smsIntent)
                ExecutionOutcome(true, "$rawTarget uchun xabar oynasi tayyorlandi.")
            } else {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, body)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                val chooser = Intent.createChooser(shareIntent, "Xabarni yuborish").apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(chooser)
                ExecutionOutcome(true, "Xabar matni yuborish uchun tayyorlandi.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open messaging app", e)
            ExecutionOutcome(false, "Xabar ilovasini ochib bo'lmadi.")
        }
    }

    private fun findContactPhone(nameQuery: String): String? {
        if (nameQuery.isBlank()) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$nameQuery%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(1)
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Contact lookup failed", e)
            null
        }
    }

    private fun normalizeUzbekTarget(raw: String): String {
        var out = raw.trim().lowercase()
        val suffixes = listOf(
            "ilovasidan", "ilovasini", "ilovasiga", "ilovada", "ilova",
            "dasturidan", "dasturini", "dasturiga", "dastur",
            "dan", "ni", "ga", "ka", "qa", "da", "'"
        )
        var changed = true
        while (changed) {
            changed = false
            for (s in suffixes) {
                if (out.endsWith(s) && out.length > s.length + 1) {
                    out = out.removeSuffix(s).trim()
                    changed = true
                    break
                }
            }
        }
        return out
    }
}
