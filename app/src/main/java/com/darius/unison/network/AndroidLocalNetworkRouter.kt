package com.darius.unison.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.OsConstants
import com.darius.unison.room.port.LocalNetworkPort
import com.darius.unison.util.DiagnosticCategory
import com.darius.unison.util.DiagnosticLog
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-local authority for Unison LAN routing.
 *
 * Discovery records the Android [Network] associated with resolved endpoints when available.
 * Control and transfer sockets later ask this router for a socket, so they use the same network
 * instead of relying on the system default route. Android 11 devices can still infer the matching
 * Wi-Fi/Ethernet network from LinkProperties. Some LocalOnlyHotspot downstream interfaces have no
 * Network object; those use the validated numeric-endpoint fallback deliberately.
 */
class AndroidLocalNetworkRouter(
    context: Context,
    private val log: DiagnosticLog,
) : LocalNetworkPort {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val discoveredNetworks = ConcurrentHashMap<String, Network>()

    @Volatile private var activeRoomNetwork: Network? = null
    @Volatile private var activeLocalAddress: InetAddress? = null

    fun clearDiscoveryRoutes() {
        discoveredNetworks.clear()
    }

    override fun resetSession() {
        activeRoomNetwork = null
        activeLocalAddress = null
    }

    /**
     * Records all valid addresses returned by NSD and returns the best endpoint to expose to the
     * rest of the app. The associated [Network] remains local to this process.
     */
    fun rememberResolvedService(
        addresses: Collection<InetAddress>,
        network: Network?,
    ): InetAddress? {
        val allowed = addresses.filter(NetworkAddressPolicy::isAllowed)
        if (allowed.isEmpty()) return null

        val selected = NetworkAddressPolicy.chooseRemoteAddress(allowed) ?: return null
        val resolvedNetwork = network?.takeIf(::isLocalNetworkUsable) ?: inferNetwork(selected)

        if (resolvedNetwork != null) {
            allowed.forEach { address ->
                discoveredNetworks[addressKey(address)] = resolvedNetwork
            }
        }

        log.debug(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.route.discovered",
            attributes = routeAttributes(selected, resolvedNetwork),
        )
        return selected
    }

    override fun createSocket(remoteAddress: InetAddress, purpose: String): RoutedSocket {
        NetworkAddressPolicy.requireAllowed(remoteAddress)

        val selectedNetwork = resolveNetwork(remoteAddress)
        val activeNetwork = connectivityManager.activeNetwork
        val routeMode =
            LocalNetworkRoutePolicy.choose(
                LocalNetworkRouteContext(
                    hasSelectedNetwork = selectedNetwork != null,
                    selectedNetworkIsActive =
                        selectedNetwork != null && selectedNetwork == activeNetwork,
                    activeNetworkIsVpn = activeNetwork?.let(::isVpnNetwork) == true,
                )
            )
        val attemptAttributes =
            routeAttemptAttributes(
                remoteAddress = remoteAddress,
                purpose = purpose,
                selectedNetwork = selectedNetwork,
                activeNetwork = activeNetwork,
                requestedRouteMode = routeMode,
            )

        log.debug(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.socket.route_attempt",
            attributes = attemptAttributes,
        )

        val routed =
            try {
                when (routeMode) {
                    LocalNetworkRouteMode.SYSTEM_DEFAULT ->
                        systemDefaultRoute(
                            remoteAddress,
                            checkNotNull(activeNetwork) {
                                "System-default LAN route requires an active Android network"
                            },
                        )
                    LocalNetworkRouteMode.NETWORK_BOUND ->
                        createNetworkBoundRoute(
                            remoteAddress,
                            checkNotNull(selectedNetwork) {
                                "Network-bound LAN route requires a selected Android network"
                            },
                            purpose,
                        )
                    LocalNetworkRouteMode.ENDPOINT_FALLBACK -> endpointFallbackRoute(remoteAddress)
                }
            } catch (error: LocalNetworkRouteException) {
                log.warn(
                    TAG,
                    DiagnosticCategory.NETWORK,
                    "network.socket.route_failed",
                    attributes = attemptAttributes + error.diagnosticAttributes(),
                    throwable = error,
                )
                throw error
            }

        log.debug(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.socket.route_selected",
            attributes = routed.diagnosticAttributes() + ("network.socket_purpose" to purpose),
        )
        return routed
    }

    /**
     * The system default route already follows [ConnectivityManager.activeNetwork]. Avoiding an
     * explicit bind is both cheaper and more robust when the selected LAN is already default. It is
     * also the only policy-respecting choice when a VPN is the default: Unison must not attempt to
     * punch underneath a non-bypassable VPN by selecting its physical network directly.
     */
    private fun systemDefaultRoute(
        remoteAddress: InetAddress,
        network: Network,
    ): RoutedSocket =
        RoutedSocket(
            socket = Socket(),
            routeMode = LocalNetworkRouteMode.SYSTEM_DEFAULT,
            networkId = networkId(network),
            transport = transportName(network),
            addressFamily = addressFamily(remoteAddress),
        )

    private fun endpointFallbackRoute(remoteAddress: InetAddress): RoutedSocket =
        RoutedSocket(
            socket = Socket(),
            routeMode = LocalNetworkRouteMode.ENDPOINT_FALLBACK,
            addressFamily = addressFamily(remoteAddress),
        )

    private fun createNetworkBoundRoute(
        remoteAddress: InetAddress,
        network: Network,
        purpose: String,
    ): RoutedSocket {
        if (!isLocalNetworkUsable(network) || !networkRoutesTo(network, remoteAddress)) {
            throw LocalNetworkRouteException(
                reason = LocalNetworkRouteFailureReason.NETWORK_LOST,
                message = "Selected local network is no longer available for the peer endpoint",
            )
        }

        return try {
            RoutedSocket(
                socket = network.socketFactory.createSocket(),
                routeMode = LocalNetworkRouteMode.NETWORK_BOUND,
                networkId = networkId(network),
                transport = transportName(network),
                addressFamily = addressFamily(remoteAddress),
            )
        } catch (error: IOException) {
            fallbackAfterNetworkBindFailure(remoteAddress, network, purpose, error)
                ?: throw classifyNetworkProvisionFailure(remoteAddress, network, error)
        } catch (error: SecurityException) {
            fallbackAfterNetworkBindFailure(remoteAddress, network, purpose, error)
                ?: throw classifyNetworkProvisionFailure(remoteAddress, network, error)
        }
    }

    /**
     * Re-reads Android's default network after a failed explicit bind. A plain-socket fallback is
     * safe only when the default is now a VPN (which must retain policy control), or when the
     * default itself is a local Wi-Fi/Ethernet network that routes to the peer. Cellular is never
     * selected as a fallback for a validated LAN endpoint.
     */
    private fun fallbackAfterNetworkBindFailure(
        remoteAddress: InetAddress,
        selectedNetwork: Network,
        purpose: String,
        error: Exception,
    ): RoutedSocket? {
        val activeNetwork = connectivityManager.activeNetwork ?: return null
        val fallbackReason =
            when {
                isVpnNetwork(activeNetwork) -> "ACTIVE_VPN"
                isLocalNetworkUsable(activeNetwork) &&
                    networkRoutesTo(activeNetwork, remoteAddress) -> "ACTIVE_LOCAL_ROUTE"
                else -> return null
            }

        log.warn(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.socket.bind_failed_fallback",
            attributes =
                mapOf(
                    "network.socket_purpose" to purpose,
                    "network.selected_id" to networkId(selectedNetwork),
                    "network.selected_transport" to transportName(selectedNetwork),
                    "network.fallback_id" to networkId(activeNetwork),
                    "network.fallback_transport" to transportName(activeNetwork),
                    "network.fallback_reason" to fallbackReason,
                    "network.address_family" to addressFamily(remoteAddress),
                ) + errnoAttributes(error),
            throwable = error,
        )
        return systemDefaultRoute(remoteAddress, activeNetwork)
    }

    private fun classifyNetworkProvisionFailure(
        remoteAddress: InetAddress,
        selectedNetwork: Network,
        error: Exception,
    ): LocalNetworkRouteException {
        val errno = errnoDetails(error)
        val reason =
            when {
                errno?.name == "EPERM" -> LocalNetworkRouteFailureReason.POLICY_BLOCKED
                errno?.name == "EACCES" || error is SecurityException ->
                    LocalNetworkRouteFailureReason.ACCESS_DENIED
                !isLocalNetworkUsable(selectedNetwork) ||
                    !networkRoutesTo(selectedNetwork, remoteAddress) ->
                    LocalNetworkRouteFailureReason.NETWORK_LOST
                else -> LocalNetworkRouteFailureReason.SOCKET_PROVISION_FAILED
            }
        val message =
            when (reason) {
                LocalNetworkRouteFailureReason.POLICY_BLOCKED ->
                    "Android network policy blocked local socket provisioning"
                LocalNetworkRouteFailureReason.ACCESS_DENIED ->
                    "Android denied local socket provisioning"
                LocalNetworkRouteFailureReason.NETWORK_LOST ->
                    "Selected local network was lost while provisioning a socket"
                LocalNetworkRouteFailureReason.SOCKET_PROVISION_FAILED ->
                    "Could not provision a socket on the selected local network"
            }
        return LocalNetworkRouteException(
            reason = reason,
            errno = errno?.name,
            errnoCode = errno?.code,
            message = message,
            cause = error,
        )
    }

    override fun onConnected(route: RoutedSocket, socket: Socket) {
        val localAddress = socket.localAddress?.takeIf(::isUsableLocalAddress)
        activeLocalAddress = localAddress

        if (route.routeMode == LocalNetworkRouteMode.NETWORK_BOUND) {
            resolveNetworkById(route.networkId)?.let { network ->
                activeRoomNetwork = network
            }
        } else if (localAddress != null) {
            findNetworkByLocalAddress(localAddress)?.let { network ->
                activeRoomNetwork = network
            }
        }

        log.debug(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.socket.connected",
            attributes =
                routedAttributes(route) +
                    mapOf("network.local_address_family" to localAddress?.let(::addressFamily)),
        )
    }

    /** Records the LAN selected by an inbound room/control or transfer connection. */
    override fun observeInboundSocket(socket: Socket) {
        val localAddress = socket.localAddress?.takeIf(::isUsableLocalAddress) ?: return
        activeLocalAddress = localAddress

        val network = findNetworkByLocalAddress(localAddress)
        if (network != null) {
            activeRoomNetwork = network
        }

        log.debug(
            TAG,
            DiagnosticCategory.NETWORK,
            "network.socket.inbound_route_observed",
            attributes = routeAttributes(localAddress, network),
        )
    }

    /**
     * Chooses the address peers should use for this device on the current room network.
     *
     * Preference order is intentionally stable: an address proven by a live socket, the room's
     * bound network, the system active LAN, any remaining local Android network, then direct
     * interface enumeration for hotspot/downstream cases where Android exposes no usable [Network].
     */
    override fun preferredLocalAddress(preferHotspot: Boolean): InetAddress? {
        val cached = activeLocalAddress
        if (cached != null) {
            if (isUsableLocalAddress(cached)) return cached
            // Drop a stale address after network loss so the address monitor observes null/a new
            // address instead of advertising an unreachable endpoint forever.
            activeLocalAddress = null
        }

        activeRoomNetwork
            ?.takeIf(::isLocalNetworkUsable)
            ?.let(::linkProperties)
            ?.let { properties -> bestAddress(properties, preferHotspot) }
            ?.let { address ->
                return address
            }

        val active = connectivityManager.activeNetwork
        if (active != null && isLocalNetworkUsable(active)) {
            linkProperties(active)
                ?.let { properties -> bestAddress(properties, preferHotspot) }
                ?.let { address ->
                    return address
                }
        }

        currentNetworks()
            .asSequence()
            .filter(::isLocalNetworkUsable)
            .mapNotNull { network ->
                val properties = linkProperties(network) ?: return@mapNotNull null
                val address = bestAddress(properties, preferHotspot) ?: return@mapNotNull null
                Triple(network, properties, address)
            }
            .maxByOrNull { (_, properties, address) ->
                NetworkAddressPolicy.score(
                    properties.interfaceName.orEmpty(),
                    address,
                    preferHotspot,
                )
            }
            ?.let { (network, _, address) ->
                activeRoomNetwork = network
                activeLocalAddress = address
                return address
            }

        return NetworkAddressPolicy.bestLocalAddress(preferHotspot)
    }

    private fun resolveNetwork(remoteAddress: InetAddress): Network? {
        discoveredNetworks[addressKey(remoteAddress)]
            ?.takeIf(::isLocalNetworkUsable)
            ?.takeIf { network -> networkRoutesTo(network, remoteAddress) }
            ?.let { network ->
                activeRoomNetwork = network
                return network
            }

        activeRoomNetwork
            ?.takeIf(::isLocalNetworkUsable)
            ?.takeIf { network -> networkRoutesTo(network, remoteAddress) }
            ?.let { network ->
                return network
            }

        return inferNetwork(remoteAddress)?.also { network ->
            activeRoomNetwork = network
        }
    }

    private fun inferNetwork(remoteAddress: InetAddress): Network? =
        currentNetworks()
            .asSequence()
            .filter(::isLocalNetworkUsable)
            .filter { network -> networkRoutesTo(network, remoteAddress) }
            .maxByOrNull(::transportScore)

    private fun findNetworkByLocalAddress(localAddress: InetAddress): Network? =
        currentNetworks().firstOrNull { network ->
            isLocalNetworkUsable(network) &&
                linkProperties(network)?.linkAddresses?.any { linkAddress ->
                    linkAddress.address == localAddress
                } == true
        }

    private fun resolveNetworkById(id: String?): Network? {
        if (id == null) return null

        activeRoomNetwork
            ?.takeIf { network -> networkId(network) == id }
            ?.takeIf(::isLocalNetworkUsable)
            ?.let { network ->
                return network
            }

        discoveredNetworks.values
            .firstOrNull { network ->
                networkId(network) == id && isLocalNetworkUsable(network)
            }
            ?.let { network ->
                return network
            }

        return currentNetworks().firstOrNull { network ->
            networkId(network) == id && isLocalNetworkUsable(network)
        }
    }

    private fun networkRoutesTo(network: Network, remoteAddress: InetAddress): Boolean =
        linkProperties(network)?.routes?.any { route -> route.matches(remoteAddress) } == true

    /**
     * A socket-derived address is only a hint. It must still belong to a live usable local network
     * (or a present non-loopback interface for hotspot-downstream cases without a Network object).
     */
    private fun isUsableLocalAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || !NetworkAddressPolicy.isAllowed(address)) return false
        val network = findNetworkByLocalAddress(address)
        if (network != null) return isLocalNetworkUsable(network)
        return runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { candidate ->
                    candidate.isUp &&
                        !candidate.isLoopback &&
                        !candidate.isVirtual &&
                        candidate.inetAddresses.toList().any { it == address }
                }
            }
            .getOrDefault(false)
    }

    private fun isVpnNetwork(network: Network): Boolean =
        connectivityManager
            .getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    private fun isLocalNetworkUsable(network: Network): Boolean {
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false

        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun transportScore(network: Network): Int {
        val capabilities = connectivityManager.getNetworkCapabilities(network)
        return when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 30
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 20
            else -> 0
        }
    }

    private fun linkProperties(network: Network): LinkProperties? =
        connectivityManager.getLinkProperties(network)

    private fun bestAddress(properties: LinkProperties, preferHotspot: Boolean): InetAddress? =
        properties.linkAddresses
            .asSequence()
            .map { linkAddress -> linkAddress.address }
            .filter { address ->
                !address.isLoopbackAddress && NetworkAddressPolicy.isAllowed(address)
            }
            .maxByOrNull { address ->
                NetworkAddressPolicy.score(
                    properties.interfaceName.orEmpty(),
                    address,
                    preferHotspot,
                )
            }

    @Suppress("DEPRECATION")
    private fun currentNetworks(): Array<Network> = connectivityManager.allNetworks

    private fun routeAttributes(address: InetAddress, network: Network?): Map<String, Any?> =
        mapOf(
            "network.route_mode" to
                if (network == null) {
                    LocalNetworkRouteMode.ENDPOINT_FALLBACK.name
                } else {
                    LocalNetworkRouteMode.NETWORK_BOUND.name
                },
            "network.id" to network?.let(::networkId),
            "network.transport" to network?.let(::transportName),
            "network.address_family" to addressFamily(address),
        )

    private fun routeAttemptAttributes(
        remoteAddress: InetAddress,
        purpose: String,
        selectedNetwork: Network?,
        activeNetwork: Network?,
        requestedRouteMode: LocalNetworkRouteMode,
    ): Map<String, Any?> =
        mapOf(
            "network.socket_purpose" to purpose,
            "network.address_family" to addressFamily(remoteAddress),
            "network.route_mode_requested" to requestedRouteMode.name,
            "network.selected_present" to (selectedNetwork != null),
            "network.selected_id" to selectedNetwork?.let(::networkId),
            "network.selected_transport" to selectedNetwork?.let(::transportName),
            "network.selected_is_active" to
                (selectedNetwork != null && selectedNetwork == activeNetwork),
            "network.selected_routes_to_endpoint" to
                selectedNetwork?.let { network -> networkRoutesTo(network, remoteAddress) },
            "network.active_present" to (activeNetwork != null),
            "network.active_id" to activeNetwork?.let(::networkId),
            "network.active_transport" to activeNetwork?.let(::transportName),
            "network.active_is_vpn" to (activeNetwork?.let(::isVpnNetwork) == true),
            "network.active_routes_to_endpoint" to
                activeNetwork?.let { network -> networkRoutesTo(network, remoteAddress) },
        )

    private fun LocalNetworkRouteException.diagnosticAttributes(): Map<String, Any?> =
        mapOf(
            "network.failure_reason" to reason.name,
            "network.errno" to errno,
            "network.errno_code" to errnoCode,
        )

    private fun errnoAttributes(error: Throwable): Map<String, Any?> {
        val errno = errnoDetails(error)
        return mapOf(
            "network.errno" to errno?.name,
            "network.errno_code" to errno?.code,
        )
    }

    private fun errnoDetails(error: Throwable): ErrnoDetails? {
        var current: Throwable? = error
        repeat(MAX_CAUSE_DEPTH) {
            val candidate = current ?: return null
            if (candidate is ErrnoException) {
                return ErrnoDetails(
                    name = errnoName(candidate.errno),
                    code = candidate.errno,
                )
            }
            current = candidate.cause
        }
        return null
    }

    private fun errnoName(errno: Int): String =
        when (errno) {
            OsConstants.EPERM -> "EPERM"
            OsConstants.EACCES -> "EACCES"
            else -> "ERRNO_$errno"
        }

    private fun routedAttributes(route: RoutedSocket): Map<String, Any?> =
        route.diagnosticAttributes()

    private fun transportName(network: Network): String {
        val capabilities = connectivityManager.getNetworkCapabilities(network)
        return when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETHERNET"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
            else -> "UNKNOWN"
        }
    }

    private fun networkId(network: Network): String = network.networkHandle.toString(16)

    private fun addressKey(address: InetAddress): String =
        address.hostAddress.orEmpty().substringBefore('%').lowercase()

    private fun addressFamily(address: InetAddress): String =
        when (address) {
            is Inet4Address -> "IPV4"
            is Inet6Address -> "IPV6"
            else -> "UNKNOWN"
        }

    private data class ErrnoDetails(
        val name: String,
        val code: Int,
    )

    private companion object {
        const val TAG = "AndroidLocalNetworkRouter"
        const val MAX_CAUSE_DEPTH = 8
    }
}
