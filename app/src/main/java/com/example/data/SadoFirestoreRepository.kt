package com.example.data

import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class SadoFirestoreRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {

    private fun requireUserId(expectedUserId: String): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Firestore ga ulanish uchun Google hisobiga kiring.")
        check(uid == expectedUserId) { "Foydalanuvchi sessiyasi o'zgardi." }
        return uid
    }

    fun observeDailyPlans(userId: String): Flow<List<DailyPlanItem>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/daily_plans"
        emitAll(
            db.collection("users").document(uid).collection("daily_plans")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        DailyPlanItem::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedWith(compareBy<DailyPlanItem> { it.completed }.thenBy { it.timeSlot })
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeCommandLogs(userId: String): Flow<List<CommandLog>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/command_logs"
        emitAll(
            db.collection("users").document(uid).collection("command_logs")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CommandLog::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.createdAt?.seconds ?: Long.MAX_VALUE }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun addDailyPlanItems(userId: String, items: List<DailyPlanItem>): Result<Unit> {
        val colPath = "users/$userId/daily_plans"
        return try {
            val uid = requireUserId(userId)
            require(items.isNotEmpty()) { "Reja elementlari bo'sh bo'lmasligi kerak." }
            val batch = db.batch()
            val collection = db.collection("users").document(uid).collection("daily_plans")
            for (item in items) {
                val safeTitle = item.title.trim().take(140)
                if (safeTitle.isEmpty()) continue
                val safeSlot = item.timeSlot.trim().ifBlank { "09:00" }.take(20)
                val safeDuration = item.durationMinutes.coerceIn(5L, 720L)
                val safeCategory = PlanCategory.fromRaw(item.category).name
                val safePriority = PlanPriority.fromRaw(item.priority).name
                val safeNotes = item.notes.trim().take(500)
                val safeDate = item.planDate.trim().ifBlank { "2026-12-17" }.take(20)

                val docRef = collection.document()
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("title", safeTitle)
                    put("timeSlot", safeSlot)
                    put("durationMinutes", safeDuration)
                    put("category", safeCategory)
                    put("priority", safePriority)
                    if (safeNotes.isNotBlank()) put("notes", safeNotes)
                    put("completed", false)
                    put("planDate", safeDate)
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                batch.set(docRef, payload)
            }
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, colPath)
            Result.failure(e)
        }
    }

    suspend fun togglePlanCompletion(
        userId: String,
        planId: String,
        completed: Boolean
    ): Result<Unit> {
        val docPath = "users/$userId/daily_plans/$planId"
        return try {
            val uid = requireUserId(userId)
            require(planId.isNotBlank()) { "Reja ID bo'sh." }
            db.collection("users").document(uid)
                .collection("daily_plans").document(planId)
                .update(
                    mapOf(
                        "completed" to completed,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deletePlan(userId: String, planId: String): Result<Unit> {
        val docPath = "users/$userId/daily_plans/$planId"
        return try {
            val uid = requireUserId(userId)
            require(planId.isNotBlank()) { "Reja ID bo'sh." }
            db.collection("users").document(uid)
                .collection("daily_plans").document(planId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun logCommand(
        userId: String,
        utterance: String,
        actionType: String,
        assistantReply: String,
        executed: Boolean
    ): Result<Unit> {
        val colPath = "users/$userId/command_logs"
        return try {
            val uid = requireUserId(userId)
            val safeUtterance = utterance.trim().take(500)
            if (safeUtterance.isEmpty()) return Result.success(Unit)
            val docRef = db.collection("users").document(uid)
                .collection("command_logs").document()
            val payload = mapOf(
                "userId" to uid,
                "utterance" to safeUtterance,
                "actionType" to actionType.trim().ifBlank { "AI_CHAT" }.take(50),
                "assistantReply" to assistantReply.trim().take(1500),
                "executed" to executed,
                "createdAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, colPath)
            Result.failure(e)
        }
    }

    suspend fun deleteCommandLog(userId: String, logId: String): Result<Unit> {
        val docPath = "users/$userId/command_logs/$logId"
        return try {
            val uid = requireUserId(userId)
            require(logId.isNotBlank()) { "Log ID bo'sh." }
            db.collection("users").document(uid)
                .collection("command_logs").document(logId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
