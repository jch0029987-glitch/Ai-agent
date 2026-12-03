package com.jeremy.ai.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

class AgentVoiceInteractionService : VoiceInteractionService()

class AgentVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return AgentVoiceInteractionSession(this)
    }
}

class AgentVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)

        val intent = Intent(context, MainActivity::class.java).apply {
            action = "com.jeremy.ai.agent.ACTION_VOICE_ASSIST"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("TRIGGERED_BY_ASSISTANT", true)
        }
        startAssistantActivity(intent)
        hide()
    }
}

class AgentRecognitionService : RecognitionService() {
    private var delegate: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        if (delegate == null) {
            delegate = SpeechRecognizer.createSpeechRecognizer(this)
        }
        delegate?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                listener.readyForSpeech(params ?: Bundle.EMPTY)
            }

            override fun onBeginningOfSpeech() {
                listener.beginningOfSpeech()
            }

            override fun onRmsChanged(rmsdB: Float) {
                listener.rmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) {
                if (buffer != null) listener.bufferReceived(buffer)
            }

            override fun onEndOfSpeech() {
                listener.endOfSpeech()
            }

            override fun onError(error: Int) {
                listener.error(error)
            }

            override fun onResults(results: Bundle?) {
                listener.results(results ?: Bundle.EMPTY)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                listener.partialResults(partialResults ?: Bundle.EMPTY)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        delegate?.startListening(recognizerIntent)
    }

    override fun onCancel(listener: Callback) {
        delegate?.cancel()
    }

    override fun onStopListening(listener: Callback) {
        delegate?.stopListening()
    }

    override fun onDestroy() {
        delegate?.destroy()
        delegate = null
        super.onDestroy()
    }
}
