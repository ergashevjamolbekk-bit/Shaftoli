package com.example.system

import android.content.Context
import android.util.Log
import com.example.ai.SadoAiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

private const val TAG = "SadoUiAgentExecutor"
private const val MAX_AGENT_STEPS = 12

class SadoUiAgentExecutor(
    private val context: Context,
    private val aiService: SadoAiService,
    private val commandExecutor: DeviceCommandExecutor
) {

    suspend fun describeActiveScreen(userQuestion: String): ExecutionOutcome {
        val service = SadoAccessibilityService.instance
            ?: return accessibilityUnavailableOutcome()

        val snapshot = service.captureUiSnapshot(maxNodes = 70)
        val nodesText = snapshot.nodes.joinToString("\n") { it.toPromptLine() }
        val screenshot = service.captureCleanScreenshot()

        return try {
            val description = aiService.describeCurrentScreen(
                userQuestion = userQuestion,
                activePackage = snapshot.activePackage,
                uiNodesSummary = nodesText,
                screenshot = screenshot
            )
            ExecutionOutcome(executed = true, statusMessage = description)
        } finally {
            try {
                screenshot?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun runAutonomousTask(goal: String, appHint: String = ""): ExecutionOutcome {
        val service = SadoAccessibilityService.instance
            ?: return accessibilityUnavailableOutcome()

        if (SadoAgentBus.isAgentRunning.value) {
            return ExecutionOutcome(
                executed = false,
                statusMessage = "Hozir boshqa avtonom vazifa bajarilmoqda."
            )
        }

        SadoAgentBus.setAgentRunning(true)
        SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)

        val historyLines = mutableListOf<String>()
        val installedAppsSummary = commandExecutor.listInstalledAppLabels(limit = 34)

        try {
            // Fast pre-launch if user named a target app that isn't currently foregrounded
            val cleanHint = appHint.trim()
            if (cleanHint.isNotBlank()) {
                val targetPkg = commandExecutor.findPackageForAppName(cleanHint)
                val initialSnap = service.captureUiSnapshot(maxNodes = 25)
                if (targetPkg != null && targetPkg != initialSnap.activePackage) {
                    SadoAgentBus.showSubtitle(
                        speaker = "Sado AI",
                        text = "✦ $cleanHint ochilmoqda...",
                        isUser = false,
                        autoClearMs = 4500L
                    )
                    val launchOutcome = commandExecutor.openAppByName(cleanHint)
                    historyLines.add("Step 0: OPEN_APP($cleanHint) -> ${launchOutcome.statusMessage}")
                    if (launchOutcome.executed) {
                        delay(950L)
                    }
                }
            }

            for (step in 1..MAX_AGENT_STEPS) {
                currentCoroutineContext().ensureActive()
                if (SadoAgentBus.isVoicePaused.value) {
                    return ExecutionOutcome(
                        executed = false,
                        statusMessage = "Agent foydalanuvchi tomonidan to'xtatildi."
                    )
                }

                val snapshot = service.captureUiSnapshot(maxNodes = 75)
                val uiSummary = snapshot.nodes.joinToString("\n") { it.toPromptLine() }.take(6200)
                val screenshot = service.captureCleanScreenshot()

                val decision = try {
                    aiService.decideNextUiAgentStep(
                        goal = goal,
                        stepIndex = step,
                        maxSteps = MAX_AGENT_STEPS,
                        activePackage = snapshot.activePackage,
                        isKeyboardVisible = snapshot.isKeyboardVisible,
                        keyboardHints = snapshot.keyboardActionsSummary,
                        uiNodesSummary = uiSummary,
                        installedAppsSummary = installedAppsSummary,
                        historyLines = historyLines,
                        screenshot = screenshot
                    )
                } finally {
                    try {
                        screenshot?.recycle()
                    } catch (_: Throwable) {
                    }
                }

                currentCoroutineContext().ensureActive()
                if (SadoAgentBus.isVoicePaused.value) {
                    return ExecutionOutcome(
                        executed = false,
                        statusMessage = "Agent foydalanuvchi tomonidan to'xtatildi."
                    )
                }

                if (decision.stepNoteUz.isNotBlank()) {
                    SadoAgentBus.showSubtitle(
                        speaker = "Sado AI",
                        text = "✦ ($step/$MAX_AGENT_STEPS) ${decision.stepNoteUz}",
                        isUser = false,
                        autoClearMs = 6000L
                    )
                }

                when (decision.status.uppercase()) {
                    "DONE" -> {
                        val reply = decision.finalReplyUz
                            .ifBlank { decision.stepNoteUz }
                            .ifBlank { "Vazifa muvaffaqiyatli bajarildi." }
                        return ExecutionOutcome(executed = true, statusMessage = reply)
                    }
                    "NEED_USER", "FAILED" -> {
                        val reply = decision.finalReplyUz
                            .ifBlank { decision.stepNoteUz }
                            .ifBlank { "Vazifani bajarib bo'lmadi." }
                        return ExecutionOutcome(executed = false, statusMessage = reply)
                    }
                }

                val actionResultDesc = executeSingleUiStep(service, decision)
                historyLines.add(
                    "Step $step: ${decision.action}(node=${decision.nodeId}, xy=${decision.xNorm},${decision.yNorm}, text='${decision.text}') -> $actionResultDesc"
                )
                Log.d(TAG, historyLines.last())
            }

            return ExecutionOutcome(
                executed = false,
                statusMessage = "Vazifa $MAX_AGENT_STEPS qadam ichida tugamadi; ekranni tekshirib qayta urining."
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "UI agent loop error", t)
            return ExecutionOutcome(
                executed = false,
                statusMessage = t.localizedMessage ?: "Agent boshqaruvida xatolik yuz berdi."
            )
        } finally {
            SadoAgentBus.setAgentRunning(false)
        }
    }

    private suspend fun executeSingleUiStep(
        service: SadoAccessibilityService,
        decision: com.example.ai.UiAgentDecision
    ): String {
        return when (decision.action.uppercase()) {
            "OPEN_APP" -> {
                val outcome = commandExecutor.openAppByName(decision.text)
                delay(if (outcome.executed) 950L else 350L)
                outcome.statusMessage
            }
            "TAP_NODE" -> {
                val ok = service.clickNodeOrTap(decision.nodeId, decision.xNorm, decision.yNorm)
                delay(700L)
                if (ok) "tapped node ${decision.nodeId}" else "tap node failed"
            }
            "TAP_COORDS" -> {
                val ok = service.dispatchTapNorm(decision.xNorm, decision.yNorm)
                delay(700L)
                if (ok) "tapped (${decision.xNorm},${decision.yNorm})" else "tap coords failed"
            }
            "TYPE_TEXT" -> {
                val ok = service.typeTextSmart(
                    nodeId = decision.nodeId,
                    fallbackXNorm = decision.xNorm,
                    fallbackYNorm = decision.yNorm,
                    textToType = decision.text,
                    submitAfterType = decision.submitAfterType
                )
                delay(750L)
                if (ok) "typed '${decision.text}' (submit=${decision.submitAfterType})" else "type failed"
            }
            "PRESS_IME_SEND" -> {
                val ok = service.performImeSendOrEnter()
                delay(700L)
                if (ok) "sent via IME/button" else "send button/IME not found"
            }
            "SCROLL_DOWN" -> {
                val ok = service.scrollDown()
                delay(650L)
                if (ok) "scrolled down" else "scroll failed"
            }
            "SCROLL_UP" -> {
                val ok = service.scrollUp()
                delay(650L)
                if (ok) "scrolled up" else "scroll failed"
            }
            "NAV_BACK" -> {
                val ok = service.navigateBack()
                delay(600L)
                if (ok) "navigated back" else "back failed"
            }
            "NAV_HOME" -> {
                val ok = service.navigateHome()
                delay(650L)
                if (ok) "navigated home" else "home failed"
            }
            "WAIT" -> {
                delay(1000L)
                "waited 1s"
            }
            else -> {
                delay(400L)
                "no-op"
            }
        }
    }

    private fun accessibilityUnavailableOutcome(): ExecutionOutcome {
        val msg = if (SadoAccessibilityService.isEnabledInSystemSettings(context)) {
            "Maxsus imkoniyatlarda Sado AI yoqilgan, lekin APK yangilangani uchun tizim xizmatni qayta ulamadi. Sozlamadan Sado AI ni bir marta o'chirib, qayta yoqing."
        } else {
            "Ekranni ko'rish va Android ilovalarini boshqarish uchun Sado Boshqaruv (Accessibility) xizmatini yoqish kerak."
        }
        return ExecutionOutcome(
            executed = false,
            statusMessage = msg,
            requiresAccessibility = true
        )
    }
}
