package com.mkred.xrayclient.data

import java.security.MessageDigest

enum class Protocol { VLESS, VMESS, TROJAN, SHADOWSOCKS, HYSTERIA }

/** Тип блока в режиме «Приоритет». */
enum class BlockType(val title: String) {
    SUB_KEYWORDS("Серверы подписки по словам"),
    SUBSCRIPTION("Вся подписка"),
    SERVER("Конкретный сервер"),
    ALL_KEYWORDS("По словам во всех подписках"),
    MOST_STABLE("Самые стабильные"),
    MANUAL_SERVERS("Мои серверы"),
}

/**
 * Блок приоритета. Блоки проверяются сверху вниз; берётся первый, где есть
 * рабочий сервер, а внутри блока — сервер с наименьшим пингом.
 * Если ни один блок не подошёл, применяется запасное действие.
 */
data class PriorityBlock(
    val id: String,
    val type: BlockType,
    val subscriptionId: String? = null,
    val keywords: List<String> = emptyList(),
    val serverId: String? = null,
    /** Для «Самые стабильные»: сколько лучших серверов брать. */
    val topN: Int = 5,
    /** Условие: использовать блок, только если пинг сервера ниже порога. */
    val maxPingMs: Int? = null,
    /** Условие: использовать блок только в мобильной сети. */
    val mobileOnly: Boolean = false,
)

/** Как оценивать серверы во всём приложении. */
enum class Metric { LATENCY, QUALITY }

/** Раздельное туннелирование. */
enum class SplitMode {
    /** Через VPN идут все приложения. */
    ALL,

    /** Через VPN идут только выбранные. */
    ONLY_SELECTED,

    /** Через VPN идут все, кроме выбранных. */
    BYPASS_SELECTED,
}

/** Как выбирать сервер при подключении и во время работы. */
enum class SelectionMode {
    /** Самый быстрый из рабочих. */
    FASTEST,

    /** Первый рабочий по порядку, который задал пользователь. */
    PRIORITY,

    /** Только выбранный вручную. */
    MANUAL,

    /** Маршруты: у каждой группы приложений свои блоки серверов (Android 10+). */
    ROUTES,
}

/** Что делать, если ни в одном блоке «Приоритета» или маршрута нет рабочего сервера. */
enum class RouteFallback(val title: String) {
    /** Без интернета: ничего не уходит мимо VPN. */
    BLOCK("Без интернета"),

    /** Напрямую, мимо VPN. */
    DIRECT("Напрямую без VPN"),
}

/**
 * Маршрут: группа приложений со своими блоками серверов. Блоки проверяются сверху вниз,
 * как в «Приоритете». Если рабочих нет, действует [fallback].
 * Одно приложение — только в одном маршруте.
 */
data class AppRoute(
    val id: String,
    val name: String,
    /** Цвет полоски, ARGB. */
    val color: Long,
    val apps: List<String> = emptyList(),
    val blocks: List<PriorityBlock> = emptyList(),
    val fallback: RouteFallback = RouteFallback.BLOCK,
)

/**
 * Один сервер. Хранится как исходная ссылка (vless://…), а поля ниже
 * получаются из неё парсером — так формат хранения не ломается
 * при добавлении новых параметров.
 */
data class Profile(
    val name: String,
    val protocol: Protocol,
    val address: String,
    val port: Int,
    /** UUID для VLESS/VMess, пароль для Trojan/Shadowsocks/Hysteria 2. */
    val secret: String,
    /** Шифрование: encryption для VLESS, security для VMess, method для SS. */
    val method: String? = null,
    val flow: String? = null,
    val network: String = "tcp",
    val security: String = "none",
    val sni: String? = null,
    val fingerprint: String? = null,
    val alpn: String? = null,
    val publicKey: String? = null,
    val shortId: String? = null,
    val spiderX: String? = null,
    val path: String? = null,
    val host: String? = null,
    val serviceName: String? = null,
    val mode: String? = null,
    val headerType: String? = null,
    val tcpMaxSeg: Int? = null,
    val xhttpExtra: String? = null,
    /**
     * В ссылке есть allowInsecure=1 / insecure=1. В ядро не передаётся:
     * Xray убрал этот параметр и отказывается запускаться с ним.
     */
    val allowInsecure: Boolean = false,
    /** SHA-256 сертификата сервера (pcs), через запятую — замена allowInsecure. */
    val pinnedCertSha256: String? = null,
    /** Имена, по которым проверять сертификат вместо SNI (vcn), через запятую. */
    val verifyCertByName: String? = null,
    val salamanderPassword: String? = null,
    val link: String,
    val subscriptionId: String? = null,
    /** Нормализованные узлы и маршруты одного профиля Xray, без названия. */
    val jsonProfile: String? = null,
    val jsonNodes: Int = 0,
) {
    /**
     * Стабильный идентификатор: не зависит от названия и порядка в подписке,
     * поэтому приоритеты сохраняются после обновления подписки.
     */
    val id: String by lazy {
        val key = jsonProfile ?: listOf(protocol, address, port, secret, network, security, sni, path, serviceName)
            .joinToString("|")
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
    }

    val transportLabel: String get() = if (protocol == Protocol.HYSTERIA) "QUIC" else network

    val subtitle: String
        get() = if (jsonProfile != null) "JSON / ${protocol.name} / ${transportLabel.uppercase()}" else buildString {
            append(if (protocol == Protocol.HYSTERIA) "Hysteria 2" else protocol.name.lowercase().replaceFirstChar { it.uppercase() })
            if (security == "reality") append(" · Reality")
            else if (security == "tls") append(" · TLS")
            if (network != "tcp") append(" · ").append(transportLabel)
        }
}

