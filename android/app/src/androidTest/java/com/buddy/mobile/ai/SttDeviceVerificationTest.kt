package com.buddy.mobile.ai

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.buddy.mobile.ai.audio.AndroidSpeechToTextEngine
import com.buddy.mobile.ai.audio.AndroidTextToSpeechEngine
import com.buddy.mobile.ai.audio.AudioFormatConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SttDeviceVerificationTest {

    @Test
    fun androidSttTranscribedSynthesized16kHzPcmOverExtraAudioSourcePipe() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tts = AndroidTextToSpeechEngine(context)
        val stt = AndroidSpeechToTextEngine(context)
        val format = AudioFormatConfig(sampleRateHz = 16_000, channels = 1, bitsPerSample = 16, languageTag = "en-US")

        val pcmRes = tts.synthesizeToPcm("What is today's date", format)
        assertTrue("TTS synthesize failed: ${pcmRes.exceptionOrNull()?.message}", pcmRes.isSuccess)
        val pcm = pcmRes.getOrThrow()
        assertTrue("Expected non-empty PCM", pcm.size > 8000)

        val sttRes = stt.transcribeUtterance(pcm, format)
        Log.i("SttDeviceVerificationTest", "PCM=${pcm.size}B sttResult=${sttRes.getOrNull()} err=${sttRes.exceptionOrNull()?.message}")
        tts.shutdown()

        assertTrue("STT failed: ${sttRes.exceptionOrNull()?.message}", sttRes.isSuccess)
        val transcript = sttRes.getOrThrow()
        assertTrue("Expected non-empty transcript from 16kHz PCM, got '$transcript'", transcript.isNotBlank())
    }
}
