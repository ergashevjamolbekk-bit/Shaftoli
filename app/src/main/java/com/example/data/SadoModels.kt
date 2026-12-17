package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class PlanCategory(val labelUz: String) {
    ISH("Ish"),
    OQISH("O'qish"),
    SALOMATLIK("Salomatlik"),
    SHAXSIY("Shaxsiy");

    companion object {
        fun fromRaw(raw: String): PlanCategory =
            enumValues<PlanCategory>().firstOrNull { it.name == raw.uppercase() } ?: SHAXSIY
    }
}

enum class PlanPriority(val labelUz: String) {
    HIGH("Muhim"),
    MEDIUM("O'rta"),
    LOW("Oddiy");

    companion object {
        fun fromRaw(raw: String): PlanPriority =
            enumValues<PlanPriority>().firstOrNull { it.name == raw.uppercase() } ?: MEDIUM
    }
}

@Keep
@IgnoreExtraProperties
data class DailyPlanItem(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val timeSlot: String = "09:00",
    val durationMinutes: Long = 30L,
    val category: String = PlanCategory.SHAXSIY.name,
    val priority: String = PlanPriority.MEDIUM.name,
    val notes: String = "",
    val completed: Boolean = false,
    val planDate: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CommandLog(
    @DocumentId val id: String = "",
    val userId: String = "",
    val utterance: String = "",
    val actionType: String = "AI_CHAT",
    val assistantReply: String = "",
    val executed: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null
)
