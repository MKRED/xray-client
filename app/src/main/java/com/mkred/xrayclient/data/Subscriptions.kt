package com.mkred.xrayclient.data

import com.mkred.xrayclient.core.LinkParser
import com.mkred.xrayclient.core.Net
import com.mkred.xrayclient.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.URL
import java.util.UUID

object Subscriptions {
    private const val TAG = "Subs"

    // Номер запроса и данные подписки меняем под той же блокировкой, что и AppStore.update.
    // Загрузка и разбор ответа идут без блокировки.
    private data class Request(val sub: Subscription, val number: Long)
    private data class Response(val profiles: List<Profile>, val info: SubscriptionInfo?)
    private var refreshSeq = 0L
    private val refreshing = mutableMapOf<String, Long>()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    private fun startLocked(sub: Subscription): Request {
        val request = Request(sub, ++refreshSeq)
        refreshing[sub.id] = request.number
        _busy.value = true
        return request
    }

    /** Добавить подписку и сразу скачать серверы. Устаревший запрос возвращает null. */
    suspend fun add(url: String, name: String?): Result<Int>? {
        val sub = Subscription(
            id = UUID.randomUUID().toString().take(8),
            name = name?.takeIf { it.isNotBlank() } ?: (runCatching { URL(url).host }.getOrNull() ?: "Подписка"),
            url = url.trim(),
        )
        val request = synchronized(AppStore) {
            AppStore.update { it.copy(subscriptions = it.subscriptions + sub) }
            startLocked(sub)
        }
        return refresh(request)
    }

    /**
     * Изменить название и ссылку подписки. id остаётся прежним, поэтому блоки приоритетов,
     * маршруты и исключения по словам продолжают на неё ссылаться. Если ссылка поменялась,
     * серверы сразу скачиваются по новой; при ошибке старые серверы остаются.
     * Возвращает null, если ссылка не менялась или запрос устарел.
     */
    suspend fun edit(id: String, name: String, url: String): Result<Int>? {
        val newUrl = url.trim()
        val request = synchronized(AppStore) {
            val old = AppStore.data.value.subscriptions.firstOrNull { it.id == id } ?: return null
            val urlChanged = newUrl.isNotEmpty() && newUrl != old.url
            val edited = old.copy(
                name = name.trim().ifEmpty { old.name },
                url = if (urlChanged) newUrl else old.url,
                lastError = if (urlChanged) null else old.lastError,
            )
            AppStore.update { d ->
                d.copy(subscriptions = d.subscriptions.map { if (it.id == id) edited else it })
            }
            if (!urlChanged) return null
            fun host(url: String) = runCatching { URL(url).host }.getOrDefault("?")
            AppLog.i(TAG, "«${old.name}»: ссылка изменена (${host(old.url)} → ${host(newUrl)}), обновляю")
            startLocked(edited)
        }
        return refresh(request)
    }

    fun remove(id: String) = synchronized(AppStore) {
        refreshing.remove(id)
        AppStore.update { d ->
            d.copy(
                subscriptions = d.subscriptions.filter { it.id != id },
                profiles = d.profiles.filter { it.subscriptionId != id },
            )
        }
        _busy.value = refreshing.isNotEmpty()
    }

    suspend fun refreshAll(): List<Result<Int>> =
        AppStore.data.value.subscriptions.mapNotNull { refresh(it.id) }

    /** Число серверов или null, если подписку удалили или запрос устарел. */
    suspend fun refresh(id: String): Result<Int>? {
        val request = synchronized(AppStore) {
            val sub = AppStore.data.value.subscriptions.firstOrNull { it.id == id } ?: return null
            startLocked(sub)
        }
        return refresh(request)
    }

    private suspend fun refresh(request: Request): Result<Int>? {
        val sub = request.sub
        val id = sub.id
        val result = runCatching {
            val (body, info) = download(sub.url)
            val parsed = LinkParser.parseMany(body)
            AppLog.i(TAG, "«${sub.name}»: получено ${body.length} байт, распознано серверов ${parsed.size}")
            check(parsed.isNotEmpty()) { "В подписке нет поддерживаемых серверов" }
            Response(parsed, info)
        }
        return synchronized(AppStore) {
            try {
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                if (refreshing[id] != request.number) return null
                val current = AppStore.data.value.subscriptions.firstOrNull { it.id == id && it.url == sub.url }
                    ?: return null
                applyLocked(current, result)
            } finally {
                // Завершение старого запроса не должно снять отметку нового.
                refreshing.remove(id, request.number)
                _busy.value = refreshing.isNotEmpty()
            }
        }
    }

    private fun applyLocked(sub: Subscription, result: Result<Response>): Result<Int> {
        val updated = result.fold(
            onSuccess = {
                val title = it.info?.title?.takeIf { name ->
                    name.isNotBlank() && sub.name == runCatching { URL(sub.url).host }.getOrNull()
                }
                sub.copy(name = title ?: sub.name, updatedAt = System.currentTimeMillis(), info = it.info, lastError = null)
            },
            onFailure = { e ->
                AppLog.w(TAG, "«${sub.name}» не обновилась: ${e.message}", e)
                sub.copy(lastError = e.message ?: e.javaClass.simpleName)
            },
        )
        AppStore.update { d ->
            val profiles = result.getOrNull()?.profiles
            val rebound = if (profiles == null) d else d.rebindPrimaryNodes(sub.id, profiles)
            rebound.copy(
                profiles = if (profiles == null) d.profiles else d.profiles.filter { it.subscriptionId != sub.id } +
                    profiles.map { StoredProfile(it.link, sub.id) },
                subscriptions = d.subscriptions.map { if (it.id == sub.id) updated else it },
            )
        }
        return result.map { it.profiles.size }
    }

