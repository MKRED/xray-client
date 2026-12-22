package com.mkred.xrayclient.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.service.VpnStatus
import com.mkred.xrayclient.update.UpdateState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mkred.xrayclient.BuildConfig
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.Metric
import com.mkred.xrayclient.data.SplitMode
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Color
import com.mkred.xrayclient.core.XrayCore


/** Разделы настроек (вариант H1: список разделов, каждый — свой экран). */
private enum class SettingsPage(val title: String) {
    METRIC("Оценка серверов"),
    SPEED("Тест и автопроверка скорости"),
    PING("Проверка пинга"),
    APPS("Приложения через VPN"),
    RU("Российские сайты напрямую"),
    LOGS("Логи"),
    ABOUT("О приложении и обновления"),
}

@Composable
fun SettingsScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val data by vm.data.collectAsStateWithLifecycle()
    val offer by vm.offer.collectAsStateWithLifecycle()
    val update = offer.release
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val checking by vm.checkingUpdate.collectAsStateWithLifecycle()
    val geoUpdating by vm.geoUpdating.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var testUrl by remember(data.testUrl) { mutableStateOf(data.testUrl) }
    var showLog by remember { mutableStateOf(false) }
    var pickApps by remember { mutableStateOf(false) }
    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let { vm.saveLog(it) }
    }
    androidx.activity.compose.BackHandler(enabled = page != null) { page = null }

    val quality = data.metric == Metric.QUALITY
    val current = page
    if (current == null) {
        // ---------------- список разделов ----------------
        Column(
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Настройки", fontSize = T.t20, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 20.dp))

            GroupLabel("ВЫБОР СЕРВЕРА")
            SettingsGroup {
                SettingsRow(
                    Icons.Chart, IconTone.GREEN, "Оценка серверов",
                    if (quality) "Качество · ${data.qSpeedMax} Мбит/с · ${data.qPingFull}–${data.qPingZero} мс" else "Задержка · только пинг",
                ) { page = SettingsPage.METRIC }
                RowDivider()
                SettingsRow(
                    Icons.Bolt, IconTone.GREEN, "Тест и автопроверка скорости",
                    "Пакет ${data.speedTestMb} МБ · " + when {
                        !quality -> "автопроверка — в режиме «Качество»"
                        data.autoCheck -> "автопроверка вкл"
                        else -> "автопроверка выкл"
                    } + if (quality && data.sweep) " · обход раз в ${data.sweepHours} ч" else "",
                ) { page = SettingsPage.SPEED }
                RowDivider()
                SettingsRow(
                    Icons.Clock, IconTone.GREEN, "Проверка пинга",
                    "Текущий раз в ${data.checkIntervalSec} с · все раз в ${maxOf(3, data.checkIntervalSec / 60)} мин · " + data.testUrl.substringAfter("://").substringBefore('/').removePrefix("www."),
                ) { page = SettingsPage.PING }
            }

            GroupLabel("ПОДКЛЮЧЕНИЕ")
            SettingsGroup {
                SettingsRow(
                    Icons.Grid, IconTone.BLUE, "Приложения через VPN",
                    if (data.mode == com.mkred.xrayclient.data.SelectionMode.ROUTES) "В режиме «Маршруты» — по маршрутам"
                    else when (data.splitMode) {
                        SplitMode.ALL -> "Все приложения"
                        SplitMode.ONLY_SELECTED -> "Только выбранные · ${data.splitApps.size}"
                        SplitMode.BYPASS_SELECTED -> "Кроме выбранных · ${data.splitApps.size}"
                    },
                ) { page = SettingsPage.APPS }
                RowDivider()
                SettingsRow(
                    null, IconTone.BLUE, "Российские сайты напрямую",
                    if (data.geoUpdatedAt == 0L) "Базы встроенные" else "Базы обновлены ${agoText(data.geoUpdatedAt)}",
                    badgeText = "RU",
                    trailing = {
                        androidx.compose.material3.Switch(
                            checked = data.bypassRu,
                            onCheckedChange = { vm.setBypassRu(it) },
                            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                        )
                    },
                ) { page = SettingsPage.RU }
                RowDivider()
                SettingsRow(
                    Icons.Home, IconTone.BLUE, "Локальная сеть мимо VPN",
                    if (data.bypassLan) "Роутер, принтер, NAS и ТВ — напрямую" else "Выключено: всё идёт через VPN",
                    trailing = {
                        androidx.compose.material3.Switch(
                            checked = data.bypassLan,
                            onCheckedChange = { vm.setBypassLan(it) },
                            modifier = Modifier.focusProperties { canFocus = false },
                            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                        )
                    },
                ) { vm.setBypassLan(!data.bypassLan) }
                RowDivider()
                SettingsRow(
                    Icons.Bolt, IconTone.BLUE, "Блокировать QUIC",
                    if (data.blockQuic) "Видео и сайты идут по TCP — ровнее через VPN" else "QUIC разрешён",
                    trailing = {
                        androidx.compose.material3.Switch(
                            checked = data.blockQuic,
                            onCheckedChange = { vm.setBlockQuic(it) },
                            // Строка делает то же самое — с пульта одна остановка вместо двух
                            modifier = Modifier.focusProperties { canFocus = false },
                            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                        )
                    },
                ) { vm.setBlockQuic(!data.blockQuic) }
                RowDivider()
                SettingsRow(
                    Icons.Shield, IconTone.BLUE, "Постоянная VPN", "Системные настройки Android",
                    trailing = { Icon(Icons.External, contentDescription = null, tint = Color(0xFF6B7280), modifier = Modifier.size(18.dp)) },
                ) {
                    // На части ТВ этого экрана нет
                    runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { vm.message.value = "На этом устройстве нет настроек VPN" }
                }
            }

            GroupLabel("СИСТЕМА")
            SettingsGroup {
                SettingsRow(
                    Icons.Lines, IconTone.GRAY, "Логи",
                    when (data.logLevel) { "warning" -> "Ошибки"; "debug" -> "Подробный"; else -> "Обычный" } +
                        " · " + formatBytes(remember(data.logLevel) { runCatching { com.mkred.xrayclient.log.AppLog.current.length() }.getOrDefault(0L) }),
                ) { page = SettingsPage.LOGS }
                RowDivider()
                SettingsRow(
                    Icons.Info, IconTone.GRAY, "О приложении и обновления",
                    "${BuildConfig.VERSION_NAME} · " + (update?.let { "доступна ${it.tag}" } ?: "последняя версия"),
                    badge = update != null,
                ) { page = SettingsPage.ABOUT }
            }
            Box(Modifier.height(16.dp))
        }
    } else {
        // ---------------- экран раздела ----------------
        Column(
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.IconButton(onClick = { page = null }) {
                    Icon(Icons.Back, contentDescription = "Назад", tint = C.Text)
                }
                Text(current.title, fontSize = T.t20, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            when (current) {
                SettingsPage.METRIC -> {
        Panel {
            Text("Как оценивать серверы", fontWeight = FontWeight.SemiBold, fontSize = T.t16)
            Text("Одна метрика для всего приложения: по ней показываются серверы и выбирается лучший", fontSize = T.t12, color = C.Muted)
            Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricCard(
                    "Задержка", "Только пинг. Без расхода трафика", data.metric == Metric.LATENCY, Modifier.weight(1f),
                    sample = { Text("48 мс", fontSize = T.t13, fontWeight = FontWeight.Bold, color = C.AccentText) },
                ) { vm.setMetric(Metric.LATENCY) }
                MetricCard(
                    "Качество", "Скорость, пинг и стабильность", data.metric == Metric.QUALITY, Modifier.weight(1f),
                    sample = {
                        Text(
                            "85", fontSize = T.t13, fontWeight = FontWeight.Bold, color = C.Bg,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(C.Accent).padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    },
                ) { vm.setMetric(Metric.QUALITY) }
            }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface2).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Из чего складывается качество", fontSize = T.t12, color = C.Muted)
                WeightRow("Скорость", 1f, C.Accent, "50 балл.")
                WeightRow("Пинг", 0.6f, C.Blue, "30 балл.")
                WeightRow("Стабильность", 0.4f, Purple, "20 балл.")
                Text(
                    "${data.qSpeedMax} Мбит/с и выше — максимум скорости · пинг ${data.qPingFull} мс и ниже — максимум, ${data.qPingZero} мс и выше — ноль · стабильность — доступность за 24 ч. " +
                        "Без замера скорости за последние сутки оценка неполная (≈, максимум 50).",
                    fontSize = T.t11, color = Color(0xFF6B7280),
                )
            }
        }
        if (data.metric == Metric.QUALITY) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, top = 4.dp)) {
                Text("ШКАЛЫ КАЧЕСТВА", fontSize = T.t12, color = C.Muted, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                val isDefault = data.qSpeedMax == 50 && data.qPingFull == 50 && data.qPingZero == 500
                TextButton(onClick = { vm.resetQualityLimits() }, enabled = !isDefault) {
                    Text("Сбросить", color = if (isDefault) C.Muted else C.AccentText)
                }
            }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.Surface)
                    .border(1.dp, C.Border, RoundedCornerShape(18.dp)),
            ) {
                LimitRow(
                    "Скорость", "полный балл от · 50 баллов", C.Accent, data.qSpeedMax, "Мбит/с",
                    onMinus = { vm.setQualityLimits(speedMax = data.qSpeedMax - 10) },
                    onPlus = { vm.setQualityLimits(speedMax = data.qSpeedMax + 10) },
                    canMinus = data.qSpeedMax > 10, canPlus = data.qSpeedMax < 500,
                )
                RowDivider()
                LimitRow(
                    "Пинг: максимум", "полный балл до · 30 баллов", C.Blue, data.qPingFull, "мс",
                    onMinus = { vm.setQualityLimits(pingFull = data.qPingFull - 10) },
                    onPlus = { vm.setQualityLimits(pingFull = data.qPingFull + 10) },
                    canMinus = data.qPingFull > 10, canPlus = data.qPingFull < 300,
                )
                RowDivider()
                LimitRow(
                    "Пинг: ноль", "ноль баллов от", C.Blue.copy(alpha = 0.4f), data.qPingZero, "мс",
                    onMinus = { vm.setQualityLimits(pingZero = data.qPingZero - 50) },
                    onPlus = { vm.setQualityLimits(pingZero = data.qPingZero + 50) },
                    canMinus = data.qPingZero > data.qPingFull + 50, canPlus = data.qPingZero < 3000,
                )
                RowDivider()
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(8.dp, 28.dp).clip(RoundedCornerShape(4.dp)).background(Purple))
                    Column(Modifier.weight(1f)) {
                        Text("Стабильность", fontSize = T.t14)
                        Text("доступность за 24 ч · 20 баллов", fontSize = T.t11, color = C.Muted)
                    }
                }
            }
            val ex = remember(data.qSpeedMax, data.qPingFull, data.qPingZero) {
                val sp = ((25f / data.qSpeedMax).coerceIn(0f, 1f) * 50).toInt()
                val pg = (((data.qPingZero - 120f) / (data.qPingZero - data.qPingFull)).coerceIn(0f, 1f) * 30).toInt()
                Triple(sp, pg, 19)
            }
            val total = ex.first + ex.second + ex.third
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface2).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Пример: 25 Мбит/с · 120 мс · 99% → ${ex.first} + ${ex.second} + ${ex.third}", fontSize = T.t12, color = C.Muted, modifier = Modifier.weight(1f))
                Text(
                    "$total", fontSize = T.t14, fontWeight = FontWeight.Bold, color = C.Bg,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (total >= 80) C.Accent else if (total >= 50) C.Warn else C.Error)
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                )
            }
        }
                }
                SettingsPage.SPEED -> {
        Panel {
            Text("Тест скорости", fontWeight = FontWeight.SemiBold, fontSize = T.t16)
            Text("Размер файла, который скачивается через сервер. Больше — точнее, но дороже по трафику", fontSize = T.t12, color = C.Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1 to "быстро", 5 to "обычно", 10 to "точнее", 25 to "максимум").forEach { (mb, hint) ->
                    val sel = data.speedTestMb == mb
                    Column(
                        Modifier
                            .weight(1f)
                            .height(56.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (sel) C.AccentBg else C.Chip)
                            .then(if (sel) Modifier.border(2.dp, C.Accent, RoundedCornerShape(12.dp)) else Modifier)
                            .clickable(role = Role.RadioButton) { vm.setSpeedTestMb(mb) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("$mb МБ", fontSize = T.t16, fontWeight = FontWeight.SemiBold, color = if (sel) C.AccentText else C.Text)
                        Text(hint, fontSize = T.t11, color = C.Muted)
                    }
                }
            }
            Text(
                "Тест запускается вручную на экране подписки или сервера. Подписки с лимитом трафика можно исключить там же.",
                fontSize = T.t12, color = C.Muted,
            )
        }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Автопроверка скорости", fontWeight = FontWeight.SemiBold, fontSize = T.t16)
                    Text("Следит за текущим сервером и переходит на более быстрый, если этот просел или «замёрз»", fontSize = T.t12, color = C.Muted)
                }
                androidx.compose.material3.Switch(
                    checked = data.autoCheck && data.metric == Metric.QUALITY,
                    enabled = data.metric == Metric.QUALITY,
                    onCheckedChange = { vm.setAutoCheck(it) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                )
            }
            if (data.metric != Metric.QUALITY) {
                Text(
                    "Работает только в режиме «Качество» — в режиме «Задержка» серверы оцениваются только по пингу, без тестов и трафика.",
                    fontSize = T.t12, color = C.Warn,
                )
            }
            if (data.autoCheck && data.metric == Metric.QUALITY) {
                Text("Считать сервер медленным, если ниже", fontSize = T.t13, color = C.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 5, 10).forEach { v ->
                        val sel = data.slowMbps == v
                        Box(
                            Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (sel) C.AccentBg else C.Chip)
                                .then(if (sel) Modifier.border(2.dp, C.Accent, RoundedCornerShape(12.dp)) else Modifier)
                                .clickable(role = Role.RadioButton) { vm.setSlowMbps(v) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("$v Мбит/с", fontSize = T.t14, color = if (sel) C.AccentText else C.Text, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface2).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Как это работает", fontSize = T.t12, color = C.Muted)
                    StepRow("1", C.AccentText, "Идёт загрузка и скорость хорошая — ничего не делаем")
                    StepRow("2", C.AccentText, "Трафика нет — лёгкая проверка раз в 30 с, при выключенном экране раз в 5 мин")
                    StepRow("3", C.Warn, "Медленно или «заморозка» — сразу ищем замену: сервер, недавно замеренный быстрее порога, берём без тестов, иначе меряем до 6 кандидатов")
                    StepRow("4", C.Warn, "Первый быстрее порога — переключаемся. Никто не дотянул — берём лучшего, если он в 1,5 раза быстрее текущего")
                    Text(
                        "замер свежий 10 мин — повторно не меряем · кандидаты меряются пакетом из «Тест скорости» · каждый замер сразу меняет качество сервера · подписки с запретом теста не проверяются · в режиме «Вручную» не работает",
                        fontSize = T.t11, color = Color(0xFF6B7280),
                    )
                }
            }
        }

        // ---- плановая проверка всех серверов (вариант I2) ----
        val speedRun by vm.speedRun.collectAsStateWithLifecycle()
        val profiles by AppStore.usable.collectAsStateWithLifecycle()
        val sweepCount = remember(profiles, data.subscriptions) { com.mkred.xrayclient.core.SpeedSweep.eligible().size }
        GroupLabel("ПЛАНОВАЯ ПРОВЕРКА ВСЕХ СЕРВЕРОВ")
        SettingsGroup {
            SwitchRow(
                "Обновлять замеры по таймеру",
                if (quality) "Чтобы оценка всех серверов была полной" else "Работает только в режиме «Качество»",
                data.sweep, enabled = quality,
            ) { vm.setSweep(it) }
            RowDivider()
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Как часто", fontSize = T.t16)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(3, 6, 9, 12).forEach { h ->
                        val sel = data.sweepHours == h
                        Box(
                            Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(10.dp))
                                .background(if (sel) C.AccentBg else C.Chip)
                                .then(if (sel) Modifier.border(2.dp, C.Accent, RoundedCornerShape(10.dp)) else Modifier)
                                .clickable(role = Role.RadioButton) { vm.setSweepHours(h) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("$h ч", fontSize = T.t14, color = if (sel) C.AccentText else C.Text, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
            RowDivider()
            SwitchRow("На мобильной сети", "Выкл — только по Wi‑Fi", data.sweepMobile) { vm.setSweepMobile(it) }
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Surface2).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InfoLine("Последний обход", if (data.sweepLastAt == 0L) "ещё не было" else "${agoText(data.sweepLastAt)} · ${data.sweepLastCount} серв.")
            val next = com.mkred.xrayclient.core.SpeedSweep.nextAt()
            InfoLine(
                "Следующий",
                when {
                    !data.sweep || !quality -> "выключено"
                    next <= System.currentTimeMillis() -> "при простое"
                    else -> "через ~${((next - System.currentTimeMillis()) / 3_600_000L).coerceAtLeast(1)} ч"
                },
            )
            val perRun = sweepCount * data.speedTestMb
            InfoLine("Трафик", "≈ $perRun МБ за обход · ≈ ${perRun * 24 / data.sweepHours} МБ/сут")
            OutlinedButton(
                onClick = {
                    if (!vm.sweepNow()) android.widget.Toast.makeText(context, "Уже идёт тест скорости", android.widget.Toast.LENGTH_SHORT).show()
                },
                enabled = speedRun == null && sweepCount > 0,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(
                    speedRun?.let { "Идёт проверка: ${it.index + 1} из ${it.ids.size}" } ?: "Проверить сейчас",
                    color = if (speedRun == null) C.Text else C.Muted,
                )
            }
        }
        Text(
            "Работает при включённом VPN. Проверяются все серверы, кроме исключённых, отключённых подписок и источников с запретом теста; недоступные пропускаются. " +
                "Серверы по одному, пакетом выше. Если начинается загрузка — обход уступает и продолжится позже.",
            fontSize = T.t12, color = Color(0xFF6B7280),
        )
                }
                SettingsPage.PING -> {
        Panel {
            Text("Проверка серверов во время работы", fontWeight = FontWeight.SemiBold)
            Text("Как часто пинговать текущий сервер. Если он не ответил — сразу проверяются все", fontSize = T.t12, color = C.Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 30, 60, 120).forEach { sec ->
                    val sel = data.checkIntervalSec == sec
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) C.AccentBg else C.Chip)
                            .clickable(role = Role.RadioButton) { vm.setInterval(sec) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("$sec с", color = if (sel) C.AccentText else C.Text, fontSize = T.t13)
                    }
                }
            }
            OutlinedTextField(
                value = testUrl,
                onValueChange = { testUrl = it },
                label = { Text("Адрес для проверки") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (testUrl != data.testUrl) {
                TextButton(onClick = { vm.setTestUrl(testUrl) }) { Text("Сохранить", color = C.AccentText) }
            }
            Text(
                "Все серверы пингуются реже: раз в ${maxOf(3, data.checkIntervalSec / 60)} мин, при выключенном экране — раз в 5 мин " +
                    "(текущий — раз в минуту). Каждая проверка — отдельное соединение, так экономится батарея.",
                fontSize = T.t12, color = C.Muted,
            )
        }
                }
                SettingsPage.APPS -> {
        if (data.mode == com.mkred.xrayclient.data.SelectionMode.ROUTES) {
            Text(
                "Сейчас включён режим «Маршруты»: какие приложения идут через VPN, задаётся в маршрутах на вкладке «Режим». " +
                    "Эта настройка действует в режимах «Быстрый», «Приоритет» и «Вручную».",
                fontSize = T.t13, color = C.Warn,
            )
        }
        Panel {
            Text("Приложения через VPN", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    SplitMode.ALL to "Все",
                    SplitMode.ONLY_SELECTED to "Только выбранные",
                    SplitMode.BYPASS_SELECTED to "Кроме выбранных",
                ).forEach { (m, label) ->
                    val sel = data.splitMode == m
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) C.AccentBg else C.Chip)
                            .clickable(role = Role.RadioButton) { vm.setSplitMode(m) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label, color = if (sel) C.AccentText else C.Text, fontSize = T.t12,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
            }
            Text(
                when (data.splitMode) {
                    SplitMode.ALL -> "Весь трафик телефона идёт через VPN."
                    SplitMode.ONLY_SELECTED ->
                        if (data.splitApps.isEmpty()) "Выберите приложения — пока список пуст, через VPN идут все."
                        else "Через VPN идут только выбранные приложения (${data.splitApps.size}), остальные — напрямую."
                    SplitMode.BYPASS_SELECTED ->
                        "Выбранные приложения (${data.splitApps.size}) идут напрямую, остальные — через VPN."
                },
                fontSize = T.t12, color = C.Muted,
            )
            if (data.splitMode != SplitMode.ALL) {
                OutlinedButton(onClick = { pickApps = true }) {
                    Text("Выбрать приложения (${data.splitApps.size})", color = C.Text)
                }
            }
            Text("Изменения применяются сразу, без отключения VPN.", fontSize = T.t12, color = C.Muted)
        }
                }
                SettingsPage.RU -> {
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Российские сайты — напрямую", fontWeight = FontWeight.SemiBold)
                    Text("Открываются без VPN, даже в приложениях, которые идут через VPN", fontSize = T.t12, color = C.Muted)
                }
                androidx.compose.material3.Switch(
                    checked = data.bypassRu,
                    onCheckedChange = { vm.setBypassRu(it) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                )
            }
            Text(
                "Напрямую: домены .ru, .su, .рф, известные российские сервисы и сайты на российских IP. " +
                    "Заблокированные в России сайты всё равно идут через VPN.",
                fontSize = T.t12, color = C.Muted,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (data.geoUpdatedAt == 0L) "Базы: встроенные в приложение"
                    else "Базы обновлены ${java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.forLanguageTag("ru")).format(java.util.Date(data.geoUpdatedAt))}",
                    fontSize = T.t12, color = C.Muted, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.updateGeo() }, enabled = !geoUpdating) {
                    Text(if (geoUpdating) "Обновляю…" else "Обновить базы", color = C.AccentText)
                }
            }
        }
                }
                SettingsPage.LOGS -> {
        Panel {
            Text("Логи", fontWeight = FontWeight.SemiBold)
            Text(
                "Приложение, ядро Xray и падения пишутся в один файл. При отправке UUID и ссылки на подписки и серверы скрываются.",
                fontSize = T.t12, color = C.Muted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("warning" to "Ошибки", "info" to "Обычный", "debug" to "Подробный").forEach { (lvl, label) ->
                    val sel = data.logLevel == lvl
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) C.AccentBg else C.Chip)
                            .clickable(role = Role.RadioButton) { vm.setLogLevel(lvl) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, color = if (sel) C.AccentText else C.Text, fontSize = T.t13)
                    }
                }
            }
            if (data.logLevel == "debug") {
                Text("В подробном режиме в лог попадают адреса сайтов, которые вы открываете.", fontSize = T.t12, color = C.Warn)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showLog = true }, modifier = Modifier.weight(1f)) { Text("Открыть", color = C.Text) }
                OutlinedButton(onClick = { vm.shareLog() }, modifier = Modifier.weight(1f)) { Text("Отправить", color = C.Text) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        // На ТВ может не быть системного окна выбора файла
                        runCatching { saveLog.launch("xray-client-log.txt") }
                            .onFailure { vm.message.value = "На этом устройстве нельзя выбрать файл для сохранения" }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("В файл", color = C.Text) }
                OutlinedButton(onClick = { vm.clearLog() }, modifier = Modifier.weight(1f)) { Text("Очистить", color = C.Muted) }
            }
        }
                }
                SettingsPage.ABOUT -> {
        Panel {
            Text("Обновления", fontWeight = FontWeight.SemiBold)
            Text("Установлена версия ${BuildConfig.VERSION_NAME}", fontSize = T.t13, color = C.Muted)
            Text(remember { XrayCore.version() }, fontSize = T.t12, color = C.Muted)
            if (updateState == UpdateState.Idle) {
                OutlinedButton(
                    onClick = { vm.checkUpdate() },
                    enabled = !checking,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (checking) "Проверяю…" else "Проверить обновления") }
            }
            if (update != null || updateState != UpdateState.Idle) {
                androidx.compose.material3.HorizontalDivider(color = C.Border)
                UpdateAction(vm, offer, updateState)
            }
        }
        UpdateRouting(vm)
        SettingsGroup {
            SettingsRow(
                Icons.GitHub, IconTone.GRAY, "CrossWay на GitHub", "Исходный код и релизы",
                trailing = { Icon(Icons.ExternalLink, contentDescription = null, tint = C.Muted, modifier = Modifier.size(18.dp)) },
            ) {
                val url = android.net.Uri.parse("https://github.com/${BuildConfig.UPDATE_REPO}")
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    .onFailure { vm.message.value = "Не удалось открыть браузер. $url" }
            }
        }
                }
            }
            Box(Modifier.height(16.dp))
        }
    }

    if (showLog) LogViewer(vm, onClose = { showLog = false })

    if (pickApps) {
        AppPickerDialog(
            title = if (data.splitMode == SplitMode.ONLY_SELECTED) "Через VPN" else "Мимо VPN",
            initial = data.splitApps,
            onDone = { vm.setSplitApps(it); pickApps = false },
            onCancel = { pickApps = false },
        )
    }
}

