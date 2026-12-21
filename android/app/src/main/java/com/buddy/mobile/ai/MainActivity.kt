package com.buddy.mobile.ai

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.buddy.mobile.feature.conversation.ConversationRoute
import com.buddy.mobile.feature.dashboard.DashboardRoute
import com.buddy.mobile.feature.memory.MemoryRoute
import com.buddy.mobile.feature.models.ModelsRoute
import com.buddy.mobile.feature.onboarding.OnboardingRoute
import com.buddy.mobile.feature.pairing.PairingRoute
import com.buddy.mobile.feature.settings.SettingsRoute
import com.buddy.mobile.feature.subscription.SubscriptionRoute
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Primary activity hosting the Jetpack Compose navigation shell for Buddy Mobile AI.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val themePrefs = BuddyThemePreferences(this)
        setContent {
            var themeMode by remember { mutableStateOf(themePrefs.loadMode()) }
            var accentPalette by remember { mutableStateOf(themePrefs.loadAccent()) }
            val isDark = resolveIsDarkTheme(themeMode)

            SideEffect {
                if (isDark) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#0A0F1C")),
                        navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#121A2B"))
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(
                            AndroidColor.parseColor("#F1F5F9"),
                            AndroidColor.parseColor("#F1F5F9")
                        ),
                        navigationBarStyle = SystemBarStyle.light(
                            AndroidColor.WHITE,
                            AndroidColor.WHITE
                        )
                    )
                }
            }

            val appearance = remember(themeMode, accentPalette) {
                BuddyAppearanceState(
                    mode = themeMode,
                    accent = accentPalette,
                    onModeChange = { next ->
                        themeMode = next
                        themePrefs.saveMode(next)
                    },
                    onAccentChange = { next ->
                        accentPalette = next
                        themePrefs.saveAccent(next)
                    }
                )
            }

            BuddyTheme(
                darkTheme = isDark,
                accentPalette = accentPalette,
                appearanceState = appearance
            ) {
                BuddyAppShell(isDark = isDark)
            }
        }
    }
}

