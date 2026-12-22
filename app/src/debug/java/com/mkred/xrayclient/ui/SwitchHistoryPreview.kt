package com.mkred.xrayclient.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mkred.xrayclient.data.SwitchEvent
import com.mkred.xrayclient.data.SwitchKind

@Preview(name = "Телефон", widthDp = 360)
@Preview(name = "Крупный текст", widthDp = 320, fontScale = 1.25f)
@Preview(name = "Планшет", widthDp = 600)
@Composable
fun SwitchHistoryPreview() {
    val time = 1_700_000_000_000L
    val events = listOf(
        SwitchEvent(time, "Германия", "Финляндия", SwitchKind.FASTER, "быстрее на 140 мс", "Работа", 12, 12),
        SwitchEvent(time - 90_000, "Нидерланды", "Без интернета", SwitchKind.FAIL, "нет доступных серверов", "Браузеры", 8, 6),
        SwitchEvent(time - 160_000, "Франция", "Германия", SwitchKind.SETTINGS, "ручной выбор", connections = 0),
        SwitchEvent(time - 360_000, null, "Франция", SwitchKind.CONNECT, "быстрый старт"),
    )
    AppTheme {
        Surface(color = C.Bg, contentColor = C.Text) {
            Box(Modifier.padding(16.dp)) { SwitchHistory(events) }
        }
    }
}
