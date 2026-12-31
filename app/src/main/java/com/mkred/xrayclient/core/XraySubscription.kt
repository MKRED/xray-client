package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Profile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder
import java.util.Base64

/** Один объект Xray — один профиль. В кэш попадают ссылки проверенных узлов и
 * локальные правила, без входов, DNS, логов и адресов фоновых проверок. */
internal object XraySubscription {
    fun parse(text: String): List<Profile> {
        val root = runCatching {
            val input = JSONTokener(text)
            input.nextValue().takeIf { input.nextClean() == '\u0000' }
        }.getOrNull()
        val configs = when (root) {
            is JSONArray -> root.objects()
            is JSONObject -> sequenceOf(root)
            else -> return emptyList()
        }
        val result = linkedMapOf<String, Profile>()
        val names = mutableMapOf<String, Int>()
        for (config in configs) {
            val nodes = JSONArray()
            val block = JSONArray()
            var first: Profile? = null
            for (out in config.optJSONArray("outbounds").objects()) {
                val tag = out.text("tag")
                if (out.text("protocol") == "blackhole" && tag.isNotEmpty()) block.put(tag)
                for (node in profiles(out)) {
                    if (first == null) first = node
                    nodes.put(JSONObject().put("tag", tag).put("link", node.link))
                }
            }
            val primary = first ?: continue
            val routing = config.optJSONObject("routing")
            val plan = JSONObject().put("nodes", nodes).put("block", block)
                .put("rules", routing?.optJSONArray("rules") ?: JSONArray())
                .put("balancers", routing?.optJSONArray("balancers") ?: JSONArray()).toString()
            val label = config.text("remarks").ifEmpty { primary.name }
            var name = label
            var suffix = names[label] ?: 1
            while (name in names) name = "$label · ${++suffix}"
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(plan.toByteArray())
            val profile = primary.copy(name = name, jsonProfile = plan, jsonNodes = nodes.length(),
                link = "xray-json://$payload#${encode(name)}")
            if (profile.id in result) continue
            names[label] = suffix
            names[name] = 1
            result[profile.id] = profile
        }
        return result.values.toList()
    }

    // Ссылка из кэша или буфера обмена тоже недоверенная. Вложить другой профиль
    // или передать произвольный outbound напрямую ядру через неё нельзя.
    private fun node(item: JSONObject): Profile? {
        val link = item.text("link")
        if (!link.startsWith("vless://") && !link.startsWith("trojan://")) return null
        return LinkParser.parse(link)
    }

    fun restore(link: String, name: String): Profile? {
        val plan = LinkParser.decodeBase64(link.substringAfter("://").substringBefore('#')) ?: return null
        val nodes = JSONObject(plan).getJSONArray("nodes")
        val first = node(nodes.getJSONObject(0)) ?: return null
        for (i in 1 until nodes.length()) node(nodes.getJSONObject(i)) ?: return null
        return first.copy(name = name.ifEmpty { first.name }, link = link, jsonProfile = plan, jsonNodes = nodes.length())
    }

    fun settings(plan: String): JSONObject {
        val data = JSONObject(plan)
        val outbounds = JSONArray()
        for (item in data.getJSONArray("nodes").objects()) {
            outbounds.put(XrayConfig.outbound(requireNotNull(node(item)), item.text("tag")))
        }
        return JSONObject().put("outbounds", outbounds)
            .put("block", data.optJSONArray("block"))
            .put("rules", data.optJSONArray("rules"))
            .put("balancers", data.optJSONArray("balancers"))
    }

    private fun profiles(out: JSONObject): Sequence<Profile> = sequence {
        val protocol = out.text("protocol").lowercase()
        if (protocol != "vless" && protocol != "trojan") return@sequence
        val settings = out.optJSONObject("settings") ?: return@sequence
        val query = streamQuery(out) ?: return@sequence
        val endpoints = settings.optJSONArray(if (protocol == "vless") "vnext" else "servers")
        for (server in endpoints?.objects() ?: sequenceOf(settings)) {
            val address = server.addressAndPort() ?: continue
            val users = if (protocol == "vless") server.optJSONArray("users") else null
            for (user in users?.objects() ?: sequenceOf(server)) {
                val secret = user.text(if (protocol == "vless") "id" else "password")
                if (secret.isEmpty()) continue
                val params = query.toMutableMap()
                if (protocol == "vless") {
                    params["encryption"] = user.text("encryption").ifEmpty { "none" }
                    params["flow"] = user.text("flow")
                }
                val q = params.filterValues { it.isNotEmpty() }.entries.joinToString("&") { (k, v) -> "$k=${encode(v)}" }
                val link = "$protocol://${encode(secret)}@$address?$q"
                val profile = LinkParser.parse(link) ?: continue
                yield(profile)
            }
        }
    }

    private fun JSONObject.addressAndPort(): String? {
        val address = text("address").removeSurrounding("[", "]")
        if (address.isEmpty() || address.any { it.isWhitespace() || it.isISOControl() || it in "/?#@[]\\+" }) return null
        val host = if (':' in address) "[$address]" else address
        val port = optString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return "$host:$port"
    }

