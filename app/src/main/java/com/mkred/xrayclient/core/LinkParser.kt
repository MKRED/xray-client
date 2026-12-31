package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Protocol
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64

/**
 * Разбор ссылок vless://, vmess://, trojan://, ss://, hy2://, hysteria2:// и содержимого подписок.
 */
object LinkParser {

    /** Построчные ссылки или конфигурации Xray, в том числе в оболочке Base64. */
    fun parseMany(text: String): List<Profile> {
        fun String.clean() = trim().removePrefix("\uFEFF").trimStart()
        fun String.looksLikeJson() = startsWith("{") || startsWith("[")
        val body = text.clean()
        val plain = if (body.contains("://") || body.looksLikeJson()) body else decodeBase64(body)?.clean() ?: body
        if (plain.looksLikeJson()) return XraySubscription.parse(plain)
        return plain.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parse(it) }
            .toList()
    }

    fun parse(link: String): Profile? = runCatching {
        when (link.substringBefore("://").lowercase()) {
            "xray-json" -> XraySubscription.restore(link, urlDecode(link.substringAfter('#', "")))
            "vless" -> parseStandard(link, Protocol.VLESS)
            "trojan" -> parseStandard(link, Protocol.TROJAN)
            "vmess" -> parseVmess(link)
            "hy2", "hysteria2" -> parseHysteria(link)
            "ss" -> parseShadowsocks(link)
            else -> null
        }
    }.getOrNull()

    private fun parseHysteria(link: String): Profile? {
        val uri = java.net.URI(link.substringBefore('#'))
        if (uri.rawPath !in listOf("", "/") || uri.rawAuthority.endsWith(':')) return null
        val host = uri.host?.removeSurrounding("[", "]") ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        if (port !in 1..65535) return null
        val q = parseQuery(uri.rawQuery.orEmpty())
        val pin = (q["pinSHA256"] ?: q["pcs"])?.replace(":", "")?.lowercase()
        if (pin != null && !pin.matches(Regex("[0-9a-f]{64}"))) return null
        val password = when (q["obfs"]?.lowercase()) {
            null -> null
            "salamander" -> q["obfs-password"] ?: return null
            else -> return null
        }
        val insecure = q["insecure"] ?: q["allowInsecure"]
        return Profile(
            name = urlDecode(link.substringAfter('#', "")).ifEmpty { host },
            protocol = Protocol.HYSTERIA,
            address = host,
            port = port,
            secret = uri.userInfo.orEmpty(),
            network = "hysteria",
            security = "tls",
            sni = q["sni"],
            alpn = "h3",
            allowInsecure = insecure == "1" || insecure.equals("true", ignoreCase = true),
            pinnedCertSha256 = pin,
            salamanderPassword = password,
            link = link,
        )
    }

    private fun parseQuery(query: String) = query.split('&').filter { '=' in it }.associate {
        it.substringBefore('=') to urlDecode(it.substringAfter('='))
    }.filterValues { it.isNotEmpty() }

    // ---- vless://, hy2://, hysteria2:// и trojan:// : scheme://secret@host:port?query#name ----

    private fun parseStandard(link: String, protocol: Protocol): Profile? {
        val u = SimpleUri.parse(link) ?: return null
        val q = u.query
        val security = q["security"] ?: if (protocol == Protocol.TROJAN) "tls" else "none"
        return Profile(
            name = u.fragment.ifEmpty { "${u.host}:${u.port}" },
            protocol = protocol,
            address = u.host,
            port = u.port,
            secret = u.userInfo,
            method = if (protocol == Protocol.VLESS) q["encryption"] ?: "none" else null,
            flow = q["flow"],
            network = q["type"] ?: "tcp",
            security = security,
            sni = q["sni"] ?: q["peer"],
            fingerprint = q["fp"],
            alpn = q["alpn"],
            publicKey = q["pbk"],
            shortId = q["sid"],
            spiderX = q["spx"],
            path = q["path"],
            host = q["host"],
            serviceName = q["serviceName"],
            mode = q["mode"],
            tcpMaxSeg = q["tcpMaxSeg"]?.toIntOrNull()?.takeIf { it in 1..65535 },
            xhttpExtra = q["extra"]?.takeIf { q["type"] == "xhttp" }
                ?.let { runCatching { XraySubscription.xhttpExtra(JSONObject(it)) }.getOrNull() },
            headerType = q["headerType"],
            allowInsecure = q["allowInsecure"] == "1" || q["insecure"] == "1",
            pinnedCertSha256 = q["pcs"],
            verifyCertByName = q["vcn"],
            link = link,
        )
    }

    // ---- vmess:// + base64(JSON) ----

    private fun parseVmess(link: String): Profile? {
        val json = decodeBase64(link.substringAfter("://")) ?: return null
        val o = JSONObject(json)
        val tls = o.optString("tls")
        return Profile(
            name = o.optString("ps").ifEmpty { o.optString("add") },
            protocol = Protocol.VMESS,
            address = o.getString("add"),
            port = o.optString("port").toInt(),
            secret = o.getString("id"),
            method = o.optString("scy").ifEmpty { "auto" },
            network = o.optString("net").ifEmpty { "tcp" },
            security = if (tls.isEmpty()) "none" else tls,
            sni = o.optString("sni").ifEmpty { null },
            fingerprint = o.optString("fp").ifEmpty { null },
            alpn = o.optString("alpn").ifEmpty { null },
            path = o.optString("path").ifEmpty { null },
            host = o.optString("host").ifEmpty { null },
            serviceName = o.optString("path").ifEmpty { null }.takeIf { o.optString("net") == "grpc" },
            headerType = o.optString("type").ifEmpty { null },
            pinnedCertSha256 = o.optString("pcs").ifEmpty { null },
            verifyCertByName = o.optString("vcn").ifEmpty { null },
            link = link,
        )
    }

    // ---- ss:// : SIP002 (ss://base64(method:pass)@host:port#name) или старый формат ----

    private fun parseShadowsocks(link: String): Profile? {
        val rest = link.substringAfter("://")
        val fragment = rest.substringAfter('#', "").let(::urlDecode)
        val main = rest.substringBefore('#').substringBefore('?')
        val full = if ('@' in main) main else decodeBase64(main) ?: return null
        val userPart = full.substringBeforeLast('@')
        val hostPart = full.substringAfterLast('@')
        val creds = if (':' in userPart) urlDecode(userPart) else decodeBase64(userPart) ?: return null
        val (host, port) = splitHostPort(hostPart) ?: return null
        return Profile(
            name = fragment.ifEmpty { "$host:$port" },
            protocol = Protocol.SHADOWSOCKS,
            address = host,
            port = port,
            secret = creds.substringAfter(':'),
            method = creds.substringBefore(':'),
            link = link,
        )
    }

    // ---- helpers ----

    fun decodeBase64(s: String): String? {
        val clean = s.trim().replace("\n", "").replace("\r", "")
            .replace('-', '+').replace('_', '/')
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return runCatching { String(Base64.getDecoder().decode(padded), Charsets.UTF_8) }.getOrNull()
    }

    private fun urlDecode(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    private fun splitHostPort(s: String): Pair<String, Int>? {
        val host: String
        val port: String
        if (s.startsWith("[")) {
            host = s.substring(1, s.indexOf(']'))
            port = s.substringAfter("]:", "")
        } else {
            host = s.substringBeforeLast(':')
            port = s.substringAfterLast(':', "")
        }
        val p = port.trimEnd('/').toIntOrNull() ?: return null
        return host to p
    }

    /**
     * Свой мини-парсер: java.net.URI падает на пробелах и кириллице
     * в названии сервера, которые часто встречаются в подписках.
     */
    private class SimpleUri(
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val fragment: String,
    ) {
        companion object {
            fun parse(link: String): SimpleUri? {
                val afterScheme = link.substringAfter("://")
                val fragment = afterScheme.substringAfter('#', "").let { LinkParser.urlDecode(it) }
                val noFragment = afterScheme.substringBefore('#')
                val queryStr = noFragment.substringAfter('?', "")
                val authority = noFragment.substringBefore('?').trimEnd('/')
                val userInfo = LinkParser.urlDecode(authority.substringBeforeLast('@'))
                val (host, port) = LinkParser.splitHostPort(authority.substringAfterLast('@')) ?: return null
                val query = parseQuery(queryStr)
                return SimpleUri(userInfo, host, port, query, fragment)
            }
        }
    }
}
