package com.mkred.xrayclient.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mkred.xrayclient.core.Blocks
import com.mkred.xrayclient.core.NetworkState
import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.BlockType
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.Profile
import java.util.UUID

private enum class BlockStatus(val label: String, val color: Color) {
    ACTIVE("АКТИВЕН", C.AccentText),
    OK("ГОТОВ", C.Muted),
    NO_WORKING("НЕТ РАБОЧИХ", C.Error),
    OVER_LIMIT("ВНЕ ЛИМИТА", C.Error),
    NOT_TESTED("НЕ ПРОВЕРЕН", C.Muted),
    EMPTY("НЕТ СЕРВЕРОВ", C.Warn),
    SKIPPED("ПРОПУЩЕН · НЕ МОБИЛЬНАЯ СЕТЬ", C.Warn),
}

/** Вызывается, когда ни один кандидат не прошёл условия блока. */
private fun unavailableStatus(cands: List<Profile>, delays: Map<String, Long>): BlockStatus = when {
    cands.isEmpty() -> BlockStatus.EMPTY
    cands.any { delays[it.id] == null } -> BlockStatus.NOT_TESTED
    cands.any { (delays[it.id] ?: -1) > 0 } -> BlockStatus.OVER_LIMIT
    else -> BlockStatus.NO_WORKING
}

/** Список блоков режима «Приоритет» (E1). */
@Composable
fun PriorityBlocksList(vm: MainViewModel, modifier: Modifier) {
    val data by vm.data.collectAsStateWithLifecycle()
    val usable by vm.usable.collectAsStateWithLifecycle()
    val all by vm.profiles.collectAsStateWithLifecycle()
    val delays by vm.delays.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Pair<PriorityBlock, Boolean>?>(null) }
    var adding by remember { mutableStateOf(false) }
    val predicted by vm.predictedServer.collectAsStateWithLifecycle()
    val mobile = data.blocks.any { it.mobileOnly } && NetworkState.isMobile()
    val listState = rememberLazyListState()
    // Последний перемещённый блок и номер нажатия: подсветка перезапускается на каждом нажатии
    var moved by remember { mutableStateOf<Pair<String, Int>?>(null) }

    // После перестановки сразу показываем сервер, который выберет служба (см. MainViewModel.predictedServer)
    val curId = if (vpn.profileId != null) predicted ?: vpn.profileId else null
    val blocks = data.blocks
    val activeIdx = Blocks.activeIndex(blocks, data, usable, mobile, curId, delays)

    fun move(id: String, delta: Int) {
        // Список держится за позицию, а не за первый видимый блок — иначе при сдвиге верхнего блока вниз
        // LazyColumn прокрутился бы следом за ним
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        moved = id to ((moved?.second ?: 0) + 1)
        vm.moveBlock(id, delta)
    }

    LazyColumn(modifier, state = listState, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(blocks, key = { _, b -> b.id }) { i, b ->
            val cands = Blocks.candidates(b, data, usable)
            val working = cands.filter { Blocks.passes(b, delays[it.id]) }.let { w ->
                if (data.metric == com.mkred.xrayclient.data.Metric.QUALITY) w.sortedByDescending { com.mkred.xrayclient.core.Quality.of(it, delays).score }
                else w.sortedBy { delays[it.id] }
            }
            val status = when {
                Blocks.skipReason(b, mobile) != null -> BlockStatus.SKIPPED
                i == activeIdx -> BlockStatus.ACTIVE
                working.isNotEmpty() -> BlockStatus.OK
                else -> unavailableStatus(cands, delays)
            }
            val flash = moved?.takeIf { it.first == b.id }?.second ?: 0
            BlockCard(
                modifier = Modifier
                    .zIndex(if (flash > 0) 1f else 0f)
                    .animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = slideSpec),
                flash = flash,
                index = i,
                block = b,
                title = Blocks.title(b, data, all),
                status = status,
                cands = cands,
                working = working,
                delays = delays,
                activeId = curId,
                canUp = i > 0,
                canDown = i < data.blocks.lastIndex,
                onUp = { move(b.id, -1) },
                onDown = { move(b.id, 1) },
                onClick = { editing = b to false },
            )
        }
        item(key = "add") {
            OutlinedButton(
                onClick = { adding = true },
                modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = slideSpec).fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(Icons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("  Добавить блок", color = C.Text)
            }
        }
        item(key = "fallback") {
            FallbackOptions(data.priorityFallback, vm::setPriorityFallback)
        }
        item(key = "hint") {
            Text(
                modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = slideSpec).padding(bottom = 12.dp),
                text = if (blocks.isEmpty()) "Пока блоков нет, сразу действует выбранный вариант."
                    else "Нажмите на блок, чтобы изменить или удалить его. " +
                        "На блок выше возвращаемся при первой успешной проверке.",
                fontSize = T.t12, lineHeight = T.t16, color = C.Muted,
            )
        }
    }

    if (adding) {
        AddBlockDialog(onPick = { type ->
            adding = false
            editing = PriorityBlock(
                id = UUID.randomUUID().toString().take(8),
                type = type,
                subscriptionId = data.subscriptions.firstOrNull()?.id,
            ) to true
        }, onClose = { adding = false })
    }
    editing?.let { (b, isNew) ->
        BlockEditorDialog(vm, b, isNew, onClose = { editing = null })
    }
}