private enum class IconTone(val bg: Color, val fg: Color) {
    GREEN(Color(0xFF1C2A22), Color(0xFF7EE2A8)),
    BLUE(Color(0xFF1E2638), Color(0xFF6EA8FE)),
    GRAY(Color(0xFF232833), Color(0xFFB9C3D4)),
}

@Composable
private fun GroupLabel(text: String) {
    Text(text, fontSize = T.t12, color = C.Muted, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
}

@Composable
private fun SettingsGroup(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.Surface)
            .border(1.dp, C.Border, RoundedCornerShape(18.dp)),
        content = content,
    )
}

@Composable
private fun RowDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF1F232B)))
}

@Composable
private fun UpdateRouting(vm: MainViewModel) {
    val data by vm.data.collectAsStateWithLifecycle()
    val vpn by vm.vpn.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val connected = vpn.status == VpnStatus.CONNECTED
    val via = connected && data.updateViaVpn
    val routes = via && data.mode == SelectionMode.ROUTES
    val selected = data.routes.firstOrNull { it.id == data.updateRouteId }
    SettingsGroup {
        SettingsRow(
            Icons.Shield, if (connected) IconTone.BLUE else IconTone.GRAY, "Скачивать обновления через VPN",
            when {
                vpn.status == VpnStatus.CONNECTING -> "Подключение к VPN…"
                !connected -> "VPN выключен · напрямую"
                !via -> "Напрямую, мимо VPN"
                routes -> selected?.name?.let { "Маршрут · $it" } ?: "Выберите маршрут ниже"
                else -> "Через текущий сервер"
            },
            enabled = connected,
            trailing = {
                androidx.compose.material3.Switch(
                    checked = via,
                    enabled = connected,
                    onCheckedChange = vm::setUpdateViaVpn,
                    modifier = Modifier.focusProperties { canFocus = false },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
                )
            },
        ) { vm.setUpdateViaVpn(!via) }
    }
    if (routes) {
        GroupLabel("МАРШРУТ ДЛЯ ОБНОВЛЕНИЙ")
        if (data.routes.isNotEmpty()) SettingsGroup {
            Column(Modifier.selectableGroup()) {
                data.routes.forEachIndexed { index, route ->
                    if (index > 0) RowDivider()
                    val checked = route.id == selected?.id
                    val color = Color(route.color)
                    val server = vpn.routeServers[route.id]
                    val detail = when {
                        route.id !in vpn.routeServers -> "Подключение…"
                        server != null -> profiles.firstOrNull { it.id == server }?.name ?: "Через VPN"
                        route.fallback == RouteFallback.DIRECT -> "Нет сервера · напрямую"
                        else -> "Нет сервера · без интернета"
                    }
                    Row(
                        Modifier.fillMaxWidth().selectable(checked, role = Role.RadioButton,
                            onClick = { vm.setUpdateRoute(route.id) })
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center) {
                            val name = route.name.trim().ifEmpty { "?" }
                            Text(name.substring(0, name.offsetByCodePoints(0, 1)).uppercase(),
                                fontWeight = FontWeight.Bold, color = color, fontSize = T.t16)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(route.name, fontSize = T.t16, lineHeight = 20.sp)
                            Text(detail, fontSize = T.t12, color = C.Muted)
                        }
                        RadioButton(selected = checked, onClick = null)
                    }
                }
            }
        }
    }
    val paused = routes && (selected == null || selected.id !in vpn.routeServers ||
        (vpn.routeServers[selected.id] == null && selected.fallback == RouteFallback.BLOCK))
    Text(
        when {
            routes && data.routes.isEmpty() -> "Обновления приостановлены. Создайте маршрут на вкладке «Режим»."
            routes && selected == null -> "Проверка и скачивание приостановлены до выбора маршрута."
            paused -> "Обновления приостановлены. Дождитесь подключения сервера или выберите другой маршрут."
            routes -> "Проверка и скачивание следуют правилам маршрута. При выключенном VPN они идут напрямую."
            else -> "Обновления проверяются при запуске приложения, а ставятся только по кнопке. Когда VPN выключен, скачиваются напрямую."
        },
        fontSize = T.t12, color = if (paused) C.Warn else C.Muted, modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun SettingsRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    tone: IconTone,
    title: String,
    subtitle: String,
    badgeText: String? = null,
    enabled: Boolean = true,
    badge: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 60.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(tone.bg), contentAlignment = Alignment.Center) {
            if (icon != null) Icon(icon, contentDescription = null, tint = tone.fg, modifier = Modifier.size(18.dp))
            else Text(badgeText ?: "", fontSize = T.t11, fontWeight = FontWeight.Bold, color = tone.fg)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // Длинные заголовки («Скачивать обновления через VPN») переносятся, а не обрезаются
            Text(title, fontSize = T.t16, lineHeight = 20.sp)
            Text(subtitle, fontSize = T.t12, color = C.Muted, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        if (badge) Text(
            "новое", fontSize = T.t11, color = C.AccentText,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(C.AccentBg).padding(horizontal = 8.dp, vertical = 3.dp),
        )
        if (trailing != null) trailing()
        else Icon(Icons.Chevron, contentDescription = null, tint = Color(0xFF6B7280), modifier = Modifier.size(18.dp))
    }
}