data class SubscriptionInfo(
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    /** Unix-время окончания, секунды. 0 — не указано. */
    val expire: Long = 0,
    val title: String = "",
    val announce: String = "",
)

data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val updatedAt: Long = 0,
    val info: SubscriptionInfo? = null,
    val lastError: String? = null,
    /** Разрешён ли тест скорости (выключают для подписок с лимитом трафика). */
    val speedTestAllowed: Boolean = true,
    /** Выключенная подписка обновляется как обычно, но её серверы не используются. */
    val enabled: Boolean = true,
    /** Серверы, в названии которых есть любое из этих слов, не используются. */
    val excludeKeywords: List<String> = emptyList(),
)

data class StoredProfile(
    val link: String,
    val subscriptionId: String?,
    /** Своё название (только для серверов, добавленных вручную). */
    val name: String? = null,
)

data class AppData(
    val subscriptions: List<Subscription> = emptyList(),
    val profiles: List<StoredProfile> = emptyList(),
    val mode: SelectionMode = SelectionMode.FASTEST,
    /** Сервер для ручного режима. */
    val selectedId: String? = null,
    /** Блоки режима «Приоритет» сверху вниз. */
    val blocks: List<PriorityBlock> = emptyList(),
    val priorityFallback: RouteFallback = RouteFallback.BLOCK,
    val testUrl: String = "https://www.gstatic.com/generate_204",
    /** Как часто проверять серверы во время работы, секунды. */
    val checkIntervalSec: Int = 30,
    /** Вручную выключенные серверы (id профилей). Сохраняются при обновлении подписки. */
    val excluded: Set<String> = emptySet(),
    val splitMode: SplitMode = SplitMode.ALL,
    /** Пакеты приложений для раздельного туннелирования. */
    val splitApps: Set<String> = emptySet(),
    /** Маршруты режима «Маршруты» по порядку. */
    val routes: List<AppRoute> = emptyList(),
    /** Приложения без маршрута: null — напрямую, иначе как в маршруте с этим id. */
    val restRouteId: String? = null,
    /** Метрика: задержка или качество (скорость + пинг + стабильность). */
    val metric: Metric = Metric.LATENCY,
    /** Шкалы качества: полный балл за скорость от, Мбит/с. */
    val qSpeedMax: Int = 50,
    /** Полный балл за пинг до, мс. */
    val qPingFull: Int = 50,
    /** Ноль баллов за пинг от, мс. */
    val qPingZero: Int = 500,
    /** Автопроверка скорости текущего сервера. */
    val autoCheck: Boolean = false,
    /** Порог «медленно» для автопроверки, Мбит/с. */
    val slowMbps: Int = 5,
    /** Размер пакета для теста скорости, МБ: 1, 5, 10 или 25. */
    val speedTestMb: Int = 5,
    /** Плановая проверка скорости всех серверов по таймеру. */
    val sweep: Boolean = false,
    /** Интервал плановой проверки, ч: 3, 6, 9 или 12. */
    val sweepHours: Int = 6,
    /** Разрешить плановую проверку на мобильной сети. */
    val sweepMobile: Boolean = false,
    /** Когда последний плановый обход завершился и сколько серверов измерил. */
    val sweepLastAt: Long = 0,
    val sweepLastCount: Int = 0,
    /** Российские сайты — напрямую, мимо VPN. */
    val bypassRu: Boolean = false,
    /** Локальная сеть (частные адреса) — мимо VPN-интерфейса. */
    val bypassLan: Boolean = false,
    /** Скачивать обновления через VPN (текущий сервер). Выключено — напрямую, мимо VPN. */
    val updateViaVpn: Boolean = false,
    val updateRouteId: String? = null,
    /** Блокировать QUIC (UDP 443): приложения переходят на TCP, видео через туннель идёт ровнее. */
    val blockQuic: Boolean = true,
    /** Когда базы ru-geoip/ru-geosite обновлялись из сети (0 — встроенные в APK). */
    val geoUpdatedAt: Long = 0,
    /** Подробность лога ядра Xray: warning, info или debug. */
    val logLevel: String = "info",
)