/** Перестановка блоков: 0,22 с, быстрый старт и мягкая остановка — как в окне на Windows. */
/**
 * Зелёная рамка у перемещённого блока: держится, пока блок едет, потом за секунду гаснет.
 * [flash] — номер нажатия: подсветка перезапускается на каждом, 0 — нет подсветки.
 */
@Composable
internal fun Modifier.movedGlow(flash: Int, radius: androidx.compose.ui.unit.Dp): Modifier {
    val glow = remember { Animatable(0f) }
    LaunchedEffect(flash) {
        if (flash > 0) {
            glow.snapTo(1f)
            delay(400)
            glow.animateTo(0f, tween(800, easing = LinearOutSlowInEasing))
        } else glow.animateTo(0f, tween(200))
    }
    return drawWithContent {
        drawContent()
        val a = glow.value
        if (a > 0f) {
            val w = 2.dp.toPx()
            drawRoundRect(
                color = C.Accent.copy(alpha = a),
                topLeft = Offset(w / 2, w / 2),
                size = Size(size.width - w, size.height - w),
                cornerRadius = CornerRadius(radius.toPx() - w / 2),
                style = Stroke(w),
            )
        }
    }
}

internal val slideSpec = tween<IntOffset>(220, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))

@Composable
private fun BlockCard(
    modifier: Modifier,
    flash: Int,
    index: Int,
    block: PriorityBlock,
    title: String,
    status: BlockStatus,
    cands: List<Profile>,
    working: List<Profile>,
    delays: Map<String, Long>,
    activeId: String?,
    canUp: Boolean,
    canDown: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onClick: () -> Unit,
) {
    val active = status == BlockStatus.ACTIVE
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .fillMaxWidth()
            .movedGlow(flash, 16.dp)
            .clip(shape)
            .background(if (active) C.AccentBg else C.Surface)
            .border(BorderStroke(1.dp, if (active) C.AccentBorder else C.Border), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(if (active) C.Accent else C.Chip),
                contentAlignment = Alignment.Center,
            ) {
                Text("${index + 1}", fontWeight = FontWeight.Bold, fontSize = T.t14, color = if (active) C.Bg else C.Text)
            }
            Column(Modifier.weight(1f)) {
                val typeLabel = if (block.type == BlockType.SERVER) "СЕРВЕР" else block.type.title.uppercase()
                // Всегда одна строка: на узком экране обрезается тип, а состояние видно целиком.
                // У активного блока состояния нет — его и так видно по зелёной карточке
                if (block.type == BlockType.SERVER && !active) {
                    Text(status.label, fontSize = T.t11, fontWeight = FontWeight.SemiBold, color = status.color, maxLines = 1)
                } else Row {
                    Text(typeLabel, fontSize = T.t11, fontWeight = FontWeight.SemiBold, color = status.color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (status != BlockStatus.ACTIVE) Text(" · ${status.label}", fontSize = T.t11, fontWeight = FontWeight.SemiBold, color = status.color, maxLines = 1, softWrap = false)
                }
                Text(
                    title, fontSize = T.t16, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (status == BlockStatus.NO_WORKING || status == BlockStatus.SKIPPED) C.Muted else C.Text,
                )
            }
            if (canUp || canDown) {
                IconButton(onClick = onUp, enabled = canUp, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Up, contentDescription = "Выше", tint = if (canUp) C.Muted else C.Border, modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onDown, enabled = canDown, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Down, contentDescription = "Ниже", tint = if (canDown) C.Muted else C.Border, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Одна строка при любом состоянии: высота карточек одинаковая, перестановка не прыгает
        BlockFoot(
            block = block,
            cur = if (active) working.firstOrNull { it.id == activeId } else null,
            best = working.firstOrNull(),
            cands = cands,
            delays = delays,
            working = working.size,
            status = status,
        )
    }
}

/**
 * Нижняя строка блока (как blkFoot в окне Windows): слева — что в блоке и условия, справа —
 * главное число. У активного блока — текущий сервер и его пинг, у остальных — число серверов
 * и лучший пинг. Общая для блоков режима «Приоритет» и блоков маршрута.
 */
@Composable
private fun BlockFoot(
    block: PriorityBlock,
    cur: Profile?,
    best: Profile?,
    cands: List<Profile>,
    delays: Map<String, Long>,
    working: Int,
    status: BlockStatus,
) {
    val servers = cands.size
    val overLimit = status == BlockStatus.OVER_LIMIT
    // Имя конкретного сервера уже есть в заголовке. Оставляем место для лимита и замера.
    val single = block.type == BlockType.SERVER && servers == 1
    if (single && status == BlockStatus.NO_WORKING) {
        Text("Нет ответа", fontSize = T.t13, color = C.Error)
        return
    }
    val left = androidx.compose.ui.text.buildAnnotatedString {
        when {
            single && block.maxPingMs != null -> append("< ${block.maxPingMs} мс")
            single && cur != null -> append("Активен")
            single -> append("1 сервер")
            cur != null -> {
                pushStyle(androidx.compose.ui.text.SpanStyle(color = C.Text, fontWeight = FontWeight.SemiBold)); append(cur.name); pop()
                if (working > 1) append(" · ещё ${working - 1}")
            }
            servers == 0 -> append("Ни один сервер не подходит")
            else -> append("${serversWord(servers)} · рабочих $working")
        }
        if (!single && !overLimit) block.maxPingMs?.let { append(" · пинг < $it мс") }
        if (block.mobileOnly) append(" · мобильная сеть")
    }
    val right: Pair<String, Color>? = when {
        cur != null -> metricText(cur) to C.AccentText
        servers == 0 -> null
        single && overLimit -> delayText(delays[cands.single().id]) to C.Error
        overLimit -> "пинг ≥ ${block.maxPingMs} мс" to C.Error
        status == BlockStatus.NO_WORKING -> "не отвечают" to C.Error
        single && best != null -> metricText(best) to C.Muted
        best != null -> "лучший ${metricText(best)}" to C.Muted
        status == BlockStatus.NOT_TESTED -> "не проверен" to C.Muted
        else -> null
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(left, fontSize = T.t13, color = C.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        right?.let { (t, c) -> Text(t, fontSize = T.t13, color = c, fontWeight = if (cur != null) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }
    }
}

/** Нижняя строка блока маршрута: то же, что у блоков «Приоритета». */
@Composable
internal fun RouteBlockFoot(block: PriorityBlock, cands: List<Profile>, delays: Map<String, Long>, curId: String?) {
    val working = cands.filter { Blocks.passes(block, delays[it.id]) }.sortedBy { delays[it.id] }
    val status = if (working.isNotEmpty()) BlockStatus.OK else unavailableStatus(cands, delays)
    BlockFoot(block, working.firstOrNull { it.id == curId }, working.firstOrNull(), cands, delays, working.size, status)
}

private fun serversWord(n: Int): String {
    val m10 = n % 10
    val m100 = n % 100
    val w = when {
        m10 == 1 && m100 != 11 -> "сервер"
        m10 in 2..4 && m100 !in 12..14 -> "сервера"
        else -> "серверов"
    }
    return "$n $w"
}

// ---- E2: выбор типа ----

@Composable
fun AddBlockDialog(
    onPick: (BlockType) -> Unit,
    onClose: () -> Unit,
    hint: String = "Добавится в конец списка. Потом его можно переместить.",
) {
    val items = listOf(
        Triple(BlockType.SUB_KEYWORDS, "Из одной подписки — только серверы, в названии которых есть нужные слова", Icons.Filter),
        Triple(BlockType.SUBSCRIPTION, "Все включённые серверы подписки", Icons.Link),
        Triple(BlockType.SERVER, "Один выбранный сервер из выбранной подписки", Icons.Target),
        Triple(BlockType.ALL_KEYWORDS, "Например, все «Нидерланды» от любых провайдеров", Icons.Globe),
        Triple(BlockType.MOST_STABLE, "Топ-N по доступности за 24 ч из статистики", Icons.Chart),
        Triple(BlockType.MANUAL_SERVERS, "Добавленные вручную по ссылке, без подписки", Icons.Plus),
    )
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // Затемнение закрывает диалог по тапу, но с пульта на него не попасть — иначе «ОК» случайно закроет окно
        Box(Modifier.fillMaxSize().focusProperties { canFocus = false }.clickable(onClick = onClose), contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Color(0xFF15181E))
                    .clickable(enabled = false) { }
                    .systemBarsPadding()
                    .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).size(40.dp, 4.dp).clip(RoundedCornerShape(50)).background(C.Border))
                Text("Новый блок", fontSize = T.t20, fontWeight = FontWeight.Bold)
                Text(hint, fontSize = T.t13, color = C.Muted)
                items.forEach { (type, desc, icon) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(C.Surface)
                            .border(BorderStroke(1.dp, C.Border), RoundedCornerShape(14.dp))
                            .clickable(role = Role.Button) { onPick(type) }
                            .heightIn(min = 64.dp)
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(C.AccentBg), contentAlignment = Alignment.Center) {
                            Icon(icon, contentDescription = null, tint = C.AccentText, modifier = Modifier.size(20.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(type.title, fontSize = T.t16, fontWeight = FontWeight.SemiBold)
                            Text(desc, fontSize = T.t12, color = C.Muted)
                        }
                    }
                }
            }
        }
    }
}

