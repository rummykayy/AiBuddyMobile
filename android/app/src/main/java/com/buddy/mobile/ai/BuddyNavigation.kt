package com.buddy.mobile.ai

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Chat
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
    DASHBOARD("dashboard", "Dashboard", Icons.Default.Dashboard, true),
    PAIRING("pairing", "Pairing", Icons.Default.Bluetooth, true),
    CONVERSATION("conversation", "Talk", Icons.Default.Chat, true),
    MODELS("models", "Models", Icons.Default.Memory, true),
    SETTINGS("settings", "Settings", Icons.Default.Settings, true),
    MEMORY("memory", "Memory", showInTopLevelNav = false),
    ONBOARDING("onboarding", "Onboarding", showInTopLevelNav = false),
    SUBSCRIPTION("subscription", "Subscription", showInTopLevelNav = false)
}