    // В старом кэше имя профиля носил первый узел. Переносим привязки только
    // при однозначном совпадении, если прежний узел исчез из всех источников.
    private fun AppData.rebindPrimaryNodes(sub: String, next: List<Profile>): AppData {
        val groups = next.filter { it.jsonProfile != null }
        if (groups.isEmpty()) return this
        val old = AppStore.profiles.value
        val removed = old.filter { it.subscriptionId == sub && it.jsonProfile == null }.mapTo(mutableSetOf()) { it.id }
        if (removed.isEmpty()) return this
        removed.removeAll(old.filter { it.subscriptionId != sub }.map { it.id }.toSet())
        removed.removeAll(next.map { it.id }.toSet())
        val changes = groups.groupBy { it.copy(jsonProfile = null, jsonNodes = 0).id }
            .filter { (id, matches) -> id in removed && matches.size == 1 }
            .mapValues { it.value.single().id }
        if (changes.isEmpty()) return this
        fun rebind(blocks: List<PriorityBlock>) = blocks.map { block ->
            if (block.type == BlockType.SERVER) block.copy(serverId = changes[block.serverId] ?: block.serverId) else block
        }
        return copy(
            selectedId = changes[selectedId] ?: selectedId,
            excluded = excluded.mapTo(mutableSetOf()) { changes[it] ?: it },
            blocks = rebind(blocks),
            routes = routes.map { it.copy(blocks = rebind(it.blocks)) },
        )
    }

    /** Итог добавления по ссылке: [added] — новые серверы, [existing] — уже были в «Моих серверах». */
    class AddResult(val added: Int, val existing: List<Profile>, val inSubs: Int)

    /**
     * Добавить одиночную ссылку (vless://… и т.п.) или несколько ссылок построчно.
     * Повтор в «Моих серверах» не добавляется. Сервер, который уже есть в подписке, добавляется
     * копией в «Мои серверы» (как на Windows): так он останется, даже если подписка его уберёт.
     * [AddResult.inSubs] — сколько из добавленных есть и в подписках.
     */
    fun addLinks(text: String): AddResult {
        val parsed = LinkParser.parseMany(text).distinctBy { it.id }
        val all = AppStore.profiles.value
        val mine = all.filter { it.subscriptionId == null }.associateBy { it.id }
        val (dup, fresh) = parsed.partition { it.id in mine }
        val inSubs = fresh.count { p -> all.any { it.id == p.id && it.subscriptionId != null } }
        AppLog.i(TAG, "Добавление ссылок вручную: распознано ${parsed.size}, новых ${fresh.size} (из них есть в подписках $inSubs), уже есть ${dup.size}")
        if (fresh.isNotEmpty()) {
            AppStore.update { s -> s.copy(profiles = s.profiles + fresh.map { StoredProfile(it.link, null) }) }
        }
        return AddResult(fresh.size, dup.map { mine.getValue(it.id) }, inSubs)
    }

    /** Удалить сервер из «Моих серверов»; такой же сервер в подписке остаётся. */
    fun removeProfile(id: String) = AppStore.update { d ->
        d.copy(profiles = d.profiles.filter { s -> s.subscriptionId != null || LinkParser.parse(s.link)?.id != id })
    }

    private suspend fun download(url: String): Pair<String, SubscriptionInfo?> = withContext(Dispatchers.IO) {
        // Многие панели (Marzban, 3x-ui, Remnawave) отдают нужный формат по User-Agent
        Net.request(url, headers = mapOf("User-Agent" to "v2rayNG/2.0")) { conn ->
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val usage = conn.getHeaderField("subscription-userinfo")?.let(::parseUserInfo)
            val title = headerText(conn.getHeaderField("profile-title"), 100)
            val announce = headerText(conn.getHeaderField("announce"), 512)
            val info = if (title.isEmpty() && announce.isEmpty()) usage
                else (usage ?: SubscriptionInfo()).copy(title = title, announce = announce)
            body to info
        }
    }

    private fun headerText(header: String?, limit: Int): String {
        val raw = header?.trim() ?: return ""
        val text = if (raw.startsWith("base64:", ignoreCase = true))
            LinkParser.decodeBase64(raw.substringAfter(':')).orEmpty() else raw
        return text.replace(Regex("""[\p{Cc}\p{Cf}]+"""), " ").trim().take(limit)
    }

    /** Заголовок вида: upload=123; download=456; total=789; expire=1700000000 */
    private fun parseUserInfo(h: String): SubscriptionInfo {
        val m = h.split(';').mapNotNull {
            val k = it.substringBefore('=').trim()
            val v = it.substringAfter('=', "").trim().toLongOrNull()
            if (v == null) null else k to v
        }.toMap()
        return SubscriptionInfo(m["upload"] ?: 0, m["download"] ?: 0, m["total"] ?: 0, m["expire"] ?: 0)
    }
}
