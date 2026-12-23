package dev.pocketvm.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 当前默认网络的现场事实（诊断用）。
 *
 * 借 iDroid 的做法（只借思想）：网络类问题（更新检查失败、SSH hostfwd 连不上、
 * 客户机没网）往往取决于「当时那台机器怎么联网的」——VPN、私有 DNS 会把
 * 域名解析改道，默认网关能解释 hostfwd 为什么打不通。这些都必须现场读，
 * 读不到写成 unknown，不按「大概是 Wi-Fi」猜。
 */
data class NetworkFacts(
    /** wifi / cellular / ethernet / vpn / none / unknown */
    val transport: String = "unknown",
    val ipv4: String? = null,
    val gateway: String? = null,
    val dns: List<String> = emptyList(),
    /** off / opportunistic / <主机名> / unknown */
    val privateDns: String = "unknown",
    val vpn: Boolean? = null,
)

object NetworkInfo {

    fun pickSiteLocalIpv4(addresses: List<InetAddress>): String? =
        addresses.filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress

    fun localIpv4(context: Context): String? {
        val viaConnectivityManager = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return@runCatching null
            val props = cm.getLinkProperties(network) ?: return@runCatching null
            pickSiteLocalIpv4(props.linkAddresses.map { it.address })
        }.getOrNull()
        if (viaConnectivityManager != null) return viaConnectivityManager
        return localIpv4FromInterfaces()
    }

    /** 旧实现保留为兜底：直接枚举网卡，不依赖默认网络。 */
    fun localIpv4FromInterfaces(): String? = try {
        NetworkInterface.getNetworkInterfaces()
            ?.toList()
            ?.filter { it.isUp && !it.isLoopback }
            ?.flatMap { it.inetAddresses.toList() }
            ?.let { pickSiteLocalIpv4(it) }
    } catch (t: Throwable) {
        null
    }

    /** 诊断快照：VPN/私有 DNS 是解释「域名不通、端口不通」的第一手事实。 */
    fun snapshot(context: Context): NetworkFacts {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkFacts()
        val network = runCatching { cm.activeNetwork }.getOrNull()
            ?: return NetworkFacts(transport = "none")
        val props = runCatching { cm.getLinkProperties(network) }.getOrNull()
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        val transport = when {
            caps == null -> "unknown"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val privateDns = props?.let {
            if (!it.isPrivateDnsActive) {
                "off"
            } else {
                it.privateDnsServerName ?: "opportunistic"
            }
        } ?: "unknown"
        return NetworkFacts(
            transport = transport,
            ipv4 = props?.let { pickSiteLocalIpv4(it.linkAddresses.map { a -> a.address }) },
            gateway = props?.routes
                ?.firstOrNull { it.isDefaultRoute }
                ?.gateway
                ?.hostAddress,
            dns = props?.dnsServers
                ?.mapNotNull { it.hostAddress }
                ?.take(4)
                ?: emptyList(),
            privateDns = privateDns,
            vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        )
    }
}
