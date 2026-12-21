package android.net

import java.net.InetAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

/** JVM 回归替身：只覆盖插件源码编译所需的网络 API。 */
open class ConnectivityManager {
    open val activeNetwork: Network? = null
    open val allNetworks: Array<Network> = emptyArray()
    open fun getNetworkCapabilities(network: Network): NetworkCapabilities? = null
}

open class Network {
    open val socketFactory: SocketFactory get() = SocketFactory.getDefault()

    @Throws(UnknownHostException::class)
    open fun getAllByName(host: String): Array<InetAddress> = InetAddress.getAllByName(host)
}

class NetworkCapabilities(
    private val capabilities: Set<Int> = emptySet(),
    private val transports: Set<Int> = emptySet(),
) {
    fun hasCapability(capability: Int): Boolean = capability in capabilities
    fun hasTransport(transportType: Int): Boolean = transportType in transports

    companion object {
        const val NET_CAPABILITY_INTERNET = 12
        const val NET_CAPABILITY_NOT_VPN = 15
        const val NET_CAPABILITY_VALIDATED = 16
        const val TRANSPORT_CELLULAR = 0
        const val TRANSPORT_WIFI = 1
        const val TRANSPORT_ETHERNET = 3
        const val TRANSPORT_VPN = 4
    }
}
