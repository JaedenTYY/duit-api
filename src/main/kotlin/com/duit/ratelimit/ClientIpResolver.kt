package com.duit.ratelimit

import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

@Component
class ClientIpResolver(
    properties: RateLimitProperties
) {
    private val trustedNetworks = properties.trustedProxies.map(TrustedNetwork::parse)

    fun resolve(exchange: ServerWebExchange): String =
        resolve(
            remoteAddress = exchange.request.remoteAddress,
            forwardedFor = exchange.request.headers.getFirst(FORWARDED_FOR),
            realIp = exchange.request.headers.getFirst(REAL_IP),
            forwardedHeader = exchange.request.headers.getFirst(FORWARDED)
        )

    internal fun resolve(
        remoteAddress: InetSocketAddress?,
        forwardedFor: String?,
        realIp: String? = null,
        forwardedHeader: String? = null
    ): String {
        val immediate = normalize(remoteAddress?.address)
            ?: normalizeLiteral(remoteAddress?.hostString)
            ?: UNKNOWN_ADDRESS
        if (!isTrusted(immediate)) return immediate

        val rawChain = when {
            !forwardedHeader.isNullOrBlank() -> parseForwarded(forwardedHeader) ?: return immediate
            !forwardedFor.isNullOrBlank() -> forwardedFor.split(',').map(String::trim)
            !realIp.isNullOrBlank() -> listOf(realIp.trim())
            else -> emptyList()
        }
        if (rawChain.isEmpty()) return immediate
        val forwarded = rawChain.map { normalizeLiteral(it) ?: return immediate }
        val chain = forwarded + immediate
        return chain.asReversed().firstOrNull { !isTrusted(it) }
            ?: forwarded.first()
    }

    private fun isTrusted(normalizedAddress: String): Boolean {
        val address = parseLiteral(normalizedAddress) ?: return false
        return trustedNetworks.any { it.contains(address) }
    }

    companion object {
        private const val FORWARDED_FOR = "X-Forwarded-For"
        private const val REAL_IP = "X-Real-IP"
        private const val FORWARDED = "Forwarded"
        private const val UNKNOWN_ADDRESS = "unknown"

        internal fun normalizeLiteral(value: String?): String? {
            if (value.isNullOrBlank() || value.length > 64 || '%' in value) return null
            val unwrapped = value.trim().removePrefix("[").removeSuffix("]")
            if (!looksNumeric(unwrapped)) return null
            return normalize(parseLiteral(unwrapped))
        }

        private fun looksNumeric(value: String): Boolean =
            value.isNotBlank() && value.all { it.isDigit() || it in ".:abcdefABCDEF" }

        private fun parseForwarded(value: String): List<String>? {
            if (value.length > 1024) return null
            return value.split(',').map { element ->
                val forValue = element.split(';')
                    .map(String::trim)
                    .firstOrNull { it.startsWith("for=", ignoreCase = true) }
                    ?.substringAfter('=')
                    ?.trim()
                    ?.removeSurrounding("\"")
                    ?: return null
                when {
                    forValue.startsWith("[") && "]" in forValue ->
                        forValue.substringAfter('[').substringBefore(']')
                    forValue.count { it == ':' } == 1 && '.' in forValue ->
                        forValue.substringBefore(':')
                    else -> forValue
                }
            }
        }

        private fun parseLiteral(value: String): InetAddress? =
            try {
                InetAddress.getByName(value)
            } catch (_: Exception) {
                null
            }

        private fun normalize(address: InetAddress?): String? {
            if (address == null) return null
            val bytes = address.address
            if (bytes.size == 16 && bytes.take(10).all { it == 0.toByte() } &&
                bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
            ) {
                return InetAddress.getByAddress(bytes.copyOfRange(12, 16)).hostAddress
            }
            return address.hostAddress.lowercase()
        }
    }
}

internal data class TrustedNetwork(
    private val networkBytes: ByteArray,
    private val prefixLength: Int
) {
    fun contains(address: InetAddress): Boolean {
        val candidate = address.address
        if (candidate.size != networkBytes.size) return false
        val fullBytes = prefixLength / 8
        val partialBits = prefixLength % 8
        if ((0 until fullBytes).any { networkBytes[it] != candidate[it] }) return false
        if (partialBits == 0) return true
        val mask = (0xff shl (8 - partialBits)) and 0xff
        return (networkBytes[fullBytes].toInt() and mask) ==
            (candidate[fullBytes].toInt() and mask)
    }

    companion object {
        fun parse(value: String): TrustedNetwork {
            val parts = value.trim().split('/')
            require(parts.size in 1..2) { "Invalid trusted proxy CIDR '$value'" }
            val address = ClientIpResolver.normalizeLiteral(parts[0])
                ?.let(InetAddress::getByName)
                ?: throw IllegalArgumentException("Invalid trusted proxy address '$value'")
            val maximum = when (address) {
                is Inet4Address -> 32
                is Inet6Address -> 128
                else -> error("Unsupported trusted proxy address '$value'")
            }
            val prefix = parts.getOrNull(1)?.toIntOrNull() ?: maximum
            require(prefix in 0..maximum) { "Invalid trusted proxy prefix '$value'" }
            return TrustedNetwork(address.address.masked(prefix), prefix)
        }

        private fun ByteArray.masked(prefixLength: Int): ByteArray {
            val copy = copyOf()
            for (index in copy.indices) {
                val bitsBefore = index * 8
                copy[index] = when {
                    prefixLength >= bitsBefore + 8 -> copy[index]
                    prefixLength <= bitsBefore -> 0
                    else -> {
                        val kept = prefixLength - bitsBefore
                        val mask = (0xff shl (8 - kept)) and 0xff
                        (copy[index].toInt() and mask).toByte()
                    }
                }
            }
            return copy
        }
    }
}
