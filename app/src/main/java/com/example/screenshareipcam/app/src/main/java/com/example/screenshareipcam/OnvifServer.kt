package com.example.screenshareipcam

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import java.io.InputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class OnvifServer(
    private val context: Context,
    private val rtspPort: Int = 8554,
    private val onvifPort: Int = 8080,
    private val audioEnabled: Boolean = true,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val fps: Int = 25,
    private val bitrateKbps: Int = 2000,
    private val snapshotProvider: () -> ByteArray? = { null }
) {
    companion object {
        private const val TAG = "OnvifServer"
        private const val MULTICAST_IP = "239.255.255.250"
        private const val WS_DISCOVERY_PORT = 3702
    }

    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val deviceUuid = UUID.nameUUIDFromBytes("android-screen-ipcam".toByteArray()).toString()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var multicastSocket: MulticastSocket? = null
    private var httpServerSocket: ServerSocket? = null

    fun start() {
        if (running.getAndSet(true)) return

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifiManager.createMulticastLock("OnvifDiscoveryLock").apply {
            setReferenceCounted(true)
            acquire()
        }

        executor.execute { runWsDiscoveryListener() }
        executor.execute { runOnvifHttpServer() }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { multicastSocket?.close() } catch (_: Exception) {}
        try { httpServerSocket?.close() } catch (_: Exception) {}
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
    }

    private fun runWsDiscoveryListener() {
        try {
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(WS_DISCOVERY_PORT))
            }
            multicastSocket = socket

            val group = InetAddress.getByName(MULTICAST_IP)
            val wifiInterface = findActiveIpv4Interface()
            if (wifiInterface != null) {
                socket.joinGroup(InetSocketAddress(group, WS_DISCOVERY_PORT), wifiInterface)
            } else {
                @Suppress("DEPRECATION")
                socket.joinGroup(group)
            }

            Log.i(TAG, "ONVIF WS-Discovery listening on $MULTICAST_IP:$WS_DISCOVERY_PORT")
            val buffer = ByteArray(8192)

            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val payload = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)

                if (payload.contains("Probe") &&
                    (payload.contains("NetworkVideoTransmitter") || payload.contains("Device"))
                ) {
                    val messageId = extractMessageId(payload) ?: "urn:uuid:${UUID.randomUUID()}"
                    val localIp = getLocalIpAddress() ?: continue
                    val responseXml = buildProbeMatchXml(messageId, localIp)
                    val responseBytes = responseXml.toByteArray(StandardCharsets.UTF_8)

                    val reply = DatagramPacket(
                        responseBytes,
                        responseBytes.size,
                        packet.address,
                        packet.port
                    )
                    socket.send(reply)
                    Log.d(TAG, "Sent ONVIF ProbeMatch to ${packet.address.hostAddress}")
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.e(TAG, "WS-Discovery error: ${e.message}")
        }
    }

    private fun runOnvifHttpServer() {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(onvifPort))
            }
            httpServerSocket = server
            Log.i(TAG, "ONVIF + Snapshot HTTP server listening on port $onvifPort")

            while (running.get()) {
                val client = server.accept()
                executor.execute { handleHttpClient(client) }
            }
        } catch (e: Exception) {
            if (running.get()) Log.e(TAG, "ONVIF HTTP server error: ${e.message}")
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 5000
                val input = s.getInputStream()
                val rawRequest = readHttpRequest(input)
                if (rawRequest.isEmpty()) return

                val requestLine = rawRequest.lineSequence().firstOrNull().orEmpty()
                if (requestLine.startsWith("GET ") && requestLine.contains("/snapshot")) {
                    serveSnapshot(s)
                    return
                }

                val localIp = getLocalIpAddress() ?: "127.0.0.1"
                val soapResponse = routeSoapAction(rawRequest, localIp)
                val bodyBytes = soapResponse.toByteArray(StandardCharsets.UTF_8)

                val httpResponse = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/soap+xml; charset=utf-8\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }

                val out = s.getOutputStream()
                out.write(httpResponse.toByteArray(StandardCharsets.UTF_8))
                out.write(bodyBytes)
                out.flush()
            } catch (e: Exception) {
                Log.d(TAG, "HTTP client closed: ${e.message}")
            }
        }
    }

    private fun serveSnapshot(socket: Socket) {
        val jpegBytes = snapshotProvider()
        val out = socket.getOutputStream()

        if (jpegBytes != null && jpegBytes.isNotEmpty()) {
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: image/jpeg\r\n")
                append("Content-Length: ${jpegBytes.size}\r\n")
                append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(StandardCharsets.UTF_8))
            out.write(jpegBytes)
            out.flush()
        } else {
            val unavailable = buildString {
                append("HTTP/1.1 503 Service Unavailable\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(unavailable.toByteArray(StandardCharsets.UTF_8))
            out.flush()
        }
    }

    private fun readHttpRequest(input: InputStream): String {
        val headerBuffer = StringBuilder()
        var curr: Int
        while (input.read().also { curr = it } != -1) {
            headerBuffer.append(curr.toChar())
            if (headerBuffer.endsWith("\r\n\r\n")) break
        }
        val headers = headerBuffer.toString()
        val contentLength = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
            .find(headers)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        if (contentLength <= 0) return headers
        val bodyBytes = ByteArray(contentLength)
        var totalRead = 0
        while (totalRead < contentLength) {
            val read = input.read(bodyBytes, totalRead, contentLength - totalRead)
            if (read == -1) break
            totalRead += read
        }
        return headers + String(bodyBytes, 0, totalRead, StandardCharsets.UTF_8)
    }

    private fun routeSoapAction(request: String, localIp: String): String {
        return when {
            request.contains("GetSystemDateAndTime") -> buildSystemDateAndTimeXml()
            request.contains("GetServiceCapabilities") -> buildMediaServiceCapabilitiesXml()
            request.contains("GetCapabilities") -> buildCapabilitiesXml(localIp)
            request.contains("GetServices") -> buildServicesXml(localIp)
            request.contains("GetDeviceInformation") -> buildDeviceInfoXml()
            request.contains("GetProfiles") -> buildProfilesXml()
            request.contains("GetVideoSources") -> buildVideoSourcesXml()
            request.contains("GetSnapshotUri") -> buildSnapshotUriXml(localIp)
            request.contains("GetStreamUri") -> buildStreamUriXml(localIp)
            else -> buildCapabilitiesXml(localIp)
        }
    }

    private fun extractMessageId(xml: String): String? {
        val regex = Regex("<(?:\\w+:)?MessageID[^>]*>([^<]+)</(?:\\w+:)?MessageID>")
        return regex.find(xml)?.groupValues?.get(1)?.trim()
    }

    private fun buildProbeMatchXml(relatesTo: String, localIp: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing"
                    xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery"
                    xmlns:dn="http://www.onvif.org/ver10/network/wsdl"
                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
          <s:Header>
            <a:MessageID>urn:uuid:${UUID.randomUUID()}</a:MessageID>
            <a:RelatesTo>$relatesTo</a:RelatesTo>
            <a:To>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</a:To>
            <a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</a:Action>
          </s:Header>
          <s:Body>
            <d:ProbeMatches>
              <d:ProbeMatch>
                <a:EndpointReference>
                  <a:Address>urn:uuid:$deviceUuid</a:Address>
                </a:EndpointReference>
                <d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types>
                <d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/Profile/Streaming onvif://www.onvif.org/name/AndroidScreenCam onvif://www.onvif.org/hardware/Android</d:Scopes>
                <d:XAddrs>http://$localIp:$onvifPort/onvif/device_service</d:XAddrs>
                <d:MetadataVersion>1</d:MetadataVersion>
              </d:ProbeMatch>
            </d:ProbeMatches>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildSystemDateAndTimeXml(): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                        xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
                        xmlns:tt="http://www.onvif.org/ver10/schema">
              <s:Body>
                <tds:GetSystemDateAndTimeResponse>
                  <tds:SystemDateAndTime>
                    <tt:DateTimeType>NTP</tt:DateTimeType>
                    <tt:DaylightSavings>false</tt:DaylightSavings>
                    <tt:UTCDateTime>
                      <tt:Time>
                        <tt:Hour>${cal.get(Calendar.HOUR_OF_DAY)}</tt:Hour>
                        <tt:Minute>${cal.get(Calendar.MINUTE)}</tt:Minute>
                        <tt:Second>${cal.get(Calendar.SECOND)}</tt:Second>
                      </tt:Time>
                      <tt:Date>
                        <tt:Year>${cal.get(Calendar.YEAR)}</tt:Year>
                        <tt:Month>${cal.get(Calendar.MONTH) + 1}</tt:Month>
                        <tt:Day>${cal.get(Calendar.DAY_OF_MONTH)}</tt:Day>
                      </tt:Date>
                    </tt:UTCDateTime>
                  </tds:SystemDateAndTime>
                </tds:GetSystemDateAndTimeResponse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    private fun buildMediaServiceCapabilitiesXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:trt="http://www.onvif.org/ver10/media/wsdl">
          <s:Body>
            <trt:GetServiceCapabilitiesResponse>
              <trt:Capabilities SnapshotUri="true" Rotation="false" VideoSourceMode="false" OSD="false">
                <trt:ProfileCapabilities MaximumNumberOfProfiles="1" />
                <trt:StreamingCapabilities RTPMulticast="false" RTP_TCP="true" RTP_RTSP_TCP="true" />
              </trt:Capabilities>
            </trt:GetServiceCapabilitiesResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildCapabilitiesXml(localIp: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
                    xmlns:tt="http://www.onvif.org/ver10/schema">
          <s:Body>
            <tds:GetCapabilitiesResponse>
              <tds:Capabilities>
                <tt:Device>
                  <tt:XAddr>http://$localIp:$onvifPort/onvif/device_service</tt:XAddr>
                </tt:Device>
                <tt:Media>
                  <tt:XAddr>http://$localIp:$onvifPort/onvif/media_service</tt:XAddr>
                  <tt:StreamingCapabilities>
                    <tt:RTPMulticast>false</tt:RTPMulticast>
                    <tt:RTP_TCP>true</tt:RTP_TCP>
                    <tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP>
                  </tt:StreamingCapabilities>
                </tt:Media>
              </tds:Capabilities>
            </tds:GetCapabilitiesResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildServicesXml(localIp: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl"
                    xmlns:tt="http://www.onvif.org/ver10/schema">
          <s:Body>
            <tds:GetServicesResponse>
              <tds:Service>
                <tds:Namespace>http://www.onvif.org/ver10/device/wsdl</tds:Namespace>
                <tds:XAddr>http://$localIp:$onvifPort/onvif/device_service</tds:XAddr>
                <tds:Version><tt:Major>2</tt:Major><tt:Minor>50</tt:Minor></tds:Version>
              </tds:Service>
              <tds:Service>
                <tds:Namespace>http://www.onvif.org/ver10/media/wsdl</tds:Namespace>
                <tds:XAddr>http://$localIp:$onvifPort/onvif/media_service</tt:XAddr>
                <tds:Version><tt:Major>2</tt:Major><tt:Minor>50</tt:Minor></tds:Version>
              </tds:Service>
            </tds:GetServicesResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildDeviceInfoXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
          <s:Body>
            <tds:GetDeviceInformationResponse>
              <tds:Manufacturer>Android</tds:Manufacturer>
              <tds:Model>ScreenIPCam</tds:Model>
              <tds:FirmwareVersion>1.0.0</tds:FirmwareVersion>
              <tds:SerialNumber>$deviceUuid</tds:SerialNumber>
              <tds:HardwareId>AndroidDisplay</tds:HardwareId>
            </tds:GetDeviceInformationResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildVideoSourcesXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:trt="http://www.onvif.org/ver10/media/wsdl"
                    xmlns:tt="http://www.onvif.org/ver10/schema">
          <s:Body>
            <trt:GetVideoSourcesResponse>
              <trt:VideoSources token="VideoSource_1">
                <tt:Framerate>$fps.0</tt:Framerate>
                <tt:Resolution><tt:Width>$videoWidth</tt:Width><tt:Height>$videoHeight</tt:Height></tt:Resolution>
              </trt:VideoSources>
            </trt:GetVideoSourcesResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private fun buildProfilesXml(): String {
        val audioXml = if (audioEnabled) {
            """
                <tt:AudioSourceConfiguration token="ASC_1">
                  <tt:Name>ScreenAudioSource</tt:Name>
                  <tt:UseCount>1</tt:UseCount>
                  <tt:SourceToken>AudioSource_1</tt:SourceToken>
                </tt:AudioSourceConfiguration>
                <tt:AudioEncoderConfiguration token="AEC_1">
                  <tt:Name>AACEncoder</tt:Name>
                  <tt:UseCount>1</tt:UseCount>
                  <tt:Encoding>AAC</tt:Encoding>
                  <tt:Bitrate>128</tt:Bitrate>
                  <tt:SampleRate>44</tt:SampleRate>
                </tt:AudioEncoderConfiguration>
            """.trimIndent()
        } else {
            ""
        }

        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                        xmlns:trt="http://www.onvif.org/ver10/media/wsdl"
                        xmlns:tt="http://www.onvif.org/ver10/schema">
              <s:Body>
                <trt:GetProfilesResponse>
                  <trt:Profiles token="Profile_1" fixed="true">
                    <tt:Name>MainStream</tt:Name>
                    <tt:VideoSourceConfiguration token="VSC_1">
                      <tt:Name>ScreenSource</tt:Name>
                      <tt:UseCount>1</tt:UseCount>
                      <tt:SourceToken>VideoSource_1</tt:SourceToken>
                      <tt:Bounds x="0" y="0" width="$videoWidth" height="$videoHeight" />
                    </tt:VideoSourceConfiguration>
                    <tt:VideoEncoderConfiguration token="VEC_1">
                      <tt:Name>H264Encoder</tt:Name>
                      <tt:UseCount>1</tt:UseCount>
                      <tt:Encoding>H264</tt:Encoding>
                      <tt:Resolution><tt:Width>$videoWidth</tt:Width><tt:Height>$videoHeight</tt:Height></tt:Resolution>
                      <tt:Quality>5.0</tt:Quality>
                      <tt:RateControl>
                        <tt:FrameRateLimit>$fps</tt:FrameRateLimit>
                        <tt:EncodingInterval>1</tt:EncodingInterval>
                        <tt:BitrateLimit>$bitrateKbps</tt:BitrateLimit>
                      </tt:RateControl>
                      <tt:H264><tt:GovLength>${fps * 2}</tt:GovLength><tt:H264Profile>Main</tt:H264Profile></tt:H264>
                    </tt:VideoEncoderConfiguration>
                    $audioXml
                  </trt:Profiles>
                </trt:GetProfilesResponse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    private fun buildSnapshotUriXml(localIp: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                    xmlns:trt="http://www.onvif.org/ver10/media/wsdl"
                    xmlns:tt="http://www.onvif.org/ver10/schema">
          <s:Body>
            <trt:GetSnapshotUriResponse>
              <trt:MediaUri>
                <tt:Uri>http://$localIp:$onvifPort/snaps
