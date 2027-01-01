// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

class DlsiteLoginRequired : IOException("请重新登录 DLsite")

@Serializable private data class SavedCookie(val origin: String, val cookie: String)

private val sessionJson = Json { ignoreUnknownKeys = true }

/** Session cookies are kept separate from public metadata and other sources. */
class DlsiteSession(snapshot: String = "", private val changed: (String) -> Unit = {}) : CookieJar {
    companion object {
        val origins =
            listOf(
                "https://login.dlsite.com/",
                "https://play.dlsite.com/",
                "https://play.dl.dlsite.com/",
            )
        private val hosts = setOf("login.dlsite.com", "play.dlsite.com", "play.dl.dlsite.com")

        fun trusted(url: HttpUrl) = url.scheme == "https" && url.host in hosts && url.port == 443

        fun fromBrowser(headers: Map<String, String>): String {
            val seen = LinkedHashMap<Pair<String, String>, SavedCookie>()
            headers.forEach { (origin, header) ->
                val url = origin.toHttpUrl()
                require(trusted(url))
                header.split(';').forEach { item ->
                    val name = item.substringBefore('=').trim()
                    val value = item.substringAfter('=', "").trim()
                    if (
                        name.isNotBlank() &&
                            !name.startsWith("_ga") &&
                            !name.startsWith("_vwo") &&
                            !name.startsWith("_vis")
                    ) {
                        Cookie.parse(url, "$name=$value; Path=/; Secure; HttpOnly")?.let { cookie ->
                            seen[origin to cookie.name] = SavedCookie(origin, cookie.toString())
                        }
                    }
                }
            }
            val entries = seen.values.toList().takeLast(200)
            return sessionJson.encodeToString(entries)
        }
    }

    private val cookies = mutableListOf<Pair<HttpUrl, Cookie>>()
    private var closed = false
    private val notifyLock = Any()
    private var lastNotified: String? = null

    init {
        if (snapshot.isNotBlank()) {
            val entries = sessionJson.decodeFromString<List<SavedCookie>>(snapshot)
            require(entries.size <= 200) { "登录会话过大" }
            entries.forEach { entry ->
                val origin = entry.origin.toHttpUrl()
                require(trusted(origin))
                Cookie.parse(origin, entry.cookie)?.let {
                    if (matchesOrigin(it, origin)) cookies += origin to it
                }
            }
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (closed || !trusted(url)) return emptyList()
        val now = System.currentTimeMillis()
        return cookies
            .map { it.second }
            .filter { it.expiresAt > now && it.matches(url) }
            .sortedByDescending { it.path.length }
            .distinctBy { Triple(it.name, it.domain, it.path) }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!trusted(url)) return
        val snapshot =
            synchronized(this) {
                if (closed) return
                val before = encode()
                cookies
                    .filter { matchesOrigin(it, url) }
                    .forEach { cookie ->
                        this.cookies.removeAll { (origin, old) ->
                            old.name == cookie.name &&
                                old.path == cookie.path &&
                                (old.domain == cookie.domain ||
                                    old.hostOnly &&
                                        !old.persistent &&
                                        cookie.domain == "dlsite.com" &&
                                        matchesOrigin(cookie, origin))
                        }
                        if (cookie.expiresAt > System.currentTimeMillis())
                            this.cookies +=
                                url.newBuilder()
                                    .encodedPath("/")
                                    .query(null)
                                    .fragment(null)
                                    .build() to cookie
                    }
                this.cookies.removeAll { it.second.expiresAt <= System.currentTimeMillis() }
                // Cap path-scoped media signature cookies before the global cap so browsing many
                // works never evicts primary login/auth cookies on
                // play.dlsite.com/login.dlsite.com.
                val maxContentCookies = 96
                var contentCount =
                    this.cookies.count { it.second.path.startsWith("/content/work/") }
                while (contentCount > maxContentCookies) {
                    val idx =
                        this.cookies.indexOfFirst { it.second.path.startsWith("/content/work/") }
                    if (idx < 0) break
                    this.cookies.removeAt(idx)
                    contentCount--
                }
                while (this.cookies.size > 200) {
                    val contentIdx =
                        this.cookies.indexOfFirst { it.second.path.startsWith("/content/work/") }
                    this.cookies.removeAt(if (contentIdx >= 0) contentIdx else 0)
                }
                val after = encode()
                if (after == before) null else after
            }
        if (snapshot != null) {
            synchronized(notifyLock) {
                val latest = encodeIfOpen()
                if (latest != null && latest != lastNotified) {
                    lastNotified = latest
                    changed(latest)
                }
            }
        }
    }

    @Synchronized
    fun encode(): String =
        sessionJson.encodeToString(
            cookies.map { (origin, cookie) -> SavedCookie(origin.toString(), cookie.toString()) },
        )

    @Synchronized fun encodeIfOpen(): String? = if (closed) null else encode()

    @Synchronized
    fun clear() {
        closed = true
        cookies.clear()
    }

    private fun matchesOrigin(cookie: Cookie, url: HttpUrl) =
        cookie.domain == url.host || !cookie.hostOnly && url.host.endsWith(".${cookie.domain}")
}
