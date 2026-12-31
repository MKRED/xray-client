package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Protocol
import org.json.JSONArray
import org.json.JSONObject

/** Сборка JSON-конфига Xray из профиля. */
object XrayConfig {

    const val MTU = 1500

    /** Тег балансировщика: все правила «через VPN» ведут на него, сервер — его цель. */
    const val BALANCER = "proxy"
    private const val SERVER_PREFIX = "s-"
    private const val ROUTE_PREFIX = "r-"

    fun mainTag(profile: Profile?, fallback: RouteFallback): String =
        profile?.let(::serverTag) ?: if (fallback == RouteFallback.DIRECT) "direct" else "block"

    /** Одинаковые цели до открытия TUN в ядре и при последующих переключениях. */
    fun routeTags(data: AppData, selected: Map<String, Profile?>): Map<String, String> = buildMap {
        for (route in data.routes) {
            put(routeTag(route.id), mainTag(selected[route.id], route.fallback))
        }
        for ((alias, id) in routeAliases(data, selected)) {
            put(alias, id?.let { getValue(routeTag(it)) } ?: "direct")
        }
    }

    /** Эти входы используют сервер маршрута, поэтому их сеансы нужно
     * учитывать в том же переключении, даже если у соседей такой же сервер. */
    fun routeAliases(data: AppData, selected: Map<String, Profile?>): Map<String, String?> {
        val rest = data.routes.firstOrNull { it.id == data.restRouteId }
        val other = rest ?: data.routes.firstOrNull { it.apps.isNotEmpty() }
        val main = rest?.takeIf { selected[it.id] != null } ?: data.routes.firstOrNull { selected[it.id] != null }
        return mapOf(REST to other?.id, BALANCER to main?.id)
    }

    /** Тег балансировщика маршрута: его цель — сервер маршрута, «block» или «direct». */
    fun routeTag(routeId: String) = ROUTE_PREFIX + routeId

    /**
     * Балансировщик «остальных» в режиме маршрутов: всё, что не попало ни в один маршрут.
     * Цель — как у маршрута «Остальных» или «direct». [BALANCER] там обслуживает только
     * запросы самого приложения (обновления, подписки).
     */
    const val REST = "rest"

    /** Правила режима «Маршруты»: [uids] — приложения каждого маршрута по порядку (id маршрута → uid). */
    class Routes(val uids: Map<String, List<Int>>)