/** Строка шкалы: метка слева, «−  значение  +» справа. */
@Composable
private fun LimitRow(
    label: String,
    sub: String,
    color: Color,
    value: Int,
    unit: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    canMinus: Boolean,
    canPlus: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(8.dp, 28.dp).clip(RoundedCornerShape(4.dp)).background(color))
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = T.t14)
            Text(sub, fontSize = T.t11, color = C.Muted)
        }
        OutlinedButton(
            onClick = onMinus, enabled = canMinus, modifier = Modifier.size(40.dp),
            shape = RoundedCornerShape(10.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) { Text("−", fontSize = 18.sp, color = if (canMinus) C.Text else C.Muted) }
        Row(Modifier.width(72.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.Bottom) {
            Text("$value", fontSize = T.t16, fontWeight = FontWeight.Bold)
            Text(" $unit", fontSize = T.t11, color = C.Muted)
        }
        OutlinedButton(
            onClick = onPlus, enabled = canPlus, modifier = Modifier.size(40.dp),
            shape = RoundedCornerShape(10.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) { Text("+", fontSize = 18.sp, color = if (canPlus) C.Text else C.Muted) }
    }
}


@Composable
private fun MetricCard(
    title: String,
    desc: String,
    selected: Boolean,
    modifier: Modifier,
    sample: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .fillMaxHeight()
            .clip(shape)
            .background(if (selected) C.AccentBg else C.Surface2)
            .border(if (selected) 2.dp else 1.dp, if (selected) C.Accent else C.Border, shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, fontSize = T.t14, fontWeight = FontWeight.SemiBold)
        sample()
        Text(desc, fontSize = T.t11, color = C.Muted)
    }
}

@Composable
private fun WeightRow(label: String, fraction: Float, color: Color, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, fontSize = T.t13, modifier = Modifier.width(100.dp))
        Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(50)).background(C.Border)) {
            Box(Modifier.fillMaxWidth(fraction).height(6.dp).clip(RoundedCornerShape(50)).background(color))
        }
        Text(value, fontSize = T.t12, color = C.Muted)
    }
}


@Composable
private fun StepRow(n: String, color: Color, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(n, fontSize = T.t13, fontWeight = FontWeight.Bold, color = color)
        Text(text, fontSize = T.t13)
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = T.t16, color = if (enabled) C.Text else C.Muted)
            Text(subtitle, fontSize = T.t12, color = if (enabled) C.Muted else C.Warn)
        }
        androidx.compose.material3.Switch(
            checked = checked && enabled,
            enabled = enabled,
            onCheckedChange = onChange,
            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.Accent, checkedThumbColor = C.Bg),
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, fontSize = T.t13, color = C.Muted, modifier = Modifier.weight(1f))
        Text(value, fontSize = T.t13)
    }
}
