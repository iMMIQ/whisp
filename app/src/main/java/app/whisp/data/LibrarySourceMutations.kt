// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Source registration, connection validation, and ASMR.ONE mirror/session configuration. */
internal class LibrarySourceMutations(
    private val database: LibraryDatabase,
    private val dao: LibraryDao,
    private val sources: SourceRegistry,
) {
    suspend fun addLocal(root: String, name: String): String {
        val id = stableId(root)
        dao.putSource(SourceEntity(id, name, SourceKind.LOCAL.raw, root))
        return id
    }

    suspend fun addWebDav(name: String, root: String, username: String, password: String): String {
        val url = root.trim().toHttpUrlOrNull() ?: error("请输入有效的 HTTPS 地址")
        require(url.scheme == "https" || isLoopbackHost(url.host)) { "请使用 HTTPS 连接 NAS" }
        require(url.hasNoUserInfo() && url.query == null && url.fragment == null) { "账号请填写在账号栏" }
        val normalized =
            url.newBuilder()
                .apply { if (!url.encodedPath.endsWith('/')) addPathSegment("") }
                .build()
                .toString()
        val cleanUsername = username.trim()
        val id = stableId("$normalized|$cleanUsername")
        val source =
            SourceEntity(
                id,
                name.ifBlank { url.host },
                SourceKind.WEBDAV.raw,
                normalized,
                cleanUsername,
                sources.secrets.encrypt(password),
            )
        withContext(Dispatchers.IO) {
            sources.dav.list(normalized.toHttpUrlOrNull()!!, source, password)
        }
        dao.putSource(source)
        sources.secrets.evict(id)
        return id
    }

    suspend fun addSmb(
        name: String,
        root: String,
        username: String,
        password: String,
        encrypt: Boolean? = null,
    ): String {
        val address = SmbAddress.parse(root, encrypt)
        val account = username.trim()
        SmbAccount.parse(account)
        val id = stableId("smb|${address.normalized}|$account")
        val source =
            SourceEntity(
                id,
                name.ifBlank { address.host },
                SourceKind.SMB.raw,
                address.normalized,
                account,
                sources.secrets.encrypt(password),
            )
        withContext(Dispatchers.IO) { sources.smb.check(source, password) }
        dao.putSource(source)
        sources.secrets.evict(id)
        sources.smb.evict(id)
        return id
    }

    suspend fun addNfs(
        name: String,
        root: String,
        version: Int = 4,
        uid: Int = 65534,
        gid: Int = 65534,
    ): String {
        val address = NfsAddress.parse(root, version, uid, gid)
        val id = stableId("nfs|${address.normalized}")
        val source =
            SourceEntity(id, name.ifBlank { address.host }, SourceKind.NFS.raw, address.normalized)
        withContext(Dispatchers.IO) { sources.nfs.check(source) }
        dao.putSource(source)
        return id
    }

    suspend fun ensureDefaultAsmrOne(): String {
        val defaultId = stableId("asmr.one")
        if (dao.source(defaultId) != null) return defaultId
        val existingOfficial =
            dao.sources().firstOrNull { src ->
                src.kindType == SourceKind.ASMRONE &&
                    src.root.toHttpUrlOrNull()?.host?.let(AsmrOneClient::isOfficialMirrorHost) ==
                        true
            }
        if (existingOfficial != null) return existingOfficial.id
        return addAsmrOne()
    }

    private suspend fun resolveAsmrAddTarget(normalized: String): Pair<String, SourceEntity?> {
        val normalizedTrimmed = normalized.trimEnd('/')
        val normalizedHost = normalized.toHttpUrlOrNull()?.host.orEmpty()
        val existingSources = dao.sources().filter { it.kindType == SourceKind.ASMRONE }
        val sameUrl = existingSources.firstOrNull {
            it.root.trim().trimEnd('/') == normalizedTrimmed
        }
        if (sameUrl != null) return sameUrl.id to sameUrl
        if (normalizedHost.isNotEmpty() && AsmrOneClient.isOfficialMirrorHost(normalizedHost)) {
            val sameOfficial = existingSources.firstOrNull { src ->
                val host = src.root.toHttpUrlOrNull()?.host.orEmpty()
                host.isNotEmpty() && AsmrOneClient.isOfficialMirrorHost(host)
            }
            if (sameOfficial != null) return sameOfficial.id to sameOfficial
        }
        val isDefault = normalized == AsmrOneClient.API_ROOT
        val preferredId = if (isDefault) stableId("asmr.one") else stableId("asmr.one|$normalized")
        val targetId =
            if (dao.source(preferredId) == null) preferredId
            else stableId("asmr.one|$normalized|${UUID.randomUUID()}")
        return targetId to null
    }

    suspend fun addAsmrOne(
        name: String = "ASMR.ONE",
        root: String = AsmrOneClient.API_ROOT,
        token: String = "",
    ): String {
        val url = AsmrOneClient.normalizeRootUrl(root)
        val normalized = url.toString()
        val (id, existing) = resolveAsmrAddTarget(normalized)
        if (existing != null) {
            updateAsmrOneConfig(
                sourceId = id,
                name = name,
                root = normalized,
                token = token.takeIf { it.isNotBlank() },
            )
            return id
        }
        val encrypted = if (token.isNotBlank()) sources.secrets.encrypt(token.trim()) else ""
        dao.putSource(
            SourceEntity(
                id = id,
                name = name.trim().ifBlank { url.host },
                kind = SourceKind.ASMRONE.raw,
                root = normalized,
                secret = encrypted,
            ),
        )
        sources.secrets.evict(id)
        return id
    }

    private suspend fun requireAsmrSource(sourceId: String): SourceEntity {
        val source = dao.source(sourceId) ?: error("来源已移除")
        require(source.kindType == SourceKind.ASMRONE) { "来源类型不匹配" }
        return source
    }

    suspend fun updateAsmrOneConfig(
        sourceId: String,
        name: String,
        root: String,
        token: String? = null,
    ): Boolean {
        val url = AsmrOneClient.normalizeRootUrl(root)
        val normalized = url.toString()
        val encryptedToken =
            if (token != null && token.isNotBlank()) sources.secrets.encrypt(token.trim()) else null
        val clearedAuth = database.withTransaction {
            val existing = requireAsmrSource(sourceId)
            val oldHost = existing.root.toHttpUrlOrNull()?.host.orEmpty()
            val sameCluster =
                oldHost.isNotEmpty() && AsmrOneClient.sameTrustCluster(oldHost, url.host)
            val hadAuth = existing.secret.isNotBlank() || existing.username.isNotBlank()
            val cleared = !sameCluster && token == null && hadAuth
            val nextSecret =
                when {
                    token != null && token.isBlank() -> ""
                    encryptedToken != null -> encryptedToken
                    sameCluster -> existing.secret
                    else -> ""
                }
            val nextUsername =
                when {
                    token != null -> ""
                    sameCluster -> existing.username
                    else -> ""
                }
            dao.putSource(
                existing.copy(
                    name = name.trim().ifBlank { url.host },
                    root = normalized,
                    username = nextUsername,
                    secret = nextSecret,
                    error = null,
                ),
            )
            cleared
        }
        sources.secrets.evict(sourceId)
        sources.evictAsmrClient(sourceId)
        return clearedAuth
    }

    suspend fun switchAsmrMirror(sourceId: String, newRoot: String): Boolean {
        val existing = requireAsmrSource(sourceId)
        return updateAsmrOneConfig(sourceId, existing.name, newRoot, token = null)
    }

    suspend fun switchAsmrMirrorIfUnchanged(
        sourceId: String,
        expectedRoot: String,
        newRoot: String,
    ): Boolean {
        val url = AsmrOneClient.normalizeRootUrl(newRoot)
        val normalized = url.toString()
        val expectedNormalized = expectedRoot.trim().trimEnd('/')
        val switched = database.withTransaction {
            val existing = dao.source(sourceId) ?: return@withTransaction false
            if (existing.kindType != SourceKind.ASMRONE) return@withTransaction false
            if (existing.root.trim().trimEnd('/') != expectedNormalized) {
                return@withTransaction false
            }
            val oldHost = existing.root.toHttpUrlOrNull()?.host.orEmpty()
            val sameCluster =
                oldHost.isNotEmpty() && AsmrOneClient.sameTrustCluster(oldHost, url.host)
            if (!sameCluster) return@withTransaction false
            dao.putSource(
                existing.copy(
                    root = normalized,
                    error = null,
                ),
            )
            true
        }
        if (switched) {
            sources.secrets.evict(sourceId)
            sources.evictAsmrClient(sourceId)
        }
        return switched
    }

    suspend fun loginAsmrOne(
        sourceId: String,
        username: String,
        password: String,
        rootOverride: String? = null,
    ): AsmrSession {
        val existing = requireAsmrSource(sourceId)
        val targetUrl = AsmrOneClient.normalizeRootUrl(rootOverride ?: existing.root)
        val session =
            withContext(Dispatchers.IO) {
                AsmrOneClient(sources.onlineHttp, targetUrl).login(username, password)
            }
        val encrypted = sources.secrets.encrypt(session.token)
        database.withTransaction {
            val latest = requireAsmrSource(sourceId)
            dao.putSource(
                latest.copy(
                    root = targetUrl.toString(),
                    username = session.username,
                    secret = encrypted,
                    error = null,
                ),
            )
        }
        sources.secrets.evict(sourceId)
        sources.evictAsmrClient(sourceId)
        return session
    }

    /**
     * Authenticates against [root] BEFORE persisting a new ASMR.ONE / Kikoeru source so failed
     * logins never create orphan sources or mutate the database.
     */
    suspend fun addAndLoginAsmrOne(
        name: String,
        root: String,
        username: String,
        password: String,
    ): Pair<String, AsmrSession> {
        val targetUrl = AsmrOneClient.normalizeRootUrl(root)
        val normalized = targetUrl.toString()
        val session =
            withContext(Dispatchers.IO) {
                AsmrOneClient(sources.onlineHttp, targetUrl).login(username, password)
            }
        val encrypted = sources.secrets.encrypt(session.token)
        val id = database.withTransaction {
            val (targetId, existing) = resolveAsmrAddTarget(normalized)
            dao.putSource(
                (existing
                        ?: SourceEntity(
                            id = targetId,
                            name = name.trim().ifBlank { targetUrl.host },
                            kind = SourceKind.ASMRONE.raw,
                            root = normalized,
                        ))
                    .copy(
                        name = name.trim().ifBlank { targetUrl.host },
                        root = normalized,
                        username = session.username,
                        secret = encrypted,
                        error = null,
                    ),
            )
            targetId
        }
        sources.secrets.evict(id)
        sources.evictAsmrClient(id)
        return id to session
    }

    suspend fun verifyAsmrSession(sourceId: String): AsmrSession {
        val existing = requireAsmrSource(sourceId)
        val session = withContext(Dispatchers.IO) { sources.asmrClient(existing).verifySession() }
        if (
            session.username.isNotBlank() &&
                (existing.username != session.username || existing.error != null)
        ) {
            database.withTransaction {
                val latest = dao.source(sourceId)
                if (
                    latest != null &&
                        latest.kindType == SourceKind.ASMRONE &&
                        latest.secret == existing.secret &&
                        latest.root == existing.root
                ) {
                    dao.putSource(latest.copy(username = session.username, error = null))
                }
            }
        }
        return session
    }

    suspend fun logoutAsmrOne(sourceId: String) {
        database.withTransaction {
            val existing = dao.source(sourceId) ?: return@withTransaction
            require(existing.kindType == SourceKind.ASMRONE) { "来源类型不匹配" }
            dao.putSource(existing.copy(username = "", secret = "", error = null))
        }
        sources.secrets.evict(sourceId)
        sources.evictAsmrClient(sourceId)
    }
}
