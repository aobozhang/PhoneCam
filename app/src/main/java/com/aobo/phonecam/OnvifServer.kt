package com.aobo.phonecam

import android.os.Build
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Minimal ONVIF Profile S: Device + Media services over HTTP/SOAP, plus JPEG snapshot. */
class OnvifServer(
    private val port: Int,
    private val rtspPort: Int,
    private val camera: () -> CameraSource?,
    private val audioEnabled: () -> Boolean = { false },
    private val snapshot: () -> ByteArray? = { camera()?.snapshot(3000) },
) {
    private val serverSocket = ServerSocket()
    private val httpNonce = Digest.newNonce()
    private var discovery: WsDiscovery? = null
    private val serial: String = Build.SERIAL
    private val uuid: String = UUID.nameUUIDFromBytes((Build.FINGERPRINT + ":" + Build.SERIAL).toByteArray()).toString()

    @Volatile
    private var running = false

    fun start() {
        serverSocket.reuseAddress = true
        serverSocket.bind(InetSocketAddress(port))
        running = true
        Thread({ acceptLoop() }, "onvif-http").start()
        discovery = WsDiscovery(uuid) { ip -> "http://$ip:$port/onvif/device_service" }.also { it.start() }
        Log.i(TAG, "ONVIF on port $port")
    }

    fun stop() {
        running = false
        runCatching { serverSocket.close() }
        discovery?.stop()
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                serverSocket.accept()
            } catch (e: Exception) {
                if (running) continue else break
            }
            Thread({ handle(socket) }, "onvif-req").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val requestLine = readLine(input) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var off = 0
            while (off < length) {
                val n = input.read(body, off, length - off)
                if (n < 0) break
                off += n
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            val path = parts.getOrNull(1) ?: "/"

            if (method == "GET" && path.startsWith("/snapshot")) {
                if (!Digest.verify("GET", path, headers["authorization"], httpNonce)) {
                    writeHttp(output, 401, "Unauthorized", "text/plain", "unauthorized".toByteArray(),
                        mapOf("WWW-Authenticate" to Digest.challenge(httpNonce)))
                    return
                }
                val jpeg = snapshot()
                if (jpeg != null) {
                    writeHttp(output, 200, "OK", "image/jpeg", jpeg)
                } else {
                    writeHttp(output, 503, "Service Unavailable", "text/plain", "no frame".toByteArray())
                }
                return
            }

            if (method == "POST") {
                val soap = String(body, Charsets.UTF_8)
                val op = operation(soap)
                if (Auth.enabled && op != "GetSystemDateAndTime" && !wsseAuthorized(soap)) {
                    writeHttp(output, 400, "Bad Request", "application/soap+xml; charset=utf-8",
                        notAuthorizedFault().toByteArray(Charsets.UTF_8))
                    return
                }
                val response = dispatch(soap)
                if (response != null) {
                    writeHttp(output, 200, "OK", "application/soap+xml; charset=utf-8", response.toByteArray(Charsets.UTF_8))
                } else {
                    writeHttp(output, 400, "Bad Request", "application/soap+xml; charset=utf-8", fault().toByteArray(Charsets.UTF_8))
                }
                return
            }
            writeHttp(output, 404, "Not Found", "text/plain", "not found".toByteArray())
        } catch (e: Exception) {
            if (running) Log.w(TAG, "ONVIF request failed: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 16_384) return null
        }
        return sb.toString()
    }

    private fun writeHttp(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.0 ").append(code).append(" ").append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        for ((key, value) in extraHeaders) sb.append(key).append(": ").append(value).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun operation(soap: String): String? =
        Regex("<(?:[\\w-]+:)?Body[^>]*>\\s*<(?:[\\w-]+:)?(\\w+)").find(soap)?.groupValues?.get(1)

    private fun wsseAuthorized(soap: String): Boolean {
        if (!Auth.enabled) return true
        val token = Regex("<(?:[\\w-]+:)?UsernameToken[^>]*>(.*?)</(?:[\\w-]+:)?UsernameToken>", RegexOption.DOT_MATCHES_ALL)
            .find(soap)?.groupValues?.get(1) ?: return false
        val user = Regex("<(?:[\\w-]+:)?Username>([^<]*)</").find(token)?.groupValues?.get(1)?.trim() ?: return false
        if (user != Auth.username) return false
        val passwordMatch = Regex("<(?:[\\w-]+:)?Password([^>]*)>([^<]*)</").find(token) ?: return false
        val typeAttr = passwordMatch.groupValues[1]
        val value = passwordMatch.groupValues[2].trim()
        if (!typeAttr.contains("PasswordDigest")) return value == Auth.password
        val nonceText = Regex("<(?:[\\w-]+:)?Nonce[^>]*>([^<]*)</").find(token)?.groupValues?.get(1)?.trim() ?: return false
        val created = Regex("<(?:[\\w-]+:)?Created[^>]*>([^<]*)</").find(soap)?.groupValues?.get(1) ?: return false
        val nonce = runCatching { android.util.Base64.decode(nonceText, android.util.Base64.DEFAULT) }.getOrNull() ?: return false
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(nonce)
        digest.update(created.toByteArray(Charsets.UTF_8))
        digest.update(Auth.password.toByteArray(Charsets.UTF_8))
        val expected = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
        return expected == value
    }

    private fun notAuthorizedFault(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<env:Envelope xmlns:env=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:ter=\"http://www.onvif.org/ver10/error\">" +
            "<env:Body><env:Fault><env:Code><env:Value>env:Sender</env:Value>" +
            "<env:Subcode><env:Value>ter:NotAuthorized</env:Value></env:Subcode></env:Code>" +
            "<env:Reason><env:Text xml:lang=\"en\">Sender not authorized</env:Text></env:Reason></env:Fault></env:Body></env:Envelope>"

    private fun xmlEscape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun envelope(body: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<env:Envelope xmlns:env=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" " +
            "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
            "xmlns:tt=\"http://www.onvif.org/ver10/schema\">" +
            "<env:Body>$body</env:Body></env:Envelope>"

    private fun fault(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<env:Envelope xmlns:env=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:ter=\"http://www.onvif.org/ver10/error\">" +
            "<env:Body><env:Fault><env:Code><env:Value>env:Sender</env:Value>" +
            "<env:Subcode><env:Value>ter:ActionNotSupported</env:Value></env:Subcode></env:Code>" +
            "<env:Reason><env:Text xml:lang=\"en\">Unknown operation</env:Text></env:Reason></env:Fault></env:Body></env:Envelope>"

    private fun dispatch(soap: String): String? {
        val op = operation(soap) ?: return null
        val ip = Net.localIpv4() ?: "127.0.0.1"
        val deviceUrl = "http://$ip:$port/onvif/device_service"
        val mediaUrl = "http://$ip:$port/onvif/media_service"

        val videoEncoderConfig =
            "<tt:Name>VideoEncoder</tt:Name><tt:UseCount>1</tt:UseCount>" +
                "<tt:Encoding>H264</tt:Encoding>" +
                "<tt:Resolution><tt:Width>${StreamConfig.width}</tt:Width><tt:Height>${StreamConfig.height}</tt:Height></tt:Resolution>" +
                "<tt:Quality>5</tt:Quality>" +
                "<tt:RateControl><tt:FrameRateLimit>${StreamConfig.fps}</tt:FrameRateLimit><tt:EncodingInterval>1</tt:EncodingInterval>" +
                "<tt:BitrateLimit>${StreamConfig.bitrate / 1000}</tt:BitrateLimit></tt:RateControl>" +
                "<tt:H264><tt:GovLength>${StreamConfig.fps}</tt:GovLength><tt:H264Profile>Baseline</tt:H264Profile></tt:H264>" +
                "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address>" +
                "<tt:Port>0</tt:Port><tt:TTL>0</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast>" +
                "<tt:SessionTimeout>PT60S</tt:SessionTimeout>"

        val videoSourceConfig =
            "<tt:Name>VideoSource</tt:Name><tt:UseCount>1</tt:UseCount>" +
                "<tt:SourceToken>VideoSource_1</tt:SourceToken>" +
                "<tt:Bounds x=\"0\" y=\"0\" width=\"${StreamConfig.width}\" height=\"${StreamConfig.height}\"/>"

        val audioSourceConfig =
            "<tt:Name>AudioSource</tt:Name><tt:UseCount>1</tt:UseCount><tt:SourceToken>AudioSource_1</tt:SourceToken>"

        val audioEncoderConfig =
            "<tt:Name>AudioEncoder</tt:Name><tt:UseCount>1</tt:UseCount><tt:Encoding>AAC</tt:Encoding>" +
                "<tt:Bitrate>64</tt:Bitrate><tt:SampleRate>48000</tt:SampleRate>" +
                "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address>" +
                "<tt:Port>0</tt:Port><tt:TTL>0</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast>" +
                "<tt:SessionTimeout>PT60S</tt:SessionTimeout>"

        val withAudio = audioEnabled()

        return when (op) {
            "GetSystemDateAndTime" -> {
                val now = Date()
                val utc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
                val (d, t) = utc.split(" ")
                val (y, mo, da) = d.split("-").map { it.toInt() }
                val (h, mi, s) = t.split(":").map { it.toInt() }
                envelope(
                    "<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime>" +
                        "<tds:DateTimeType>Manual</tds:DateTimeType><tds:DaylightSavings>false</tds:DaylightSavings>" +
                        "<tds:TimeZone><tds:TZ>UTC</tds:TZ></tds:TimeZone>" +
                        "<tds:UTCDateTime><tt:Date><tt:Year>$y</tt:Year><tt:Month>$mo</tt:Month><tt:Day>$da</tt:Day></tt:Date>" +
                        "<tt:Time><tt:Hour>$h</tt:Hour><tt:Minute>$mi</tt:Minute><tt:Second>$s</tt:Second></tt:Time></tds:UTCDateTime>" +
                        "</tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>",
                )
            }
            "GetDeviceInformation" -> envelope(
                "<tds:GetDeviceInformationResponse>" +
                    "<tds:Manufacturer>Aobo</tds:Manufacturer>" +
                    "<tds:Model>${xmlEscape(Build.MODEL)}</tds:Model>" +
                    "<tds:FirmwareVersion>0.1</tds:FirmwareVersion>" +
                    "<tds:SerialNumber>${xmlEscape(serial)}</tds:SerialNumber>" +
                    "<tds:HardwareId>${xmlEscape(Build.HARDWARE)}</tds:HardwareId>" +
                    "</tds:GetDeviceInformationResponse>",
            )
            "GetCapabilities" -> envelope(
                "<tds:GetCapabilitiesResponse><tds:Capabilities>" +
                    "<tds:Device><tt:XAddr>$deviceUrl</tt:XAddr></tds:Device>" +
                    "<tds:Media><tt:XAddr>$mediaUrl</tt:XAddr><tt:StreamingCapabilities>" +
                    "<tt:RTPMulticast>false</tt:RTPMulticast><tt:RTP_TCP>true</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP>" +
                    "</tt:StreamingCapabilities></tds:Media>" +
                    "</tds:Capabilities></tds:GetCapabilitiesResponse>",
            )
            "GetServices" -> envelope(
                "<tds:GetServicesResponse>" +
                    "<tds:Service><tds:Namespace>http://www.onvif.org/ver10/device/wsdl</tds:Namespace><tds:XAddr>$deviceUrl</tds:XAddr>" +
                    "<tds:Version><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tds:Version></tds:Service>" +
                    "<tds:Service><tds:Namespace>http://www.onvif.org/ver10/media/wsdl</tds:Namespace><tds:XAddr>$mediaUrl</tds:XAddr>" +
                    "<tds:Version><tt:Major>2</tt:Major><tt:Minor>60</tt:Minor></tds:Version></tds:Service>" +
                    "</tds:GetServicesResponse>",
            )
            "GetServiceCapabilities" -> if (soap.contains("ver10/media/wsdl") || soap.contains("trt:")) {
                envelope(
                    "<trt:GetServiceCapabilitiesResponse><trt:Capabilities SnapshotUri=\"true\" Rotation=\"false\" " +
                        "VideoSourceMode=\"false\" OSD=\"false\" TemporaryOSDText=\"false\" ExplicitOSDText=\"false\" EXI20=\"false\">" +
                        "<trt:ProfileCapabilities MaximumNumberOfProfiles=\"1\"/>" +
                        "<trt:StreamingCapabilities RTPMulticast=\"false\" RTP_TCP=\"true\" RTP_RTSP_TCP=\"true\"/>" +
                        "</trt:Capabilities></trt:GetServiceCapabilitiesResponse>",
                )
            } else {
                envelope(
                    "<tds:GetServiceCapabilitiesResponse><tds:Capabilities>" +
                        "<tds:Network IPFilter=\"false\" ZeroConfiguration=\"false\" IPVersion6=\"false\" DynDNS=\"false\" " +
                        "Dot11Configuration=\"false\" HostnameFromDHCP=\"false\" NTP=\"false\" DHCPv6=\"false\"/>" +
                        "<tds:Security TLS1.0=\"false\" TLS1.1=\"false\" TLS1.2=\"false\" OnboardKeyGeneration=\"false\" " +
                        "AccessPolicyConfig=\"false\" DefaultAccessPolicy=\"false\" Dot1X=\"false\" RemoteUserHandling=\"false\" " +
                        "X.509Token=\"false\" SAMLToken=\"false\" KerberosToken=\"false\" UsernameToken=\"true\" HttpDigest=\"false\" RELToken=\"false\"/>" +
                        "<tds:System DiscoveryResolve=\"false\" DiscoveryBye=\"false\" RemoteDiscovery=\"false\" SystemBackup=\"false\" " +
                        "SystemLogging=\"false\" FirmwareUpgrade=\"false\" HttpFirmwareUpgrade=\"false\" HttpSystemBackup=\"false\" " +
                        "HttpSystemLogging=\"false\" HttpSupportInformation=\"false\"/>" +
                        "</tds:Capabilities></tds:GetServiceCapabilitiesResponse>",
                )
            }
            "GetProfiles" -> envelope(
                "<trt:GetProfilesResponse><trt:Profiles token=\"profile_1\" fixed=\"true\">" +
                    "<tt:Name>mainStream</tt:Name>" +
                    "<tt:VideoSourceConfiguration token=\"VideoSourceConfig_1\">$videoSourceConfig</tt:VideoSourceConfiguration>" +
                    (if (withAudio) "<tt:AudioSourceConfiguration token=\"AudioSourceConfig_1\">$audioSourceConfig</tt:AudioSourceConfiguration>" else "") +
                    "<tt:VideoEncoderConfiguration token=\"VideoEncoderConfig_1\">$videoEncoderConfig</tt:VideoEncoderConfiguration>" +
                    (if (withAudio) "<tt:AudioEncoderConfiguration token=\"AudioEncoderConfig_1\">$audioEncoderConfig</tt:AudioEncoderConfiguration>" else "") +
                    "</trt:Profiles></trt:GetProfilesResponse>",
            )
            "GetAudioSources" -> if (withAudio) envelope(
                "<trt:GetAudioSourcesResponse><trt:AudioSources token=\"AudioSource_1\">" +
                    "<tt:Channels>1</tt:Channels></trt:AudioSources></trt:GetAudioSourcesResponse>",
            ) else null
            "GetAudioEncoderConfigurations" -> if (withAudio) envelope(
                "<trt:GetAudioEncoderConfigurationsResponse><trt:Configurations token=\"AudioEncoderConfig_1\">" +
                    "$audioEncoderConfig</trt:Configurations></trt:GetAudioEncoderConfigurationsResponse>",
            ) else null
            "GetAudioEncoderConfiguration" -> if (withAudio) envelope(
                "<trt:GetAudioEncoderConfigurationResponse><trt:Configuration token=\"AudioEncoderConfig_1\">" +
                    "$audioEncoderConfig</trt:Configuration></trt:GetAudioEncoderConfigurationResponse>",
            ) else null
            "GetAudioEncoderConfigurationOptions" -> if (withAudio) envelope(
                "<trt:GetAudioEncoderConfigurationOptionsResponse><trt:Options><tt:Options>" +
                    "<tt:Encoding>AAC</tt:Encoding>" +
                    "<tt:BitrateList><tt:Items>64000</tt:Items></tt:BitrateList>" +
                    "<tt:SampleRateList><tt:Items>48000</tt:Items></tt:SampleRateList>" +
                    "</tt:Options></trt:Options></trt:GetAudioEncoderConfigurationOptionsResponse>",
            ) else null
            "GetVideoSources" -> envelope(
                "<trt:GetVideoSourcesResponse><trt:VideoSources token=\"VideoSource_1\">" +
                    "<tt:Framerate>${StreamConfig.fps}</tt:Framerate>" +
                    "<tt:Resolution><tt:Width>${StreamConfig.width}</tt:Width><tt:Height>${StreamConfig.height}</tt:Height></tt:Resolution>" +
                    "</trt:VideoSources></trt:GetVideoSourcesResponse>",
            )
            "GetVideoSourceConfigurations" -> envelope(
                "<trt:GetVideoSourceConfigurationsResponse><trt:Configurations token=\"VideoSourceConfig_1\">" +
                    "$videoSourceConfig</trt:Configurations></trt:GetVideoSourceConfigurationsResponse>",
            )
            "GetVideoSourceConfiguration" -> envelope(
                "<trt:GetVideoSourceConfigurationResponse><trt:Configuration token=\"VideoSourceConfig_1\">" +
                    "$videoSourceConfig</trt:Configuration></trt:GetVideoSourceConfigurationResponse>",
            )
            "GetVideoEncoderConfigurations" -> envelope(
                "<trt:GetVideoEncoderConfigurationsResponse><trt:Configurations token=\"VideoEncoderConfig_1\">" +
                    "$videoEncoderConfig</trt:Configurations></trt:GetVideoEncoderConfigurationsResponse>",
            )
            "GetVideoEncoderConfiguration" -> envelope(
                "<trt:GetVideoEncoderConfigurationResponse><trt:Configuration token=\"VideoEncoderConfig_1\">" +
                    "$videoEncoderConfig</trt:Configuration></trt:GetVideoEncoderConfigurationResponse>",
            )
            "GetVideoEncoderConfigurationOptions", "GetConfigurationOptions" -> envelope(
                "<trt:GetVideoEncoderConfigurationOptionsResponse><trt:Options>" +
                    "<tt:QualityRange><tt:Min>1</tt:Min><tt:Max>6</tt:Max></tt:QualityRange>" +
                    "<tt:H264><tt:ResolutionsAvailable><tt:Width>${StreamConfig.width}</tt:Width><tt:Height>${StreamConfig.height}</tt:Height></tt:ResolutionsAvailable>" +
                    "<tt:FrameRateRange><tt:Min>5</tt:Min><tt:Max>${StreamConfig.fps}</tt:Max></tt:FrameRateRange>" +
                    "<tt:EncodingIntervalRange><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:EncodingIntervalRange>" +
                    "<tt:H264ProfilesSupported>Baseline</tt:H264ProfilesSupported></tt:H264>" +
                    "</trt:Options></trt:GetVideoEncoderConfigurationOptionsResponse>",
            )
            "GetStreamUri" -> envelope(
                "<trt:GetStreamUriResponse><trt:MediaUri>" +
                    "<tt:Uri>rtsp://$ip:$rtspPort/stream1</tt:Uri>" +
                    "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect>" +
                    "<tt:InvalidAfterReboot>false</tt:InvalidAfterReboot>" +
                    "<tt:Timeout>PT0S</tt:Timeout>" +
                    "</trt:MediaUri></trt:GetStreamUriResponse>",
            )
            "GetSnapshotUri" -> envelope(
                "<trt:GetSnapshotUriResponse><trt:MediaUri>" +
                    "<tt:Uri>http://$ip:$port/snapshot.jpg</tt:Uri>" +
                    "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect>" +
                    "<tt:InvalidAfterReboot>false</tt:InvalidAfterReboot>" +
                    "<tt:Timeout>PT0S</tt:Timeout>" +
                    "</trt:MediaUri></trt:GetSnapshotUriResponse>",
            )
            "SetVideoEncoderConfiguration" -> envelope("<trt:SetVideoEncoderConfigurationResponse/>")
            "SetVideoSourceConfiguration" -> envelope("<trt:SetVideoSourceConfigurationResponse/>")
            else -> null
        }
    }

    companion object {
        private const val TAG = "PhoneCam"
    }
}
