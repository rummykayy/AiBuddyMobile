package com.buddy.mobile.ai

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

/**
 * Primary activity hosting the Jetpack Compose navigation shell for Buddy Mobile AI.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#0A0F1C")),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#121A2B"))
        )
        setContent {
            BuddyTheme {
                BuddyAppShell()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BuddyAppShell(
    navController: NavHostController = rememberNavController()
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val topLevelDestinations = BuddyDestination.entries.filter { it.showInTopLevelNav }
    val currentBuddyDest = BuddyDestination.entries.firstOrNull { it.route == currentDestination?.route }
    val isSecondaryScreen = currentBuddyDest != null && !currentBuddyDest.showInTopLevelNav

    fun navigateTopLevel(dest: BuddyDestination) {
        navController.navigate(dest.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                if (isSecondaryScreen && currentBuddyDest != null) {
                    Column {
                        TopAppBar(
                            title = { Text(currentBuddyDest.label) },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface,
                                navigationIconContentColor = MaterialTheme.colorScheme.primary
                            ),
                            navigationIcon = {
                                IconButton(onClick = { navController.popBackStack() }) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back"
                                    )
                                }
                            }
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            },
            bottomBar = {
                if (!useRail && !isSecondaryScreen) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 0.dp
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
                        Text(
                            text = "BUDDY",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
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
                    NavHost(
                        navController = navController,
                        startDestination = BuddyDestination.DASHBOARD.route,
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 880.dp)
                    ) {
                        composable(BuddyDestination.DASHBOARD.route) {
                            DashboardRoute(
                                onOpenPairing = { navigateTopLevel(BuddyDestination.PAIRING) },
                                onOpenConversation = { navigateTopLevel(BuddyDestination.CONVERSATION) },
                                onOpenModels = { navigateTopLevel(BuddyDestination.MODELS) },
                                onOpenMemory = { navController.navigate(BuddyDestination.MEMORY.route) },
                                onOpenSubscription = { navController.navigate(BuddyDestination.SUBSCRIPTION.route) },
                                onOpenOnboarding = { navController.navigate(BuddyDestination.ONBOARDING.route) }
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
                                onOpenOnboarding = { navController.navigate(BuddyDestination.ONBOARDING.route) },
                                onOpenMemory = { navController.navigate(BuddyDestination.MEMORY.route) },
                                onOpenSubscription = { navController.navigate(BuddyDestination.SUBSCRIPTION.route) }
                            )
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