    private fun JSONArray?.objects(): Sequence<JSONObject> = sequence {
        if (this@objects != null) for (i in 0 until length()) optJSONObject(i)?.let { yield(it) }
    }

    private fun JSONObject?.text(key: String) = (this?.opt(key) as? String)?.trim().orEmpty()

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun streamQuery(out: JSONObject): Map<String, String>? {
        val stream = out.optJSONObject("streamSettings")
        val socket = stream?.optJSONObject("sockopt")
        if (out.has("proxySettings") || socket.text("dialerProxy").isNotEmpty()) return null
        val network = when (val type = stream.text("network").lowercase()) {
            "", "tcp", "raw" -> "tcp"
            "splithttp" -> "xhttp"
            "ws", "grpc", "httpupgrade", "xhttp" -> type
            else -> return null
        }
        val security = stream.text("security").lowercase().ifEmpty { "none" }
        val q = linkedMapOf("type" to network, "security" to security)
        socket?.optInt("tcpMaxSeg")?.takeIf { it in 1..65535 }?.let { q["tcpMaxSeg"] = it.toString() }
        when (security) {
            "reality" -> {
                val r = stream?.optJSONObject("realitySettings") ?: return null
                q["sni"] = r.text("serverName")
                q["fp"] = r.text("fingerprint")
                q["pbk"] = r.text("password").ifEmpty { r.text("publicKey") }.ifEmpty { return null }
                q["sid"] = r.text("shortId")
                q["spx"] = r.text("spiderX")
            }
            "tls" -> {
                val tls = stream?.optJSONObject("tlsSettings")
                q["sni"] = tls.text("serverName")
                q["fp"] = tls.text("fingerprint")
                q["alpn"] = tls?.optJSONArray("alpn")?.strings() ?: tls.text("alpn")
                q["pcs"] = tls.text("pinnedPeerCertSha256")
                q["vcn"] = tls.text("verifyPeerCertByName")
            }
            "none" -> Unit
            else -> return null
        }
        when (network) {
            "tcp" -> {
                val tcp = stream?.optJSONObject("rawSettings") ?: stream?.optJSONObject("tcpSettings")
                val header = tcp?.optJSONObject("header")
                if (header.text("type") == "http") {
                    val request = header?.optJSONObject("request")
                    val headers = request?.optJSONObject("headers")
                    q["headerType"] = "http"
                    q["path"] = request?.optJSONArray("path")?.optString(0) ?: request.text("path")
                    q["host"] = headers?.optJSONArray("Host")?.strings() ?: headers.text("Host")
                }
            }
            "grpc" -> {
                val grpc = stream?.optJSONObject("grpcSettings")
                q["serviceName"] = grpc.text("serviceName")
                if (grpc?.optBoolean("multiMode") == true) q["mode"] = "multi"
            }
            else -> {
                val transport = stream?.optJSONObject("${network}Settings")
                    ?: if (network == "xhttp") stream?.optJSONObject("splithttpSettings") else null
                val headers = transport?.optJSONObject("headers")
                q["host"] = transport.text("host").ifEmpty { headers.text("Host") }.ifEmpty { headers.text("host") }
                q["path"] = transport.text("path")
                if (network == "xhttp" && transport != null) {
                    q["mode"] = transport.text("mode")
                    xhttpExtra(transport.optJSONObject("extra") ?: transport)?.let { q["extra"] = it }
                }
            }
        }
        return q
    }

    private fun JSONArray.strings() = (0 until length()).mapNotNull { opt(it) as? String }.joinToString(",")

    // XHTTP: только параметры транспорта. Не переносим вложенные подключения (downloadSettings).
    private val extraKeys = setOf(
        "xPaddingBytes", "xPaddingObfsMode", "xPaddingKey", "xPaddingHeader", "xPaddingPlacement",
        "xPaddingMethod", "uplinkHTTPMethod", "uplinkDataPlacement", "uplinkDataKey", "uplinkChunkSize",
        "noGRPCHeader", "noSSEHeader", "scMaxEachPostBytes", "scMinPostsIntervalMs", "scMaxBufferedPosts",
        "scStreamUpServerSecs", "sessionIDPlacement", "sessionIDKey", "seqPlacement", "seqKey",
    )

    fun xhttpExtra(source: JSONObject): String? {
        val extra = JSONObject()
        for (k in extraKeys) {
            val v = source.opt(k)
            if (v is String || v is Number || v is Boolean) extra.put(k, v)
        }
        for (k in listOf("headers", "xmux")) {
            val values = source.optJSONObject(k) ?: continue
            val filtered = JSONObject()
            for (key in values.keys().asSequence().sorted()) {
                val v = values.opt(key)
                if (k == "headers" && (key.equals("host", true) || v !is String)) continue
                if (v is String || v is Number) filtered.put(key, v)
            }
            if (filtered.length() > 0) extra.put(k, filtered)
        }
        return if (extra.length() == 0) null else extra.toString()
    }
}