private fun destinationIndex(route: String?): Int =
    BuddyDestination.entries.indexOfFirst { it.route == route }.takeIf { it >= 0 } ?: 0

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BuddyAppShell(
    isDark: Boolean = true,
    navController: NavHostController = rememberNavController()
) {
    val appearance = LocalBuddyAppearance.current
    val haptics = LocalHapticFeedback.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var showPaletteMenu by remember { mutableStateOf(false) }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val topLevelDestinations = BuddyDestination.entries.filter { it.showInTopLevelNav }
    val currentBuddyDest = BuddyDestination.entries.firstOrNull { dest ->
        currentDestination?.hierarchy?.any { it.route == dest.route } == true
    } ?: BuddyDestination.DASHBOARD
    val isSecondaryScreen = !currentBuddyDest.showInTopLevelNav

    fun navigateTopLevel(dest: BuddyDestination) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        navController.navigate(dest.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun navigateSecondary(dest: BuddyDestination) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        navController.navigate(dest.route) {
            launchSingleTop = true
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = !isSecondaryScreen,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.surface,
                drawerContentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.width(304.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = Color.Transparent,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.surfaceVariant
                                        )
                                    )
                                )
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SmartToy,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "MAVI AI",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "ESP32-S3-N16R8 Robot Host",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "WORKSPACE",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                    topLevelDestinations.forEach { dest ->
                        val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                        NavigationDrawerItem(
                            selected = selected,
                            onClick = {
                                scope.launch { drawerState.close() }
                                navigateTopLevel(dest)
                            },
                            icon = { dest.icon?.let { Icon(it, contentDescription = dest.label) } },
                            label = { Text(dest.label, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium) },
                            shape = RoundedCornerShape(14.dp),
                            colors = NavigationDrawerItemDefaults.colors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    Text(
                        text = "MORE",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                    NavigationDrawerItem(
                        selected = currentBuddyDest == BuddyDestination.MODES,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navigateSecondary(BuddyDestination.MODES)
                        },
                        icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                        label = { Text("Robot Modes") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    NavigationDrawerItem(
                        selected = currentBuddyDest == BuddyDestination.MEMORY,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navigateSecondary(BuddyDestination.MEMORY)
                        },
                        icon = { Icon(Icons.Rounded.Psychology, contentDescription = null) },
                        label = { Text("Memory Vault") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    NavigationDrawerItem(
                        selected = currentBuddyDest == BuddyDestination.SUBSCRIPTION,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navigateSecondary(BuddyDestination.SUBSCRIPTION)
                        },
                        icon = { Icon(Icons.Rounded.WorkspacePremium, contentDescription = null) },
                        label = { Text("Plans & Quotas") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    NavigationDrawerItem(
                        selected = currentBuddyDest == BuddyDestination.ONBOARDING,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navigateSecondary(BuddyDestination.ONBOARDING)
                        },
                        icon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                        label = { Text("Setup Guide") },
                        shape = RoundedCornerShape(14.dp)
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    Text(
                        text = "APPEARANCE",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                    )
                    FlowRow(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BuddyThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = appearance.mode == mode,
                                onClick = { appearance.onModeChange(mode) },
                                label = { Text(mode.label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BuddyAccentPalette.entries.forEach { palette ->
                            val swatch = if (isDark) palette.darkPrimary else palette.lightPrimary
                            val selected = appearance.accent == palette
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .border(
                                        width = if (selected) 3.dp else 1.dp,
                                        color = if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                                        shape = CircleShape
                                    )
                                    .clickable { appearance.onAccentChange(palette) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = palette.label,
                                        tint = if (isDark) palette.darkOnPrimary else palette.lightOnPrimary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useRail = maxWidth >= 600.dp
            val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

            Scaffold(
                modifier = Modifier.imePadding(),
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    Column {
                        TopAppBar(
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    if (!isSecondaryScreen) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primary)
                                        )
                                    }
                                    Column {
                                        Text(
                                            text = when (currentBuddyDest) {
                                                BuddyDestination.DASHBOARD -> "MAVI Command"
                                                BuddyDestination.PAIRING -> "Pair Robot"
                                                BuddyDestination.CONVERSATION -> "MAVI Live"
                                                BuddyDestination.MODELS -> "Local Models"
                                                BuddyDestination.SETTINGS -> "Settings"
                                                BuddyDestination.MODES -> "Robot Modes"
                                                else -> currentBuddyDest.label
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface,
                                navigationIconContentColor = MaterialTheme.colorScheme.primary,
                                actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            navigationIcon = {
                                if (isSecondaryScreen) {
                                    IconButton(onClick = { navController.popBackStack() }) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                            contentDescription = "Back"
                                        )
                                    }
                                } else {
                                    IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Menu,
                                            contentDescription = "Menu"
                                        )
                                    }
                                }
                            },
                            actions = {
                                if (currentBuddyDest != BuddyDestination.MODES) {
                                    IconButton(
                                        onClick = { navigateSecondary(BuddyDestination.MODES) }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Tune,
                                            contentDescription = "Robot Modes",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                if (currentBuddyDest != BuddyDestination.MEMORY) {
                                    IconButton(
                                        onClick = { navigateSecondary(BuddyDestination.MEMORY) }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Psychology,
                                            contentDescription = "Memory Vault",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        val nextMode = if (isDark) BuddyThemeMode.LIGHT else BuddyThemeMode.DARK
                                        appearance.onModeChange(nextMode)
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                        contentDescription = "Toggle Dark or Light mode",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Box {
                                    IconButton(onClick = { showPaletteMenu = true }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Palette,
                                            contentDescription = "Choose Color Theme"
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showPaletteMenu,
                                        onDismissRequest = { showPaletteMenu = false }
                                    ) {
                                        BuddyAccentPalette.entries.forEach { palette ->
                                            val swatch = if (isDark) palette.darkPrimary else palette.lightPrimary
                                            DropdownMenuItem(
                                                text = { Text(palette.label) },
                                                leadingIcon = {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(16.dp)
                                                            .clip(CircleShape)
                                                            .background(swatch)
                                                    )
                                                },
                                                trailingIcon = {
                                                    if (appearance.accent == palette) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Check,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    appearance.onAccentChange(palette)
                                                    showPaletteMenu = false
                                                }
                                            )
                                        }
                                        HorizontalDivider()
                                        BuddyThemeMode.entries.forEach { mode ->
                                            DropdownMenuItem(
                                                text = { Text("Mode: ${mode.label}") },
                                                trailingIcon = {
                                                    if (appearance.mode == mode) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Check,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    appearance.onModeChange(mode)
                                                    showPaletteMenu = false
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                },
                bottomBar = {
                    if (!useRail && !isSecondaryScreen && !imeVisible) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 4.dp,
                            shadowElevation = 8.dp,
                            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            NavigationBar(
                                containerColor = Color.Transparent,
                                tonalElevation = 0.dp,
                                windowInsets = WindowInsets(0, 0, 0, 0),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                            ) {
                                val itemColors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                topLevelDestinations.forEach { dest ->
                                    val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { navigateTopLevel(dest) },
                                        colors = itemColors,
                                        icon = {
                                            dest.icon?.let { Icon(it, contentDescription = dest.label) }
                                        },
                                        label = {
                                            Text(
                                                text = dest.label,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                ) {
                    if (useRail && !isSecondaryScreen) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            Spacer(Modifier.height(12.dp))
                            val railColors = NavigationRailItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            topLevelDestinations.forEach { dest ->
                                val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { navigateTopLevel(dest) },
                                    colors = railColors,
                                    icon = {
                                        dest.icon?.let { Icon(it, contentDescription = dest.label) }
                                    },
                                    label = {
                                        Text(
                                            text = dest.label,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        val animSpec = tween<androidx.compose.ui.unit.IntOffset>(
                            durationMillis = 280,
                            easing = FastOutSlowInEasing
                        )
                        val fadeSpec = tween<Float>(durationMillis = 220)

                        NavHost(
                            navController = navController,
                            startDestination = BuddyDestination.DASHBOARD.route,
                            modifier = Modifier
                                .fillMaxSize()
                                .widthIn(max = 880.dp),
                            enterTransition = {
                                val fromIdx = destinationIndex(initialState.destination.route)
                                val toIdx = destinationIndex(targetState.destination.route)
                                val forward = toIdx >= fromIdx
                                slideInHorizontally(animSpec) { w -> if (forward) w / 4 else -w / 4 } +
                                    fadeIn(fadeSpec) +
                                    scaleIn(tween(240), initialScale = 0.98f)
                            },
                            exitTransition = {
                                val fromIdx = destinationIndex(initialState.destination.route)
                                val toIdx = destinationIndex(targetState.destination.route)
                                val forward = toIdx >= fromIdx
                                slideOutHorizontally(animSpec) { w -> if (forward) -w / 5 else w / 5 } +
                                    fadeOut(tween(180))
                            },
                            popEnterTransition = {
                                slideInHorizontally(animSpec) { w -> -w / 4 } + fadeIn(fadeSpec)
                            },
                            popExitTransition = {
                                slideOutHorizontally(animSpec) { w -> w / 3 } + fadeOut(tween(180))
                            }
                        ) {
                            composable(BuddyDestination.DASHBOARD.route) {
                                DashboardRoute(
                                    onOpenPairing = { navigateTopLevel(BuddyDestination.PAIRING) },
                                    onOpenConversation = { navigateTopLevel(BuddyDestination.CONVERSATION) },
                                    onOpenModels = { navigateTopLevel(BuddyDestination.MODELS) },
                                    onOpenMemory = { navigateSecondary(BuddyDestination.MEMORY) },
                                    onOpenSubscription = { navigateSecondary(BuddyDestination.SUBSCRIPTION) },
                                    onOpenOnboarding = { navigateSecondary(BuddyDestination.ONBOARDING) }
                                )
                            }
                            composable(BuddyDestination.PAIRING.route) {
                                PairingRoute(
                                    onOpenConversation = { navigateTopLevel(BuddyDestination.CONVERSATION) }
                                )
                            }
                            composable(BuddyDestination.CONVERSATION.route) {
                                ConversationRoute()
                            }
                            composable(BuddyDestination.MODELS.route) {
                                ModelsRoute()
                            }
                            composable(BuddyDestination.SETTINGS.route) {
                                SettingsRoute(
                                    onOpenOnboarding = { navigateSecondary(BuddyDestination.ONBOARDING) },
                                    onOpenMemory = { navigateSecondary(BuddyDestination.MEMORY) },
                                    onOpenSubscription = { navigateSecondary(BuddyDestination.SUBSCRIPTION) }
                                )
                            }
                            composable(BuddyDestination.MODES.route) {
                                RobotModesScreen()
                            }
                            composable(BuddyDestination.MEMORY.route) {
                                MemoryRoute()
                            }
                            composable(BuddyDestination.ONBOARDING.route) {
                                OnboardingRoute(
                                    onFinished = { navController.popBackStack() }
                                )
                            }
                            composable(BuddyDestination.SUBSCRIPTION.route) {
                                SubscriptionRoute()
                            }
                        }
                    }
                }
            }
        }
    }
}
