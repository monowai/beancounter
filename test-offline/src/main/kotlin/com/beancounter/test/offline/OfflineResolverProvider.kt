package com.beancounter.test.offline

import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolver.LookupPolicy
import java.net.spi.InetAddressResolverProvider
import java.util.concurrent.ConcurrentSkipListSet
import java.util.stream.Stream

/** Answers for this machine alone, and notes every other host in [OutsideHosts]. The JVM finds it as a service. */
class OfflineResolverProvider : InetAddressResolverProvider() {
    override fun get(configuration: Configuration): InetAddressResolver = OfflineResolver(configuration)

    override fun name(): String = "offline"
}

private class OfflineResolver(
    private val configuration: InetAddressResolverProvider.Configuration
) : InetAddressResolver {
    private val builtin get() = configuration.builtinResolver()

    /** What this machine is called, with the full names its own addresses turn out to have. */
    private val ownNames: MutableSet<String> by lazy {
        ConcurrentSkipListSet(listOf("localhost", configuration.lookupLocalHostName().lowercase()))
    }

    override fun lookupByName(
        host: String,
        lookupPolicy: LookupPolicy
    ): Stream<InetAddress> {
        val name = host.trimEnd('.').lowercase()
        if (name in ownNames) return builtin.lookupByName(host, lookupPolicy)
        // A reserved name (RFC 2606) is no host: a test uses it to have one that does not answer.
        if (!name.endsWith(".invalid")) OutsideHosts.note(name)
        throw UnknownHostException("$host: tests reach no outside host")
    }

    override fun lookupByAddress(addr: ByteArray): String {
        val address = InetAddress.getByAddress(addr)
        if (address.isLoopbackAddress || NetworkInterface.getByInetAddress(address) != null) {
            return builtin.lookupByAddress(addr).also { ownNames += it.lowercase() }
        }
        OutsideHosts.note(address.hostAddress)
        throw UnknownHostException("${address.hostAddress}: tests reach no outside host")
    }
}