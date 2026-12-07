package com.car.xiaoouscreen.remote

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 车机局域网 IPv4 地址探测工具
 * 优先识别 Wi-Fi (`wlan*`) 与车机热点 (`ap*` / `softap*` / `wlan1`)、以太网 (`eth*`)，
 * 过滤回环地址、链路本地地址与蜂窝移动网络接口，确保手机扫码后可直接访问。
 */
object LanNetworkHelper {

    data class LanIpCandidate(
        val interfaceName: String,
        val ipAddress: String,
        val priority: Int,
        val label: String
    )

    fun discoverLanIps(): List<LanIpCandidate> {
        val candidates = mutableListOf<LanIpCandidate>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                // 跳过蜂窝移动网络、VPN 隧道及虚拟网卡
                if (name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("tun") ||
                    name.startsWith("ppp") ||
                    name.startsWith("dummy") ||
                    name.startsWith("lo")
                ) {
                    continue
                }

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                    val hostAddr = addr.hostAddress ?: continue
                    if (!addr.isSiteLocalAddress) continue

                    val (priority, label) = when {
                        name == "wlan0" || name.startsWith("wl") && !name.contains("ap") -> 10 to "Wi-Fi"
                        name.startsWith("ap") || name.contains("softap") || name == "wlan1" -> 20 to "车机热点"
                        name.startsWith("eth") -> 30 to "有线网卡"
                        name.startsWith("rndis") || name.startsWith("usb") -> 40 to "USB共享"
                        else -> 50 to "局域网"
                    }
                    candidates.add(
                        LanIpCandidate(
                            interfaceName = nif.name,
                            ipAddress = hostAddr,
                            priority = priority,
                            label = label
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return candidates.sortedWith(compareBy<LanIpCandidate> { it.priority }.thenBy { it.interfaceName })
    }
}