// ---- E3: настройка блока ----

@Composable
fun BlockEditorDialog(
    vm: MainViewModel,
    initial: PriorityBlock,
    isNew: Boolean,
    onClose: () -> Unit,
    onSave: (PriorityBlock) -> Unit = vm::saveBlock,
    onDelete: (String) -> Unit = vm::deleteBlock,
) {
    val data by vm.data.collectAsStateWithLifecycle()
    val usable by vm.usable.collectAsStateWithLifecycle()
    val all by vm.profiles.collectAsStateWithLifecycle()
    val delays by vm.delays.collectAsStateWithLifecycle()
    val checking by vm.checking.collectAsStateWithLifecycle()
    var b by remember { mutableStateOf(initial) }
    var addWord by remember { mutableStateOf(false) }
    // Добавить слова к черновику: без пустых и без повторов (регистр не важен)
    fun addWords(words: List<String>) {
        val have = b.keywords.map { it.lowercase() }.toMutableSet()
        val add = words.map(String::trim).filter { it.isNotEmpty() && have.add(it.lowercase()) }
        if (add.isNotEmpty()) b = b.copy(keywords = b.keywords + add)
    }

    val needsSub = b.type in setOf(BlockType.SUB_KEYWORDS, BlockType.SUBSCRIPTION, BlockType.SERVER)
    val needsWords = b.type == BlockType.SUB_KEYWORDS || b.type == BlockType.ALL_KEYWORDS
    val preview = Blocks.candidates(b, data, usable).sortedBy { delays[it.id]?.takeIf { d -> d > 0 } ?: Long.MAX_VALUE }
    // Для блоков по словам — все включённые серверы, из которых слова выбирают
    val pool = if (!needsWords) null else usable.filter { b.type == BlockType.ALL_KEYWORDS || it.subscriptionId == b.subscriptionId }
    val rest = pool?.filter { p -> preview.none { it.id == p.id } }.orEmpty()
    val valid = (!needsSub || b.subscriptionId != null) &&
        (!needsWords || b.keywords.isNotEmpty()) &&
        (b.type != BlockType.SERVER || b.serverId != null)

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(C.Bg).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text("Отмена", color = C.Muted) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(b.type.title.uppercase(), fontSize = T.t11, color = C.AccentText, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(if (isNew) "Новый блок" else "Настройка блока", fontSize = T.t20, fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { onSave(b); onClose() }, enabled = valid) {
                    Text("Сохранить", color = if (valid) C.AccentText else C.Muted)
                }
            }

            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (needsSub) {
                    SubscriptionPicker(data, b.subscriptionId) { b = b.copy(subscriptionId = it, serverId = null) }
                }

                if (needsWords) {
                    // Слова плашками, как «Исключать по словам» у подписки: × убирает, «+ слово» добавляет
                    Text("В названии есть любое из слов", fontSize = T.t13, color = C.Muted)
                    FlowChips {
                        b.keywords.forEach { w ->
                            Row(
                                Modifier.clip(RoundedCornerShape(50)).background(C.AccentBg)
                                    .clickable(role = Role.Button, onClickLabel = "Убрать слово") { b = b.copy(keywords = b.keywords - w) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(w, fontSize = T.t13, color = C.AccentText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                Text("×", fontSize = T.t13, color = C.AccentText)
                            }
                        }
                        Text(
                            "+ слово", fontSize = T.t13, color = C.Muted,
                            modifier = Modifier.clip(RoundedCornerShape(50)).border(BorderStroke(1.dp, Color(0xFF3A3F4A)), RoundedCornerShape(50))
                                .clickable(role = Role.Button) { addWord = true }.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    Text("Регистр не важен. Выключенные серверы сюда не попадут.", fontSize = T.t12, color = C.Muted)
                    if (addWord) TextInputDialog(
                        "Сервер подходит, если в названии есть", "",
                        hint = "Например: Нидерланды или Германия. Регистр не важен.",
                        onDone = { w -> addWords(listOf(w)); addWord = false },
                        onClose = { addWord = false },
                    )
                }

                if (b.type == BlockType.MOST_STABLE) {
                    Text("Сколько серверов брать", fontSize = T.t13, color = C.Muted)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(3, 5, 10).forEach { n ->
                            ChoiceChip("Топ-$n", b.topN == n, Modifier.weight(1f)) { b = b.copy(topN = n) }
                        }
                    }
                    Text("Нужно хотя бы 3 проверки сервера за сутки — данные берутся из статистики.", fontSize = T.t12, color = C.Muted)
                }

                if (b.type == BlockType.SERVER) {
                    val subServers = all.filter { it.subscriptionId == b.subscriptionId }
                    Text("Сервер", fontSize = T.t13, color = C.Muted)
                    if (subServers.isEmpty()) Text("В подписке нет серверов", fontSize = T.t13, color = C.Warn)
                    subServers.forEach { p ->
                        val excluded = usable.none { it.id == p.id }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.RadioButton) { b = b.copy(serverId = p.id) }
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = b.serverId == p.id, onClick = { b = b.copy(serverId = p.id) },
                                colors = RadioButtonDefaults.colors(selectedColor = C.Accent),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(p.name, fontSize = T.t14, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (excluded) C.Muted else C.Text)
                                if (excluded) Text("исключён — в блоке не будет работать", fontSize = T.t11, color = C.Warn)
                            }
                            Text(delayText(delays[p.id]), fontSize = T.t13, color = delayColor(delays[p.id]))
                        }
                    }
                }

                if (b.type != BlockType.SERVER) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Подходят: ${serversWord(preview.size)}" + (pool?.let { " из ${it.size}" } ?: ""), fontSize = T.t14, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        val testing = preview.any { it.id in checking }
                        TextButton(onClick = { vm.testProfiles(preview) }, enabled = !testing && preview.isNotEmpty()) {
                            Text(if (testing) "Проверяю…" else "Проверить пинг", color = C.AccentText)
                        }
                    }
                    if (preview.isNotEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface)
                                .border(BorderStroke(1.dp, C.Border), RoundedCornerShape(14.dp)),
                        ) {
                            preview.take(30).forEach { p ->
                                val d = delays[p.id]
                                val ok = Blocks.passes(b, d)
                                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp)) {
                                    Text(
                                        if (needsWords) marked(p.name, b.keywords) else androidx.compose.ui.text.AnnotatedString(p.name),
                                        fontSize = T.t14, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (ok || d == null) C.Text else C.Muted, modifier = Modifier.weight(1f),
                                    )
                                    if (p.id in checking) PingSpinner() else Text(
                                        if (d != null && d > 0 && !ok) "${d} мс > порога" else delayText(d),
                                        fontSize = T.t13,
                                        color = if (d != null && d > 0 && !ok) C.Warn else delayColor(d),
                                    )
                                }
                            }
                            if (preview.size > 30) Text("ещё ${preview.size - 30}", fontSize = T.t12, color = C.Muted, modifier = Modifier.padding(14.dp))
                        }
                    } else if (needsWords) {
                        Text(
                            if (b.keywords.isEmpty()) "Добавьте слово или нажмите на сервер ниже" else "Ни один сервер не подходит",
                            fontSize = T.t13, color = C.Muted,
                        )
                    }
                    // Остальные серверы подписки (или всех подписок): видно, из чего выбирать и какие
                    // слова писать; нажатие дописывает название сервера в слова
                    if (rest.isNotEmpty()) {
                        Text("Не подходят · ${rest.size}", fontSize = T.t14, fontWeight = FontWeight.SemiBold)
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface)
                                .border(BorderStroke(1.dp, C.Border), RoundedCornerShape(14.dp)),
                        ) {
                            rest.take(50).forEach { p ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable(role = Role.Button, onClickLabel = "Добавить название в слова") { addWords(listOf(p.name)) }
                                        .heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(p.name, fontSize = T.t14, maxLines = 1, overflow = TextOverflow.Ellipsis, color = C.Muted, modifier = Modifier.weight(1f))
                                    Text("+ в слова", fontSize = T.t12, color = C.Muted)
                                }
                            }
                            if (rest.size > 50) Text("ещё ${rest.size - 50}", fontSize = T.t12, color = C.Muted, modifier = Modifier.padding(14.dp))
                        }
                    }
                }

                // Условия блока
                Panel {
                    Text("Условия блока", fontSize = T.t14, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Только если пинг ниже порога", fontSize = T.t14)
                            Text("Серверы медленнее порога не считаются рабочими", fontSize = T.t12, color = C.Muted)
                        }
                        Switch(
                            checked = b.maxPingMs != null,
                            onCheckedChange = { b = b.copy(maxPingMs = if (it) 150 else null) },
                            colors = SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                        )
                    }
                    if (b.maxPingMs != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(100, 150, 200, 300).forEach { ms ->
                                ChoiceChip("$ms мс", b.maxPingMs == ms, Modifier.weight(1f)) { b = b.copy(maxPingMs = ms) }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Только в мобильной сети", fontSize = T.t14)
                            Text("На Wi-Fi блок пропускается", fontSize = T.t12, color = C.Muted)
                        }
                        Switch(
                            checked = b.mobileOnly,
                            onCheckedChange = { b = b.copy(mobileOnly = it) },
                            colors = SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                        )
                    }
                }

                if (!isNew) {
                    OutlinedButton(
                        onClick = { onDelete(b.id); onClose() },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF4A2A2A)),
                    ) { Text("Удалить блок", color = C.Error) }
                }
                Box(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SubscriptionPicker(data: AppData, selected: String?, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Подписка", fontSize = T.t13, color = C.Muted)
        Box {
            OutlinedButton(
                onClick = { open = true },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                val name = data.subscriptions.firstOrNull { it.id == selected }?.name ?: "Выберите подписку"
                Text(name, color = C.Text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Down, contentDescription = null, tint = C.Muted, modifier = Modifier.size(18.dp))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                if (data.subscriptions.isEmpty()) {
                    DropdownMenuItem(text = { Text("Подписок нет") }, onClick = { open = false }, enabled = false)
                }
                data.subscriptions.forEach { s ->
                    DropdownMenuItem(
                        text = { Text(s.name + if (!s.enabled) " (выключена)" else "") },
                        onClick = { onSelect(s.id); open = false },
                    )
                }
            }
        }
    }
}

@Composable
fun ChoiceChip(text: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) C.AccentBg else C.Chip)
            .clickable(role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = T.t13, color = if (selected) C.AccentText else C.Text)
    }
}

/** Название сервера с подсвеченным словом блока (первое совпадение в названии). */
private fun marked(name: String, words: List<String>): androidx.compose.ui.text.AnnotatedString {
    var at = -1
    var len = 0
    words.map(String::trim).filter(String::isNotEmpty).forEach { w ->
        val i = name.indexOf(w, ignoreCase = true)
        if (i >= 0 && (at < 0 || i < at)) { at = i; len = w.length }
    }
    return androidx.compose.ui.text.buildAnnotatedString {
        append(name)
        if (at >= 0) addStyle(androidx.compose.ui.text.SpanStyle(color = C.AccentText, fontWeight = FontWeight.SemiBold), at, at + len)
    }
}
