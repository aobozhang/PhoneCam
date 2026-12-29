package com.aobo.phonecam

import android.util.Log
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Minimal WS-Discovery (SOAP-over-UDP) responder so ONVIF clients can find the device. */
class WsDiscovery(
    private val uuid: String,
    private val xAddr: (ip: String) -> String,
) {
    private var socket: MulticastSocket? = null
    private val messageNumber = AtomicInteger(0)

    @Volatile
    private var running = false

    fun start() {
        running = true
        Thread({
            while (running) {
                var s: MulticastSocket? = null
                try {
                    val group = InetAddress.getByName("239.255.255.250")
                    s = MulticastSocket(null)
                    s.reuseAddress = true
                    s.bind(InetSocketAddress(3702))
                    s.joinGroup(group)
                    s.soTimeout = 5000
                    socket = s
                    val buffer = ByteArray(8192)
                    while (running) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            s.receive(packet)
                        } catch (e: SocketTimeoutException) {
                            continue
                        } catch (e: Exception) {
                            break
                        }
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        if (!text.contains("Probe") || text.contains("ProbeMatches")) continue
                        val reply = buildProbeMatch(text) ?: continue
                        val bytes = reply.toByteArray(Charsets.UTF_8)
                        runCatching {
                            s.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                        }
                    }
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "WS-Discovery failed: ${e.message}")
                } finally {
                    runCatching { s?.close() }
                    socket = null
                }
                if (running) {
                    try {
                        Thread.sleep(3000)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
        }, "ws-discovery").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildProbeMatch(probe: String): String? {
        val ip = Net.localIpv4() ?: return null
        val relatesTo = Regex("<(?:[\\w-]+:)?MessageID[^>]*>([^<]+)<").find(probe)?.groupValues?.get(1)
            ?: "urn:uuid:00000000-0000-0000-0000-000000000000"
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:a=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" " +
            "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" " +
            "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">" +
            "<s:Header>" +
            "<a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</a:Action>" +
            "<a:MessageID>urn:uuid:${java.util.UUID.randomUUID()}</a:MessageID>" +
            "<a:RelatesTo>$relatesTo</a:RelatesTo>" +
            "<a:To>http://schemas.xmlsoap.org/ws/2005/04/discovery/anonymous</a:To>" +
            "<d:AppSequence InstanceId=\"${(System.currentTimeMillis() / 1000).toInt()}\" MessageNumber=\"${messageNumber.incrementAndGet()}\"/>" +
            "</s:Header>" +
            "<s:Body><d:ProbeMatches><d:ProbeMatch>" +
            "<a:EndpointReference><a:Address>urn:uuid:$uuid</a:Address></a:EndpointReference>" +
            "<d:Types>dn:NetworkVideoTransmitter</d:Types>" +
            "<d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/PhoneCam onvif://www.onvif.org/hardware/Android</d:Scopes>" +
            "<d:XAddrs>${xAddr(ip)}</d:XAddrs>" +
            "<d:MetadataVersion>1</d:MetadataVersion>" +
            "</d:ProbeMatch></d:ProbeMatches></s:Body></s:Envelope>"
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
    }

    companion object {
        private const val TAG = "PhoneCam"
    }
}
