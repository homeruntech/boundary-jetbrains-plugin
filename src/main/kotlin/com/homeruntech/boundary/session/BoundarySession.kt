package com.homeruntech.boundary.session

import com.homeruntech.boundary.client.Authorization
import com.homeruntech.boundary.client.BoundaryCli
import com.homeruntech.boundary.client.ProxyProcess
import java.nio.file.Path
import java.time.Instant

data class SessionRequest(
    val dataSourceId: String,
    val controller: String,
    val client: Path,
    val targetId: String,
    val hostId: String?,
    val fixedPort: Int?,
)

class BoundarySession internal constructor(
    internal val request: SessionRequest,
    internal val cli: BoundaryCli,
    authorization: Authorization,
    internal val proxy: ProxyProcess,
) {
    @Volatile
    private var credentials: Authorization? = authorization
    private val limit = authorization.connectionLimit
    private val expiration = authorization.expiration
    private var attempts = 0
    internal var retired = false
    internal val leases = mutableSetOf<Lease>()
    internal val username = authorization.username
    internal val password: String get() = checkNotNull(credentials) { "Session ended" }.password

    fun budgetLeft(): Int = if (limit == -1) Int.MAX_VALUE else limit - attempts

    internal fun accepts(now: Instant): Boolean =
        !retired && budgetLeft() > 0 && !expiration.isBefore(now.plusSeconds(60)) && proxy.isAlive()

    internal fun claim(): Lease {
        attempts++
        return Lease(this).also { leases.add(it) }
    }

    internal fun end() {
        credentials = null
        leases.clear()
    }
}

class Lease internal constructor(internal val session: BoundarySession) {
    val port: Int get() = session.proxy.port
    val username: String get() = session.username
    val password: String get() = session.password
    val sessionId: String get() = session.proxy.sessionId
    fun isProxyAlive(): Boolean = session.proxy.isAlive()
}
