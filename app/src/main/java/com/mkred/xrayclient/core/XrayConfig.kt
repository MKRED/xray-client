package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Protocol
import com.mkred.xrayclient.data.SplitMode
import org.json.JSONArray
import org.json.JSONObject

/** Сборка JSON-конфига Xray из профиля. */
object XrayConfig {

    const val MTU = 1500

    /** Тег балансировщика: все правила «через VPN» ведут на него, сервер — его цель. */
    const val BALANCER = "proxy"
    private const val SERVER_PREFIX = "s-"
    private const val ROUTE_PREFIX = "r-"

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
     * «Приложения через VPN» правилами ядра (Android 10+): в туннеле все приложения, а куда
     * пойдёт соединение — на сервер или напрямую — ядро решает по uid. Так список приложений
     * меняется на ходу, без нового VPN-интерфейса и без обрыва соединений.
     */
    class Apps(val mode: SplitMode, val uids: List<Int>)

    /** DNS-серверы VPN-интерфейса: их запросы идут через VPN, чьи бы они ни были. */
    val DNS = listOf("1.1.1.1", "8.8.8.8")

    /**
     * Тег исходящего сервера. Зависит от всех параметров подключения, поэтому
     * изменившийся в подписке сервер получает новый исходящий, а не старый с тем же id.
     */
    fun serverTag(p: Profile): String {
        val raw = outbound(p, "").toString()
        val d = java.security.MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
        return SERVER_PREFIX + d.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Исходящий сервера с его тегом — для добавления в работающее ядро. */
    fun serverOutbound(p: Profile): String = outbound(p, serverTag(p)).toString()

    /**
     * Полный конфиг для работы VPN: TUN-вход → балансировщик → один из серверов.
     * В ядро загружаются сразу все серверы, переключение — смена цели балансировщика,
     * без перезапуска ядра и без обрыва открытых соединений.
     */
    /**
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
        apps: Apps? = null,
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
            put("sniffing", sniffing().apply { if (routes != null || apps != null) put("routeOnly", true) })
        }).apply {
            if (localPort != null) put(JSONObject().apply {
                put("tag", "app-local")
                put("listen", "127.0.0.1")
                put("port", localPort)
                put("protocol", "http")
                put("settings", Net.inboundSettings().put("userLevel", 8))
            })
        })
        put("outbounds", JSONArray().apply {
            servers.distinctBy { serverTag(it) }.forEach { put(outbound(it, serverTag(it))) }
            put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
            // Маршруты: TCP идёт к балансировщику через петлю, где домен снова распознаётся —
            // уже с заменой адреса. Так сервер получает имя сайта и сам выбирает IPv4 или IPv6,
            // как в остальных режимах, а не IPv6-адрес, который может быть ему недоступен.
            loopOutbounds(routes, apps).forEach { put(it) }
        })
        put("routing", routing(bypassRu, blockQuic, routes, apps))
        // Счётчики трафика по исходящим — для статистики
        put("stats", JSONObject())
        put("policy", JSONObject().apply {
            put("levels", JSONObject().put("8", JSONObject().apply {
                put("handshake", 4); put("connIdle", CONN_IDLE_SEC); put("uplinkOnly", 1); put("downlinkOnly", 1)
            }))
            put("system", JSONObject().apply {
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            })
        })
    }.toString()

    /**
     * Сколько ядро держит соединение без трафика, с. Как в Windows-клиенте: тихий SSH и
     * другие долгие соединения не должны закрываться через 5 минут простоя.
     */
    const val CONN_IDLE_SEC = 7200

    /** Исходящие-петли балансировщиков (TCP возвращается в ядро, где домен снова распознаётся). */
    fun loopOutbounds(routes: Routes?, apps: Apps?): List<JSONObject> = loopBalancers(routes, apps).map { b ->
        JSONObject().apply {
            put("tag", LOOP_PREFIX + b)
            put("protocol", "loopback")
            put("settings", JSONObject().apply {
                put("inboundTag", VIA_PREFIX + b)
                put("sniffing", sniffing().apply { put("destOverride", JSONArray(listOf("http", "tls"))) })
            })
        }
    }

    /**
     * Раздел routing: балансировщики и правила. Тот же раздел отдаётся работающему ядру при
     * смене настроек — правила меняются на ходу, открытые соединения остаются как были.
     */
    fun routing(bypassRu: Boolean, blockQuic: Boolean, routes: Routes?, apps: Apps?): JSONObject = JSONObject().apply {
        val byUid = routes != null || apps != null
        // Для правил по IP домен нужно разрешить; без обхода РФ это не требуется
        put("domainStrategy", if (bypassRu) "IPIfNonMatch" else "AsIs")
        put("balancers", JSONArray().apply {
            (listOf(BALANCER) + routeBalancers(routes, apps)).distinct().forEach { tag ->
                put(JSONObject().apply {
                    put("tag", tag)
                    put("selector", JSONArray(listOf(SERVER_PREFIX)))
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
            // Вторая половина петли: вернувшееся соединение — на свой балансировщик
            loopBalancers(routes, apps).forEach { b ->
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
            if (!byUid) {
                if (bypassRu) ruRules().forEach { put(it) }
                put(lanRule())
                // Всё остальное — на выбранный сервер. Без этого правила ушло бы
                // в первый исходящий списка, а не в текущий сервер.
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("balancerTag", BALANCER)
                })
                return@apply
            }
            // Локальная сеть — до правил по приложениям: напрямую для всех и без поиска приложения
            put(lanRule())
            // DNS интерфейса — через VPN: запросы идут от системы, приложение по ним не определить
            viaLoop(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray(DNS))
                put("port", "53")
                put("balancerTag", BALANCER)
            }).forEach { put(it) }
            if (routes != null) routeRules(routes, bypassRu).forEach { put(it) }
            else appRules(apps!!, bypassRu).forEach { put(it) }
        })
    }

    /** Маршруты: сначала все правила маршрутов (с условием по приложению), потом «Остальные». */
    private fun routeRules(routes: Routes, bypassRu: Boolean): List<JSONObject> = buildList {
        // Иначе общее правило обхода РФ перехватило бы трафик приложений маршрутов
        routes.uids.filterValues { it.isNotEmpty() }.forEach { (id, uids) ->
            val process = JSONArray(uids.map(Int::toString))
            if (bypassRu) ruRules(routeTag(id)).flatMap(::viaLoop).forEach { add(it.put("process", process)) }
            addAll(viaLoop(JSONObject().apply {
                put("type", "field")
                put("process", process)
                put("balancerTag", routeTag(id))
            }))
        }
        if (bypassRu) addAll(ruRules(REST).flatMap(::viaLoop))
        // Всё остальное — как «Остальные»
        addAll(viaLoop(JSONObject().apply {
            put("type", "field")
            put("balancerTag", REST)
        }))
    }

    /** «Приложения через VPN» по uid: выбранные — на сервер или напрямую, остальные — наоборот. */
    private fun appRules(apps: Apps, bypassRu: Boolean): List<JSONObject> = buildList {
        val process = JSONArray(apps.uids.map(Int::toString))
        fun all() = JSONObject().apply {
            put("type", "field")
            put("network", "tcp,udp")
        }
        fun ru() = if (bypassRu) ruRules().flatMap(::viaLoop) else emptyList()
        when {
            // Пустой список «только выбранные» — как раньше: через VPN идут все
            apps.mode == SplitMode.ALL || apps.uids.isEmpty() -> {
                addAll(ru())
                addAll(viaLoop(all().put("balancerTag", BALANCER)))
            }
            apps.mode == SplitMode.ONLY_SELECTED -> {
                ru().forEach { add(it.put("process", process)) }
                addAll(viaLoop(all().put("process", process).put("balancerTag", BALANCER)))
                add(all().put("outboundTag", "direct"))
            }
            else -> {
                add(all().put("process", process).put("outboundTag", "direct"))
                addAll(ru())
                addAll(viaLoop(all().put("balancerTag", BALANCER)))
            }
        }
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

    /**
     * Балансировщики сверх [BALANCER]: при правилах по uid «остальные» есть всегда (так режим
     * меняется на ходу), плюс по одному на маршрут.
     */
    private fun routeBalancers(routes: Routes?, apps: Apps?): List<String> =
        if (routes == null && apps == null) emptyList() else listOf(REST) + routes?.uids?.keys.orEmpty().map(::routeTag)

    /**
     * Балансировщики с петлёй. При правилах по uid вход TUN оставляет адресом IP (routeOnly),
     * а петля возвращает серверу имя сайта — так он сам выбирает IPv4 или IPv6.
     */
    private fun loopBalancers(routes: Routes?, apps: Apps?): List<String> =
        if (routes == null && apps == null) emptyList() else listOf(BALANCER) + routeBalancers(routes, apps)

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
        put("protocol", p.protocol.name.lowercase())
        put("settings", JSONObject().apply {
            put("address", p.address)
            put("port", p.port)
            put("level", 8)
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
