package com.mkred.xrayclient.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mkred.xrayclient.core.Blocks
import com.mkred.xrayclient.core.NetworkState
import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.InstalledApps
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.service.VpnState
import com.mkred.xrayclient.service.VpnStatus
import java.util.UUID

/** Цвета полосок маршрутов по порядку создания. */
val ROUTE_COLORS = listOf(0xFF3DDC84, 0xFFA78BFA, 0xFFF5B971, 0xFF6EA8FE, 0xFFFF8A80, 0xFF4FC1C6)

/** Полоска «Остальных» — нейтральная. */
private val RestBar = Color(0xFF4A5060)

private fun plural(n: Int, one: String, few: String, many: String): String {
    val m10 = n % 10
    val m100 = n % 100
    return when {
        m10 == 1 && m100 != 11 -> one
        m10 in 2..4 && m100 !in 12..14 -> few
        else -> many
    }
}

fun appsWord(n: Int) = if (n == 0) "нет приложений" else "$n " + plural(n, "приложение", "приложения", "приложений")


private fun blocksWord(n: Int) = "$n " + plural(n, "блок", "блока", "блоков") + " серверов"

/** Цветная полоска маршрута внутри карточки. */
@Composable
private fun RouteBar(color: Color) {
    Box(Modifier.width(4.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(color))
}

/** Сервер маршрута в работающем VPN: null — VPN выключен или маршрут ещё не проверен. */
internal sealed interface RouteNow {
    data object Down : RouteNow
    data class Up(val name: String, val delay: Long?) : RouteNow
}

internal fun routeNow(r: AppRoute, vpn: VpnState, profiles: List<Profile>, delays: Map<String, Long>): RouteNow? {
    if (vpn.status != VpnStatus.CONNECTED || r.id !in vpn.routeServers) return null
    val id = vpn.routeServers[r.id] ?: return RouteNow.Down
    val name = profiles.firstOrNull { it.id == id }?.name
    return RouteNow.Up(name ?: "—", delays[id]?.takeIf { it > 0 })
}

/** Сколько приложений без маршрута (без системных — как в списке выбора). */
@Composable
private fun restCount(data: AppData): Int? {
    val context = LocalContext.current
    val apps by produceState(InstalledApps.cached) { if (value == null) value = InstalledApps.load(context) }
    val inRoutes = data.routes.flatMap { it.apps }.toSet()
    return apps?.count { !it.system && it.pkg !in inRoutes }
}

internal fun restName(data: AppData): String =
    data.routes.firstOrNull { it.id == data.restRouteId }?.let { "как «${it.name}»" } ?: "напрямую"

// ---- главный экран ----

/**
 * Маршруты на главном: цвет, название, число приложений, активный сервер и пинг. Прокручивается сам,
 * без всего экрана; сверху и снизу — мягкое затемнение, если есть что прокрутить.
 */
@Composable
fun HomeRoutesList(vm: MainViewModel, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val data by vm.data.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val delays by vm.delays.collectAsStateWithLifecycle()
    val state = rememberLazyListState()
    val top by remember { derivedStateOf { state.canScrollBackward } }
    val bottom by remember { derivedStateOf { state.canScrollForward } }
    val topA by animateFloatAsState(if (top) 1f else 0f, tween(150), label = "fadeTop")
    val bottomA by animateFloatAsState(if (bottom) 1f else 0f, tween(150), label = "fadeBottom")
    val shape = RoundedCornerShape(16.dp)

    Box(modifier.fillMaxWidth().clip(shape).background(C.Surface).border(BorderStroke(1.dp, C.Border), shape)) {
        LazyColumn(state = state) {
            items(data.routes, key = { it.id }) { r ->
                val now = routeNow(r, vpn, profiles, delays)
                val server = (now as? RouteNow.Up)?.name ?: "—"
                HomeRow(Color(r.color), r.name, "${appsWord(r.apps.size)} · $server", onOpen) {
                    when (now) {
                        null -> {}
                        RouteNow.Down -> if (r.fallback == RouteFallback.DIRECT) {
                            Text("напрямую", fontSize = T.t13, color = C.Warn)
                        } else {
                            Text("нет серверов", fontSize = T.t13, color = C.Error)
                        }
                        is RouteNow.Up -> Text(delayText(now.delay), fontSize = T.t13, color = delayColor(now.delay))
                    }
                }
                HorizontalDivider(color = C.Border)
            }
            item(key = "rest") {
                HomeRow(RestBar, "Остальные приложения", restName(data), onOpen, nameColor = C.Muted) {
                    Icon(Icons.Chevron, contentDescription = null, tint = C.Muted, modifier = Modifier.size(18.dp))
                }
            }
        }
        Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(32.dp).alpha(topA)
            .background(Brush.verticalGradient(listOf(C.Surface, Color.Transparent))))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(32.dp).alpha(bottomA)
            .background(Brush.verticalGradient(listOf(Color.Transparent, C.Surface))))
    }
}

