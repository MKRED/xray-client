package com.mkred.xrayclient.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class Tab(val title: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("Главная", Icons.Power),
    Tab("Режим", Icons.Servers),
    Tab("Источники", Icons.Link),
    Tab("Статистика", Icons.Chart),
    Tab("Настройки", Icons.Settings),
)

@Composable
fun AppRoot(vm: MainViewModel, onToggleVpn: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshUpdateSession() }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.message.value = null
        }
    }

    // На телевизоре — меню слева (как в лаунчере ТВ), контент ограничен по ширине и с полями от краёв экрана
    val tv = rememberIsTv()

    Scaffold(
        containerColor = C.Bg,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (!tv) NavigationBar(containerColor = C.Surface2) {
                tabs.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(t.title, maxLines = 1, softWrap = false, fontSize = T.t11, letterSpacing = 0.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = C.AccentText,
                            selectedTextColor = C.AccentText,
                            indicatorColor = C.AccentBg,
                            unselectedIconColor = C.Muted,
                            unselectedTextColor = C.Muted,
                        ),
                    )
                }
            }
        },
    ) { padding ->
        if (!tv) {
            Screen(tab, vm, onToggleVpn, onTab = { tab = it }, Modifier.padding(padding))
        } else Row(Modifier.fillMaxSize().padding(padding)) {
            NavigationRail(containerColor = C.Surface2, modifier = Modifier.fillMaxHeight()) {
                Spacer(Modifier.weight(1f))
                tabs.forEachIndexed { i, t ->
                    NavigationRailItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(t.title, maxLines = 1, softWrap = false, fontSize = T.t12) },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = C.AccentText,
                            selectedTextColor = C.AccentText,
                            indicatorColor = C.AccentBg,
                            unselectedIconColor = C.Muted,
                            unselectedTextColor = C.Muted,
                        ),
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
            }
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(horizontal = 24.dp, vertical = 12.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Screen(tab, vm, onToggleVpn, onTab = { tab = it }, Modifier.widthIn(max = 760.dp).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun Screen(tab: Int, vm: MainViewModel, onToggleVpn: () -> Unit, onTab: (Int) -> Unit, m: Modifier) {
    when (tab) {
        0 -> HomeScreen(vm, onToggleVpn, onOpenServers = { onTab(1) }, modifier = m)
        1 -> ServersScreen(vm, m)
        2 -> SourcesScreen(vm, onToggleVpn, m)
        3 -> StatsScreen(vm, m)
        else -> SettingsScreen(vm, m)
    }
}
