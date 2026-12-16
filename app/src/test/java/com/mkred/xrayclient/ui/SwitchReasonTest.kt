package com.mkred.xrayclient.ui

import com.mkred.xrayclient.data.SwitchEvent
import com.mkred.xrayclient.data.SwitchKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SwitchReasonTest {
    @Test fun routesStartOnSeparateLines() {
        val routes = listOf(
            "«Нейро» → «🇺🇸США, Нью-Йорк»",
            "«Соц» → «Auto 🇪🇺 → [🚀 Оптимальная]»",
            "«Работа» → без интернета (нет серверов)",
            "«Игры, видео» → напрямую (нет серверов)",
            "«Остальные» → «Берлин»",
        )
        val event = SwitchEvent(0, null, "Берлин", SwitchKind.CONNECT, "режим «Маршруты» · " + routes.joinToString())
        assertEquals(SwitchText("Подключение · Маршруты", routes.joinToString("\n")), event.displayText())
    }

    @Test fun singleRouteWithFallback() {
        val route = "«Работа» → без интернета (нет серверов)"
        val event = SwitchEvent(0, null, "нет серверов", SwitchKind.CONNECT, "режим «Маршруты» · $route")
        assertEquals(SwitchText("Подключение · Маршруты", route), event.displayText())
    }

    @Test fun ordinaryConnectionKeepsServer() {
        val event = SwitchEvent(0, null, "Берлин", SwitchKind.CONNECT, "режим «Вручную» · выбор пользователя")
        assertEquals(SwitchText("Подключение · Берлин", event.reason), event.displayText())
    }

    @Test fun routeSwitchKeepsBothServers() {
        val event = SwitchEvent(0, "А", "Б", SwitchKind.FASTER, "«Соц» · проверка после быстрого старта")
        assertEquals(SwitchText("А → Б", "проверка после быстрого старта", "Маршрут «Соц»"), event.displayText())
    }

    @Test fun oldRecoveryDoesNotInventFallback() {
        val event = SwitchEvent(0, null, "Б", SwitchKind.CONNECT, "«Соц» · блок 1")
        assertEquals(SwitchText("Нет серверов → Б", "блок 1", "Маршрут «Соц»"), event.displayText())
    }

    @Test fun checkIsNotASwitch() {
        val event = SwitchEvent(0, null, "Проверено 3 · остаёмся на «Б»", SwitchKind.NETWORK, "похоже, проблема в сети")
        assertEquals(SwitchText(event.to, event.reason, "Проверка без переключения"), event.displayText())
    }

    @Test fun explicitRouteNameWinsOverReason() {
        val event = SwitchEvent(0, "А", "Напрямую", SwitchKind.FAIL, "Нет доступных серверов", "Игры, видео")
        assertEquals(SwitchText("А → Напрямую", event.reason, "Маршрут «Игры, видео»"), event.displayText())
    }
}