@Composable
private fun HomeRow(
    color: Color,
    name: String,
    sub: String,
    onClick: () -> Unit,
    nameColor: Color = C.Text,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RouteBar(color)
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = T.t16, fontWeight = FontWeight.SemiBold, color = nameColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, fontSize = T.t12, color = C.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

// ---- вкладка «Режим» ----

/** Список маршрутов и выбор для «Остальных приложений». */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutesList(vm: MainViewModel, modifier: Modifier) {
    val data by vm.data.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val delays by vm.delays.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<String?>(null) }
    val rest = restCount(data)

    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(data.routes, key = { it.id }) { r ->
            RouteCard(r, routeNow(r, vpn, profiles, delays)) { editing = r.id }
        }
        item(key = "add") {
            OutlinedButton(
                onClick = { editing = vm.newRoute().id },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(Icons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("  Новый маршрут", color = C.Text)
            }
        }
        item(key = "rest") {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(C.Surface2)
                    .border(BorderStroke(1.dp, C.Border), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column {
                    Text("Остальные приложения", fontSize = T.t16, fontWeight = FontWeight.SemiBold)
                    Text((rest?.let(::appsWord) ?: "Все приложения") + " без маршрута", fontSize = T.t12, color = C.Muted)
                }
                val viaRoute = data.routes.any { it.id == data.restRouteId }
                OptionRow("Напрямую, мимо VPN", !viaRoute) { vm.setRestRoute(null) }
                OptionRow("Как в одном из маршрутов", viaRoute, enabled = data.routes.isNotEmpty()) {
                    if (!viaRoute) vm.setRestRoute(data.routes.first().id)
                }
                if (viaRoute) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        data.routes.forEach { r ->
                            val sel = r.id == data.restRouteId
                            Row(
                                Modifier
                                    .height(IntrinsicSize.Min)
                                    .clip(RoundedCornerShape(9.dp))
                                    .border(BorderStroke(1.dp, if (sel) C.AccentText else C.Border), RoundedCornerShape(9.dp))
                                    .background(C.Surface)
                                    .clickable(role = Role.RadioButton) { vm.setRestRoute(r.id) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(Modifier.width(4.dp).height(14.dp).clip(RoundedCornerShape(2.dp)).background(Color(r.color)))
                                Text(r.name, fontSize = T.t13, color = if (sel) C.AccentText else C.Text)
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { id -> RouteEditorDialog(vm, id, onClose = { editing = null }) }
}

@Composable
private fun OptionRow(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) C.AccentBg else C.Chip)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, fontSize = T.t13, color = if (selected) C.AccentText else if (enabled) C.Text else C.Muted)
    }
}

@Composable
private fun RouteCard(r: AppRoute, now: RouteNow?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(16.dp))
            .background(C.Surface)
            .border(BorderStroke(1.dp, C.Border), RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RouteBar(Color(r.color))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(r.name, fontSize = T.t16, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                when (now) {
                    null -> {}
                    RouteNow.Down -> Text(
                        "нет серверов · " + if (r.fallback == RouteFallback.DIRECT) "напрямую" else "без интернета",
                        fontSize = T.t12, color = C.Error, maxLines = 1,
                    )
                    is RouteNow.Up -> Text(
                        now.name + (now.delay?.let { " · $it мс" } ?: ""),
                        fontSize = T.t12, color = C.AccentText, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            Text(
                when (r.blocks.size) {
                    0 -> "Нет блоков серверов"
                    1 -> r.blocks[0].type.title
                    else -> blocksWord(r.blocks.size)
                },
                fontSize = T.t12, color = if (r.blocks.isEmpty()) C.Warn else C.Muted,
            )
            if (r.apps.isEmpty()) {
                Text("Добавьте приложения", fontSize = T.t12, color = C.Muted)
            } else Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                r.apps.take(8).forEach { AppIcon(it, 26.dp) }
                if (r.apps.size > 8) Text("+${r.apps.size - 8}", fontSize = T.t12, color = C.Muted, modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

// ---- маршрут ----

/** Полноэкранная настройка маршрута. Каждое изменение сохраняется сразу. */
@Composable
private fun RouteEditorDialog(vm: MainViewModel, routeId: String, onClose: () -> Unit) {
    val data by vm.data.collectAsStateWithLifecycle()
    val usable by vm.usable.collectAsStateWithLifecycle()
    val all by vm.profiles.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val delays by vm.delays.collectAsStateWithLifecycle()
    val r = data.routes.firstOrNull { it.id == routeId }
    LaunchedEffect(r == null) { if (r == null) onClose() }
    r ?: return

    var name by remember { mutableStateOf(r.name) }
    var picking by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Pair<PriorityBlock, Boolean>?>(null) }
    // Последний перемещённый блок и номер нажатия — для зелёной рамки, как в «Приоритете»
    var moved by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val now = routeNow(r, vpn, all, delays)
    val mobile = remember(data) { NetworkState.isMobile() }

    /** Изменить маршрут по его текущему состоянию, а не по снимку на момент открытия окна. */
    fun upd(f: (AppRoute) -> AppRoute) {
        vm.data.value.routes.firstOrNull { it.id == routeId }?.let { vm.saveRoute(f(it)) }
    }

    fun moveBlock(id: String, delta: Int) {
        moved = id to ((moved?.second ?: 0) + 1)
        upd { it.copy(blocks = it.blocks.moved(id, delta)) }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(C.Bg).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Back, contentDescription = "Назад", tint = C.Text) }
                Text(r.name, fontSize = T.t20, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                when (now) {
                    null -> {}
                    RouteNow.Down -> Text("нет серверов", fontSize = T.t13, color = C.Error, modifier = Modifier.padding(end = 14.dp))
                    is RouteNow.Up -> Text(
                        now.name + (now.delay?.let { " · $it мс" } ?: ""),
                        fontSize = T.t13, color = C.AccentText, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp, end = 14.dp),
                    )
                }
            }

            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label("Название и цвет")
                OutlinedTextField(
                    value = name,
                    onValueChange = { t ->
                        name = t
                        if (t.isNotBlank()) upd { it.copy(name = t.trim()) }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ROUTE_COLORS.forEach { c ->
                        val sel = c == r.color
                        Box(
                            Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .border(BorderStroke(2.dp, if (sel) C.Text else Color.Transparent), CircleShape)
                                .padding(4.dp)
                                .clip(CircleShape)
                                .background(Color(c))
                                .clickable(role = Role.RadioButton) { upd { it.copy(color = c) } },
                        )
                    }
                }

                Label("Приложения · ${r.apps.size}")
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface)) {
                    r.apps.forEach { pkg ->
                        val context = LocalContext.current
                        val label by produceState(pkg, pkg) { value = InstalledApps.label(context, pkg) }
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AppIcon(pkg, 30.dp)
                            Text(label, fontSize = T.t16, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton(onClick = { upd { it.copy(apps = it.apps - pkg) } }) {
                                Icon(Icons.Close, contentDescription = "Убрать", tint = C.Muted, modifier = Modifier.size(18.dp))
                            }
                        }
                        HorizontalDivider(color = C.Border)
                    }
                    TextButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                        Icon(Icons.Plus, contentDescription = null, tint = C.AccentText, modifier = Modifier.size(18.dp))
                        Text("  Добавить приложения", color = C.AccentText)
                    }
                }

                Label("Серверы, по порядку")
                val activeIdx = (now as? RouteNow.Up)?.let {
                    val sid = vpn.routeServers[r.id]
                    r.blocks.indexOfFirst { b ->
                        Blocks.skipReason(b, mobile) == null && Blocks.candidates(b, data, usable).any { p -> p.id == sid }
                    }
                } ?: -1
                if (r.blocks.isEmpty()) {
                    Text(
                        "Блоков нет — работает запасной вариант ниже.",
                        fontSize = T.t13, color = C.Warn,
                    )
                }
                // Блоки одной высоты едут на новое место, как в «Приоритете». Список не прокручивается
                // сам (его прокручивает весь экран), поэтому высота ограничена, а не бесконечна
                if (r.blocks.isNotEmpty()) LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 4000.dp),
                    userScrollEnabled = false,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                itemsIndexed(r.blocks, key = { _, b -> b.id }) { i, b ->
                    val cands = Blocks.candidates(b, data, usable)
                    val active = i == activeIdx
                    val canReorder = r.blocks.size > 1
                    Row(
                        Modifier
                            .zIndex(if (moved?.first == b.id) 1f else 0f)
                            .animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = slideSpec)
                            .fillMaxWidth()
                            .movedGlow(moved?.takeIf { it.first == b.id }?.second ?: 0, 14.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (active) C.AccentBg else C.Surface)
                            .clickable(role = Role.Button) { editing = b to false }
                            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = if (canReorder) 2.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)).background(if (active) C.Accent else C.Chip),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("${i + 1}", fontWeight = FontWeight.Bold, fontSize = T.t13, color = if (active) C.Bg else C.Text)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(Blocks.title(b, data, all), fontSize = T.t14, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // Одна строка при любом состоянии, как у блоков «Приоритета»: высота одинаковая
                            RouteBlockFoot(b, cands, delays, if (active) vpn.routeServers[r.id] else null)
                        }
                        if (canReorder) {
                            IconButton(
                                onClick = { moveBlock(b.id, -1) },
                                enabled = i > 0, modifier = Modifier.size(36.dp),
                            ) { Icon(Icons.Up, contentDescription = "Выше", tint = if (i > 0) C.Muted else C.Border, modifier = Modifier.size(18.dp)) }
                            IconButton(
                                onClick = { moveBlock(b.id, 1) },
                                enabled = i < r.blocks.lastIndex, modifier = Modifier.size(36.dp),
                            ) { Icon(Icons.Down, contentDescription = "Ниже", tint = if (i < r.blocks.lastIndex) C.Muted else C.Border, modifier = Modifier.size(18.dp)) }
                        }
                    }
                }
                }
                OutlinedButton(
                    onClick = { adding = true },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("  Добавить блок", color = C.Text)
                }

                FallbackOptions(r.fallback) { fallback -> upd { it.copy(fallback = fallback) } }

                OutlinedButton(
                    onClick = { confirmDelete = true },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFF4A2A2A)),
                ) { Text("Удалить маршрут", color = C.Error) }
                Box(Modifier.height(16.dp))
            }
        }
    }

    if (picking) {
        val owners = data.routes.filter { it.id != r.id }.flatMap { o -> o.apps.map { it to o.name } }.toMap()
        AppPickerDialog(
            title = "В «${r.name}»",
            initial = r.apps.toSet(),
            owners = owners,
            onDone = { sel ->
                picking = false
                // Порядок: прежние приложения на своих местах, новые — в конце
                upd { cur -> cur.copy(apps = cur.apps.filter { it in sel } + sel.filter { it !in cur.apps }) }
            },
            onCancel = { picking = false },
        )
    }
    if (adding) {
        AddBlockDialog(
            onPick = { type ->
                adding = false
                editing = PriorityBlock(
                    id = UUID.randomUUID().toString().take(8),
                    type = type,
                    subscriptionId = data.subscriptions.firstOrNull()?.id,
                ) to true
            },
            onClose = { adding = false },
            hint = "Добавится в конец маршрута. Потом его можно переместить.",
        )
    }
    editing?.let { (b, isNew) ->
        BlockEditorDialog(
            vm, b, isNew,
            onClose = { editing = null },
            onSave = { nb ->
                upd { cur ->
                    val i = cur.blocks.indexOfFirst { it.id == nb.id }
                    cur.copy(blocks = if (i >= 0) cur.blocks.toMutableList().also { it[i] = nb } else cur.blocks + nb)
                }
            },
            onDelete = { id -> upd { cur -> cur.copy(blocks = cur.blocks.filter { it.id != id }) } },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Удалить «${r.name}»?") },
            text = { Text("Его приложения перейдут к остальным: ${restName(data)}.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; vm.deleteRoute(r.id) }) { Text("Удалить", color = C.Error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена", color = C.Muted) } },
            containerColor = C.Surface,
        )
    }
}

private fun List<PriorityBlock>.moved(id: String, delta: Int): List<PriorityBlock> {
    val i = indexOfFirst { it.id == id }
    val j = i + delta
    if (i < 0 || j !in indices) return this
    return toMutableList().also { val t = it[i]; it[i] = it[j]; it[j] = t }
}

@Composable
private fun Label(text: String) {
    Text(text, fontSize = T.t13, color = C.Muted, modifier = Modifier.padding(top = 8.dp))
}

@Composable
internal fun FallbackOptions(selected: RouteFallback, onSelect: (RouteFallback) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Label("Если ни один сервер не работает")
        FallbackRow("Без интернета", "По умолчанию. Ничего не уйдёт мимо VPN", selected == RouteFallback.BLOCK) {
            onSelect(RouteFallback.BLOCK)
        }
        FallbackRow("Пустить напрямую", "Приложения работают, но без VPN", selected == RouteFallback.DIRECT) {
            onSelect(RouteFallback.DIRECT)
        }
    }
}

@Composable
private fun FallbackRow(title: String, sub: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) C.AccentBg else C.Surface)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = C.Accent))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = T.t14)
            Text(sub, fontSize = T.t12, color = C.Muted)
        }
    }
}
