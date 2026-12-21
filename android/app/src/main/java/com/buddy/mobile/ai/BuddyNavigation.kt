package com.buddy.mobile.ai

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.vector.ImageVector

enum class BuddyDestination(
    val route: String,
    val label: String,
    val icon: ImageVector? = null,
    val showInTopLevelNav: Boolean = true
) {
    DASHBOARD("dashboard", "Home", Icons.Default.Dashboard, true),
    PAIRING("pairing", "Pair", Icons.Default.Bluetooth, true),
    CONVERSATION("conversation", "Talk", Icons.AutoMirrored.Filled.Chat, true),
    MODELS("models", "Models", Icons.Default.Memory, true),
    SETTINGS("settings", "Settings", Icons.Default.Settings, true),
    MODES("modes", "Robot Modes", showInTopLevelNav = false),
    MEMORY("memory", "Memory", showInTopLevelNav = false),
    ONBOARDING("onboarding", "Onboarding", showInTopLevelNav = false),
    SUBSCRIPTION("subscription", "Subscription", showInTopLevelNav = false)
}