    /**
     * Тег исходящего сервера. Зависит от всех параметров подключения, поэтому
     * изменившийся в подписке сервер получает новый исходящий, а не старый с тем же id.
     */
    fun serverTag(p: Profile): String {
        val raw = p.jsonProfile ?: outbound(p, "").toString()
        val d = java.security.MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
        return SERVER_PREFIX + d.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Исходящий сервера с его тегом — для добавления в работающее ядро. */
    fun serverOutbound(p: Profile): String = outbound(p, serverTag(p)).toString()

    /**
     * Полный конфиг для работы VPN: TUN-вход → балансировщик → один из серверов.
     * При смене цели балансировщика закрываются только соединения его прежней цели.
     *
     * @param localPort порт локального HTTP-прокси для запросов самого приложения
     *                  (обновления, подписки): приложение исключено из туннеля.
     */
    fun forVpn(
        servers: List<Profile>,
        logLevel: String = "info",
        localPort: Int? = null,
        bypassRu: Boolean = false,
        blockQuic: Boolean = false,
        routes: Routes? = null,
        targets: Map<String, String>,
        routePorts: Map<String, Int> = emptyMap(),
    ): String = JSONObject().apply {
        put("log", JSONObject().apply {
            // «Обычный» уровень приложения: от ядра только предупреждения и ошибки.
            // На info ядро пишет строку на каждое соединение (с адресом сайта) — лишние записи и расход батареи.
            put("loglevel", if (logLevel == "debug") "debug" else "warning")
            // Журнал посещённых адресов — только в подробном режиме
            if (logLevel != "debug") put("access", "none")
            put("dnsLog", logLevel == "debug")
        })
        put("inbounds", JSONArray().put(JSONObject().apply {
            put("tag", "tun")
            put("protocol", "tun")
            put("settings", JSONObject().apply {
                put("name", "xray0")
                put("mtu", MTU)
                put("userLevel", 8)
            })
            // В маршрутах приложение ищется по адресу соединения, поэтому адрес назначения
            // остаётся IP, а распознанный домен используется только для правил
            put("sniffing", sniffing().apply { if (routes != null) put("routeOnly", true) })
        }).apply {
            fun proxy(tag: String, port: Int) = put(JSONObject().apply {
                put("tag", tag)
                put("listen", "127.0.0.1")
                put("port", port)
                put("protocol", "http")
                put("settings", Net.inboundSettings().put("userLevel", 8))
            })
            if (localPort != null) proxy("app-local", localPort)
            // HTTP CONNECT сразу попадает в правило второй половины петли маршрута.
            routePorts.forEach { (id, port) ->
                require(routes != null && id in routes.uids)
                proxy(VIA_PREFIX + routeTag(id), port)
            }
        })
        put("outbounds", JSONArray().apply {
            // При ошибке маршрутизации Xray использует первый выход. Не допускаем чужой сервер.
            put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
            servers.distinctBy { serverTag(it) }.forEach { put(outbound(it, serverTag(it))) }
            put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            // Маршруты: TCP идёт к балансировщику через петлю, где домен снова распознаётся —
            // уже с заменой адреса. Так сервер получает имя сайта и сам выбирает IPv4 или IPv6,
            // как в остальных режимах, а не IPv6-адрес, который может быть ему недоступен.
            routeBalancers(routes).forEach { b ->
                put(JSONObject().apply {
                    put("tag", LOOP_PREFIX + b)
                    put("protocol", "loopback")
                    put("settings", JSONObject().apply {
                        put("inboundTag", VIA_PREFIX + b)
                        put("sniffing", sniffing().apply { put("destOverride", JSONArray(listOf("http", "tls"))) })
                    })
                })
            }
        })
        put("routing", routing(bypassRu, blockQuic, routes, targets))
        // Счётчики трафика по исходящим — для статистики
        put("stats", JSONObject())
        put("policy", JSONObject().apply {
            put("levels", JSONObject().put("8", JSONObject().apply {
                put("handshake", 4); put("connIdle", 300); put("uplinkOnly", 1); put("downlinkOnly", 1)
            }))
            put("system", JSONObject().apply {
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            })
        })
    }.toString()

    /**
     * Раздел routing: балансировщики и правила. Тот же раздел отдаётся работающему ядру,
     * когда меняются QUIC или обход РФ: правила заменяются на ходу, без перезапуска.
     */
    fun routing(bypassRu: Boolean, blockQuic: Boolean, routes: Routes?, targets: Map<String, String>): JSONObject = JSONObject().apply {
        // Для правил по IP домен нужно разрешить; без обхода РФ это не требуется
        put("domainStrategy", if (bypassRu) "IPIfNonMatch" else "AsIs")
        put("balancers", JSONArray().apply {
            (listOf(BALANCER) + routeBalancers(routes)).forEach { tag ->
                put(JSONObject().apply {
                    put("tag", tag)
                    put("selector", JSONArray(listOf(targets.getValue(tag))))
                })
            }
        })
        put("rules", JSONArray().apply {
            // Запросы самого приложения (обновления, подписки) — всегда через туннель
            put(JSONObject().apply {
                put("type", "field")
                put("inboundTag", JSONArray(listOf("app-local")))
                put("balancerTag", BALANCER)
            })
            // Вторая половина петли маршрутов: вернувшееся соединение — на балансировщик
            routeBalancers(routes).forEach { b ->
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray(listOf(VIA_PREFIX + b)))
                    put("balancerTag", b)
                })
            }
            // QUIC (UDP 443) внутри VLESS поверх TCP работает плохо: два контроля перегрузки
            // мешают друг другу. Блокируем — YouTube и браузеры сами переходят на TCP.
            // Стоит до правил обхода РФ, иначе заблокированные в РФ сайты ушли бы в туннель раньше.
            if (blockQuic) put(JSONObject().apply {
                put("type", "field")
                put("inboundTag", JSONArray(listOf("tun")))
                put("network", "udp")
                put("port", "443")
                put("outboundTag", "block")
            })
            if (routes == null) {
                if (bypassRu) ruRules().forEach { put(it) }
                put(lanRule())
            } else {
                // Локальная сеть — до правил маршрутов: напрямую для всех и без поиска приложения
                put(lanRule())
                // Сначала все правила маршрутов (с условием по приложению), потом общие:
                // иначе общее правило обхода РФ перехватило бы трафик приложений маршрутов
                routes.uids.filterValues { it.isNotEmpty() }.forEach { (id, uids) ->
                    val process = JSONArray(uids.map(Int::toString))
                    if (bypassRu) ruRules(routeTag(id)).flatMap(::viaLoop).forEach { put(it.put("process", process)) }
                    viaLoop(JSONObject().apply {
                        put("type", "field")
                        put("process", process)
                        put("balancerTag", routeTag(id))
                    }).forEach { put(it) }
                }
                if (bypassRu) ruRules(REST).flatMap(::viaLoop).forEach { put(it) }
                // Всё остальное — как «Остальные»
                viaLoop(JSONObject().apply {
                    put("type", "field")
                    put("balancerTag", REST)
                }).forEach { put(it) }
            }
            // Всё остальное — на выбранный сервер. Без этого правила ушло бы
            // в первый исходящий списка, а не в текущий сервер.
            if (routes == null) put(JSONObject().apply {
                put("type", "field")
                put("network", "tcp,udp")
                put("balancerTag", BALANCER)
            })
        })
    }

    /**
     * Российские сайты напрямую. Порядок важен: сначала заблокированные в РФ
     * домены отправляем в туннель, потом российские домены и IP — напрямую.
     */
    private fun ruRules(balancer: String = BALANCER): List<JSONObject> {
        fun site(c: String) = "ext:${GeoRules.SITE_FILE}:$c"
        fun rule(key: String, values: List<String>, out: String) = JSONObject().apply {
            put("type", "field")
            put(key, JSONArray(values))
            if (out == balancer) put("balancerTag", out) else put("outboundTag", out)
        }
        return listOf(
            rule("domain", listOf(site("ru-blocked")), balancer),
            rule("domain", listOf(site("category-ru"), site("tld-ru"), site("ru-available-only-inside")), "direct"),
            rule("ip", listOf("ext:${GeoRules.IP_FILE}:ru"), "direct"),
        )
    }

    private const val LOOP_PREFIX = "lo-"
    private const val VIA_PREFIX = "via-"

    /** Балансировщики маршрутов: «остальные» и по одному на маршрут. */
    private fun routeBalancers(routes: Routes?): List<String> =
        if (routes == null) emptyList() else listOf(REST) + routes.uids.keys.map(::routeTag)

    /**
     * Правило на балансировщик маршрута → два: TCP через петлю (там домен подставляется
     * вместо IP), UDP прямо на балансировщик. Правила без балансировщика (напрямую) — как есть.
     */
    private fun viaLoop(rule: JSONObject): List<JSONObject> {
        val b = rule.optString("balancerTag").ifEmpty { return listOf(rule) }
        val tcp = JSONObject(rule.toString()).apply {
            remove("balancerTag")
            put("network", "tcp")
            put("outboundTag", LOOP_PREFIX + b)
        }
        val udp = JSONObject(rule.toString()).put("network", "udp")
        return listOf(tcp, udp)
    }

    /** Локальная сеть — напрямую. */
    private fun lanRule() = JSONObject().apply {
        put("type", "field")
        put("ip", JSONArray(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7", "fe80::/10")))
        put("outboundTag", "direct")
    }

    /** Конфиг для теста скорости: локальный HTTP-вход → сервер. */
    fun forSpeedTest(p: Profile, port: Int): String = JSONObject().apply {
        put("log", JSONObject().put("loglevel", "none"))
        put("inbounds", JSONArray().put(JSONObject().apply {
            put("tag", "speed-in")
            put("listen", "127.0.0.1")
            put("port", port)
            put("protocol", "http")
            put("settings", Net.inboundSettings())
        }))
        put("outbounds", JSONArray().put(outbound(p)))
    }.toString()

    /** Минимальный конфиг для проверки задержки: только исходящий прокси. */
    fun forTest(p: Profile): String = JSONObject().apply {
        put("log", JSONObject().put("loglevel", "none"))
        put("outbounds", JSONArray().put(outbound(p)))
    }.toString()

    private fun sniffing() = JSONObject().apply {
        put("enabled", true)
        put("destOverride", JSONArray(listOf("http", "tls", "quic")))
    }

    fun outbound(p: Profile, tag: String = "proxy"): JSONObject = JSONObject().apply {
        put("tag", tag)
        if (p.jsonProfile != null) {
            put("protocol", "crossway-profile")
            put("settings", XraySubscription.settings(p.jsonProfile))
            return@apply
        }
        put("protocol", p.protocol.name.lowercase())
        put("settings", JSONObject().apply {
            put("address", p.address)
            put("port", p.port)
            if (p.protocol != Protocol.HYSTERIA) put("level", 8)
            when (p.protocol) {
                Protocol.VLESS -> {
                    put("id", p.secret)
                    put("encryption", p.method ?: "none")
                    p.flow?.let { put("flow", it) }
                }
                Protocol.VMESS -> {
                    put("id", p.secret)
                    put("security", p.method ?: "auto")
                }
                Protocol.HYSTERIA -> put("version", 2)
                Protocol.TROJAN -> put("password", p.secret)
                Protocol.SHADOWSOCKS -> {
                    put("password", p.secret)
                    put("method", p.method)
                }
            }
        })
        if (p.protocol != Protocol.SHADOWSOCKS) put("streamSettings", stream(p))
    }

    private fun stream(p: Profile) = JSONObject().apply {
        val network = when (p.network) {
            "h2", "http" -> "xhttp"
            else -> p.network
        }
        put("network", network)
        put("security", p.security)
        p.tcpMaxSeg?.let { put("sockopt", JSONObject().put("tcpMaxSeg", it)) }

        when (p.security) {
            "tls" -> put("tlsSettings", JSONObject().apply {
                put("serverName", p.sni ?: p.host ?: p.address)
                p.fingerprint?.let { put("fingerprint", it) }
                p.alpn?.let { put("alpn", JSONArray(it.split(','))) }
                // allowInsecure сюда не кладём: текущее ядро с ним не запускается.
                // Для самоподписанных сертификатов в ссылке должен быть pcs или vcn.
                p.pinnedCertSha256?.let { put("pinnedPeerCertSha256", it) }
                p.verifyCertByName?.let { put("verifyPeerCertByName", it) }
            })
            "reality" -> put("realitySettings", JSONObject().apply {
                put("serverName", p.sni ?: "")
                put("fingerprint", p.fingerprint ?: "chrome")
                put("publicKey", p.publicKey ?: "")
                p.shortId?.let { put("shortId", it) }
                p.spiderX?.let { put("spiderX", it) }
            })
        }

        when (network) {
            "hysteria" -> {
                put("hysteriaSettings", JSONObject().put("version", 2).put("auth", p.secret))
                p.salamanderPassword?.let { password ->
                    val mask = JSONObject().put("type", "salamander")
                        .put("settings", JSONObject().put("password", password))
                    put("finalmask", JSONObject().put("udp", JSONArray().put(mask)))
                }
            }
            "ws" -> put("wsSettings", JSONObject().apply {
                put("path", p.path ?: "/")
                p.host?.let { put("host", it) }
            })
            "grpc" -> put("grpcSettings", JSONObject().apply {
                put("serviceName", p.serviceName ?: p.path ?: "")
                put("multiMode", p.mode == "multi")
            })
            "httpupgrade" -> put("httpupgradeSettings", JSONObject().apply {
                put("path", p.path ?: "/")
                p.host?.let { put("host", it) }
            })
            "xhttp" -> put("xhttpSettings", JSONObject().apply {
                put("path", p.path ?: "/")
                p.host?.let { put("host", it) }
                put("mode", p.mode ?: "auto")
                p.xhttpExtra?.let { put("extra", JSONObject(it)) }
            })
            "tcp", "raw" -> if (p.headerType == "http") {
                put("rawSettings", JSONObject().put("header", JSONObject().apply {
                    put("type", "http")
                    put("request", JSONObject().apply {
                        put("path", JSONArray(listOf(p.path ?: "/")))
                        p.host?.let { put("headers", JSONObject().put("Host", JSONArray(it.split(',')))) }
                    })
                }))
            }
        }
    }
}
