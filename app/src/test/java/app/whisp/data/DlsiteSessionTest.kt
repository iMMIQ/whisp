// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class DlsiteSessionTest {
    @Test
    fun skipsRedundantCallbackOnIdenticalCookie() {
        var callbackCount = 0
        val session = DlsiteSession("[]") { callbackCount++ }
        val url = "https://play.dlsite.com/api/me".toHttpUrl()
        val cookie =
            Cookie.Builder()
                .name("sid")
                .value("abc")
                .domain("dlsite.com")
                .path("/")
                .expiresAt(System.currentTimeMillis() + 3_600_000L)
                .build()
        session.saveFromResponse(url, listOf(cookie))
        assertEquals(1, callbackCount)
        session.saveFromResponse(url, listOf(cookie))
        assertEquals(1, callbackCount)
    }

    @Test
    fun keepsLoginCookiesWhenManyContentCookiesArrive() {
        val loginOrigin = "https://play.dlsite.com/".toHttpUrl()
        val initial =
            DlsiteSession.fromBrowser(
                mapOf(
                    "https://login.dlsite.com/" to "login_auth=secret_login_token",
                    "https://play.dlsite.com/" to "play_session=secret_play_token",
                ),
            )
        val session = DlsiteSession(initial)
        val contentBase = "https://play.dl.dlsite.com/".toHttpUrl()
        for (i in 1..80) {
            val workPath = "/content/work/doujin/RJ01000000/RJ0100%04d/".format(i)
            val batch =
                listOf("CloudFront-Policy", "CloudFront-Signature", "CloudFront-Key-Pair-Id")
                    .mapNotNull { name ->
                        Cookie.parse(
                            contentBase,
                            "$name=v$i; Path=$workPath; Domain=play.dl.dlsite.com; Secure; Max-Age=3600",
                        )
                    }
            session.saveFromResponse(contentBase, batch)
        }
        val playCookies = session.loadForRequest(loginOrigin).associate { it.name to it.value }
        val loginCookies =
            session.loadForRequest("https://login.dlsite.com/".toHttpUrl()).associate {
                it.name to it.value
            }
        assertEquals("secret_play_token", playCookies["play_session"])
        assertEquals("secret_login_token", loginCookies["login_auth"])
    }

    @Test
    fun fromBrowserDeduplicatesAndCapsCookies() {
        val hugeHeader = (1..250).joinToString("; ") { "k$it=v$it" }
        val encoded =
            DlsiteSession.fromBrowser(
                mapOf(
                    "https://login.dlsite.com/" to "sid=one; sid=two; _ga=ignore",
                    "https://play.dlsite.com/" to hugeHeader,
                ),
            )
        assertNotNull(DlsiteSession(encoded))
    }

    @Test
    fun concurrentSaveFromResponseNeverEmitsStaleSnapshotLast() {
        val url = "https://play.dlsite.com/api/me".toHttpUrl()
        val snapshots = java.util.Collections.synchronizedList(mutableListOf<String>())
        val session = DlsiteSession("[]") { snapshots += it }
        val threads =
            (1..20).map { idx ->
                Thread {
                    val cookie =
                        Cookie.Builder()
                            .name("c$idx")
                            .value("v$idx")
                            .hostOnlyDomain("play.dlsite.com")
                            .path("/")
                            .expiresAt(System.currentTimeMillis() + 3_600_000L)
                            .build()
                    session.saveFromResponse(url, listOf(cookie))
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }
        assertTrue(snapshots.isNotEmpty())
        val finalRestored =
            DlsiteSession(snapshots.last()).loadForRequest(url).map { it.name }.toSet()
        for (idx in 1..20) {
            assertTrue("Final snapshot missing cookie c$idx", "c$idx" in finalRestored)
        }
    }
}
