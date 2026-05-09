package com.tiger.mask.proxy

/**
 * Proxy mode enumeration for ipt2socks configuration.
 *
 * - SOCKS5: Standard SOCKS5 proxy with optional RFC 1929 username/password auth
 * - HTTP: HTTP CONNECT proxy with optional Basic authentication
 */
enum class ProxyMode {
    /** SOCKS5 proxy (RFC 1928, auth via RFC 1929) */
    SOCKS5,

    /** HTTP CONNECT proxy (with optional Basic/Digest auth) */
    HTTP
}

/**
 * Configuration for a proxy connection used by [ProxyEngine].
 *
 * @property type proxy protocol mode (SOCKS5 or HTTP)
 * @property host upstream proxy server hostname or IP address
 * @property port upstream proxy server port (1-65535)
 * @property username optional authentication username (SOCKS5 RFC 1929 or HTTP Basic)
 * @property password optional authentication password
 * @property failClosed if true, block all traffic when proxy is unreachable (default: true)
 */
data class ProxyConfig(
    val type: ProxyMode,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val failClosed: Boolean = true
) {
    init {
        require(host.isNotBlank()) { "Proxy host must not be blank" }
        require(port in 1..65535) { "Proxy port must be in range 1-65535" }
    }

    /**
     * Whether this config has authentication credentials.
     */
    val hasAuth: Boolean
        get() = !username.isNullOrEmpty()

    override fun toString(): String {
        val authStr = if (hasAuth) " (auth: $username)" else ""
        return "${type.name} → $host:$port$authStr"
    }
}
