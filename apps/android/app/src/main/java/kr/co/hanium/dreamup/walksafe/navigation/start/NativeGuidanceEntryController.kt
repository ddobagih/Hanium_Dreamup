package kr.co.hanium.dreamup.walksafe.navigation.start

import kr.co.hanium.dreamup.walksafe.navigation.DestinationSearchResult
import kr.co.hanium.dreamup.walksafe.ui.workflow.NativeWorkflowController
import kr.co.hanium.dreamup.walksafe.ui.workflow.NativeWorkflowController.NativeUiPage

/** Ordered start-button effects; workflow, prewalk and route transactions retain their actual owners. */
internal class NativeGuidanceEntryController(
    private val workflow: NativeWorkflowController,
    private val prewalk: NativePrewalkController,
    private val preparation: GuidancePreparationController,
    private val scope: Scope,
    private val actions: Actions,
) {
    fun handlePreparationVoice(
        phrases: List<String>,
        confidence: Float?,
        hasAdditionalAlternatives: Boolean,
        cancel: () -> Unit,
    ): Boolean {
        if (workflow.nativeUiPage != NativeUiPage.GUIDANCE || workflow.pendingUiDestination == null ||
            scope.runtimeActive() || hasAdditionalAlternatives || confidence == null || confidence !in 0.55f..1f
        ) return false
        val phrase = phrases.singleOrNull() ?: return false
        when (phrase.replace(preparationVoiceSeparators, "")) {
            "취소", "안내취소", "준비취소" -> cancel()
            "재점검", "다시점검", "다시시도" -> start(recheckPreparation = true)
            else -> return false
        }
        return true
    }

    fun start(recheckPreparation: Boolean = false) {
        val destination = workflow.pendingUiDestination ?: return
        if (!workflow.isDestinationStartDispatching) workflow.clearPendingNativeDestinationStart()
        val alreadyPreparing = workflow.nativePrewalkStartEpoch != null
        val runtimeActive = scope.runtimeActive()
        val restartPreparation = !runtimeActive &&
            (recheckPreparation || scope.preflightFailedOrTimedOut() || scope.startupRetryRequired())
        val newPreparation = !runtimeActive && (!alreadyPreparing || restartPreparation)
        if (newPreparation) preparation.recordRequestedAt()
        actions.recordPreparationStage("GUIDANCE_REQUESTED")
        preparation.resetStartFailure()
        actions.clearDestinationVoiceInput()
        workflow.nativeUiPage = NativeUiPage.GUIDANCE
        actions.ensureFeedbackAndHideKeyboard()
        if (!runtimeActive) {
            if (alreadyPreparing && restartPreparation) prewalk.cancel(false)
            workflow.pendingNativeUiPage = NativeUiPage.DESTINATION_CONFIRM
            prewalk.beginFromHome()
            if (newPreparation && workflow.nativeUiPage == NativeUiPage.GUIDANCE) preparation.begin(destination)
            if (workflow.nativePrewalkStartEpoch == null && !scope.runtimeActive()) actions.speakCurrentStatusDetail()
            actions.renderMain()
            return
        }
        actions.handOffDestinationStart(destination)
    }

    interface Scope {
        fun runtimeActive(): Boolean
        fun preflightFailedOrTimedOut(): Boolean
        fun startupRetryRequired(): Boolean
    }
    interface Actions {
        fun recordPreparationStage(stage: String)
        fun clearDestinationVoiceInput()
        fun ensureFeedbackAndHideKeyboard()
        fun speakCurrentStatusDetail()
        fun renderMain()
        fun handOffDestinationStart(destination: DestinationSearchResult)
    }
}

private val preparationVoiceSeparators = Regex("[\\s.!?。]")
