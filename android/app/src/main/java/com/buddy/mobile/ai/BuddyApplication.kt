package com.buddy.mobile.ai

import android.app.Application
import com.buddy.mobile.ai.modelmanager.ModelSelector
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * Application entry point for Buddy Mobile AI.
 * Registers [ModelSelector] as a [android.content.ComponentCallbacks2] listener for OS memory pressure.
 */
@HiltAndroidApp
class BuddyApplication : Application() {

    @Inject
    lateinit var modelSelector: ModelSelector

    @Inject
    lateinit var robotAudioBridge: RobotAudioBridge

    override fun onCreate() {
        super.onCreate()
        registerComponentCallbacks(modelSelector)
        robotAudioBridge.start()
    }
}
