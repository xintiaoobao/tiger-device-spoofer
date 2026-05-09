package com.tiger.mask.proxy

/**
 * Exception thrown when the ProxyEngine encounters an error during
 * ipt2socks lifecycle management or iptables rule operations.
 *
 * Common failure scenarios:
 * - ipt2socks binary deployment failure (asset extraction, permission)
 * - ipt2socks launch failure via tigerd (binary not found, port conflict)
 * - iptables rule addition/removal failure (invalid UID, tigerd communication)
 * - Proxy stop timeout (process didn't terminate within 3 seconds)
 */
class ProxyEngineException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
