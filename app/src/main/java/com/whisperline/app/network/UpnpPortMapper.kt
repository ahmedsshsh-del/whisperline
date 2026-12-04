package com.whisperline.app.network

import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL

data class UpnpMapping(
    val externalPort: Int,
    val controlUrl: String,
    val serviceType: String,
    val externalIp: String? = null
)

/**
 * Pure-Kotlin UPnP IGD UDP port mapper using SSDP M-SEARCH and SOAP over HttpURLConnection.
 */
object UpnpPortMapper {

    private const val TAG = "UpnpPortMapper"
    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val SSDP_TIMEOUT_MS = 2500
    private const val SSDP_AFTER_FIRST_MS = 400L
    private const val HTTP_TIMEOUT_MS = 2000

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
        "urn:schemas-upnp-org:device:InternetGatewayDevice:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
        "upnp:rootdevice"
    )

    private val SUPPORTED_SERVICE_TYPES = listOf(
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1"
    )

    private val LOCATION_REGEX = Regex("(?im)^LOCATION:\\s*(\\S+)")

    suspend fun mapUdpPort(localIp: String, localPort: Int): UpnpMapping? = withContext(Dispatchers.IO) {
        try {
            val locations = discoverIgdLocations(localIp)
            if (locations.isEmpty()) {
                Log.d(TAG, "No UPnP IGD gateway responded to SSDP M-SEARCH on $localIp")
                return@withContext null
            }

            for (location in locations) {
                val xml = fetchXml(location) ?: continue
                val service = extractWanService(xml, location) ?: continue
                val ok = sendAddPortMapping(
                    controlUrl = service.controlUrl,
                    serviceType = service.serviceType,
                    localIp = localIp,
                    localPort = localPort
                )
                if (ok) {
                    val externalIp = getExternalIpAddress(service.controlUrl, service.serviceType)
                    Log.d(
                        TAG,
                        "UPnP UDP port mapped: $localIp:$localPort -> externalPort=$localPort externalIp=$externalIp via ${service.serviceType}"
                    )
                    return@withContext UpnpMapping(
                        externalPort = localPort,
                        controlUrl = service.controlUrl,
                        serviceType = service.serviceType,
                        externalIp = externalIp
                    )
                }
            }
            Log.w(TAG, "UPnP IGD found but AddPortMapping did not succeed")
            null
        } catch (e: Exception) {
            Log.w(TAG, "UPnP port mapping failed: ${e.message}")
            null
        }
    }

    suspend fun removePortMapping(mapping: UpnpMapping) = withContext(Dispatchers.IO) {
        val soapBody = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:DeletePortMapping xmlns:u="${mapping.serviceType}">
                  <NewRemoteHost></NewRemoteHost>
                  <NewExternalPort>${mapping.externalPort}</NewExternalPort>
                  <NewProtocol>UDP</NewProtocol>
                </u:DeletePortMapping>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        try {
            val code = postSoap(
                controlUrl = mapping.controlUrl,
                soapAction = "${mapping.serviceType}#DeletePortMapping",
                body = soapBody
            )
            Log.d(TAG, "DeletePortMapping externalPort=${mapping.externalPort} HTTP $code")
        } catch (e: Exception) {
            Log.w(TAG, "DeletePortMapping failed: ${e.message}")
        }
    }

    private fun discoverIgdLocations(localIp: String): List<String> {
        val locations = LinkedHashSet<String>()
        DatagramSocket(0, InetAddress.getByName(localIp)).use { socket ->
            socket.soTimeout = SSDP_TIMEOUT_MS
            val group = InetAddress.getByName(SSDP_ADDRESS)

            for (target in SEARCH_TARGETS) {
                val query = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: $target\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)

                try {
                    socket.send(DatagramPacket(query, query.size, group, SSDP_PORT))
                } catch (e: Exception) {
                    Log.w(TAG, "SSDP M-SEARCH send failed for $target: ${e.message}")
                }
            }

            var deadline = System.currentTimeMillis() + SSDP_TIMEOUT_MS
            val buffer = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                socket.soTimeout = remaining
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val response = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val match = LOCATION_REGEX.find(response)
                    val location = match?.groupValues?.getOrNull(1)?.trim()
                    if (!location.isNullOrEmpty()) {
                        val wasEmpty = locations.isEmpty()
                        locations.add(location)
                        if (wasEmpty) {
                            val graceDeadline = System.currentTimeMillis() + SSDP_AFTER_FIRST_MS
                            if (graceDeadline < deadline) {
                                deadline = graceDeadline
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "SSDP receive error: ${e.message}")
                    break
                }
            }
        }
        return locations.toList()
    }

    private fun fetchXml(locationUrl: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(locationUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
            }
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                Log.w(TAG, "IGD XML fetch returned HTTP ${conn.responseCode} for $locationUrl")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "IGD XML fetch failed for $locationUrl: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private data class RawWanService(val serviceType: String, val controlUrl: String)

    private data class WanService(val serviceType: String, val controlUrl: String)

    private fun extractWanService(xml: String, locationUrl: String): WanService? {
        val rawFound = mutableListOf<RawWanService>()
        var urlBase: String? = null
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(StringReader(xml))

            var inService = false
            var currentTag: String? = null
            var serviceType: String? = null
            var controlUrl: String? = null
            val textBuffer = StringBuilder()

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfter(':').orEmpty()
                        textBuffer.setLength(0)
                        if (name.equals("service", ignoreCase = true)) {
                            inService = true
                            serviceType = null
                            controlUrl = null
                            currentTag = null
                        } else if (name.equals("URLBase", ignoreCase = true) || inService) {
                            currentTag = name
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (currentTag != null) {
                            textBuffer.append(parser.text.orEmpty())
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.substringAfter(':').orEmpty()
                        val text = textBuffer.toString().trim()
                        if (name.equals("URLBase", ignoreCase = true) && text.isNotEmpty()) {
                            urlBase = text
                        } else if (inService && name.equals(currentTag, ignoreCase = true) && text.isNotEmpty()) {
                            when {
                                name.equals("serviceType", ignoreCase = true) -> serviceType = text
                                name.equals("controlURL", ignoreCase = true) -> controlUrl = text
                            }
                        }

                        if (name.equals("service", ignoreCase = true)) {
                            val st = serviceType
                            val cu = controlUrl
                            if (!st.isNullOrBlank() && !cu.isNullOrBlank() && isSupportedServiceType(st)) {
                                rawFound.add(RawWanService(st, cu))
                            }
                            inService = false
                            currentTag = null
                        } else if (name.equals(currentTag, ignoreCase = true)) {
                            currentTag = null
                        }
                        textBuffer.setLength(0)
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse IGD XML: ${e.message}")
            return null
        }

        val effectiveBase = urlBase?.takeIf { it.isNotBlank() } ?: locationUrl
        val found = rawFound.mapNotNull { raw ->
            val resolved = resolveUrl(effectiveBase, raw.controlUrl) ?: return@mapNotNull null
            WanService(raw.serviceType, resolved)
        }

        for (preferred in SUPPORTED_SERVICE_TYPES) {
            found.firstOrNull { it.serviceType.equals(preferred, ignoreCase = true) }?.let { return it }
        }
        return found.firstOrNull()
    }

    private fun isSupportedServiceType(serviceType: String): Boolean {
        return SUPPORTED_SERVICE_TYPES.any { serviceType.equals(it, ignoreCase = true) } ||
            serviceType.contains("WANIPConnection:", ignoreCase = true) ||
            serviceType.contains("WANPPPConnection:", ignoreCase = true)
    }

    private fun resolveUrl(baseUrl: String, controlUrl: String): String? {
        return try {
            URI(baseUrl).resolve(controlUrl).toString()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve controlURL '$controlUrl' against '$baseUrl': ${e.message}")
            null
        }
    }

    private fun sendAddPortMapping(
        controlUrl: String,
        serviceType: String,
        localIp: String,
        localPort: Int
    ): Boolean {
        val soapBody = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:AddPortMapping xmlns:u="$serviceType">
                  <NewRemoteHost></NewRemoteHost>
                  <NewExternalPort>$localPort</NewExternalPort>
                  <NewProtocol>UDP</NewProtocol>
                  <NewInternalPort>$localPort</NewInternalPort>
                  <NewInternalClient>$localIp</NewInternalClient>
                  <NewEnabled>1</NewEnabled>
                  <NewPortMappingDescription>WhisperLine</NewPortMappingDescription>
                  <NewLeaseDuration>3600</NewLeaseDuration>
                </u:AddPortMapping>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        return try {
            val code = postSoap(
                controlUrl = controlUrl,
                soapAction = "$serviceType#AddPortMapping",
                body = soapBody
            )
            if (code == HttpURLConnection.HTTP_OK) {
                true
            } else {
                Log.w(TAG, "AddPortMapping returned HTTP $code")
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "AddPortMapping SOAP call failed: ${e.message}")
            false
        }
    }

    private fun getExternalIpAddress(controlUrl: String, serviceType: String): String? {
        val soapBody = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:GetExternalIPAddress xmlns:u="$serviceType" />
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        var conn: HttpURLConnection? = null
        return try {
            val bytes = soapBody.toByteArray(Charsets.UTF_8)
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$serviceType#GetExternalIPAddress\"")
                setFixedLengthStreamingMode(bytes.size)
            }
            conn.outputStream.use { it.write(bytes) }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val responseXml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            extractXmlTagText(responseXml, "NewExternalIPAddress")?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Log.d(TAG, "GetExternalIPAddress failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractXmlTagText(xml: String, targetTag: String): String? {
        return try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(StringReader(xml))
            val textBuffer = StringBuilder()
            var inTarget = false
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfter(':').orEmpty()
                        if (name.equals(targetTag, ignoreCase = true)) {
                            inTarget = true
                            textBuffer.setLength(0)
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inTarget) textBuffer.append(parser.text.orEmpty())
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.substringAfter(':').orEmpty()
                        if (inTarget && name.equals(targetTag, ignoreCase = true)) {
                            return textBuffer.toString().trim()
                        }
                    }
                }
                eventType = parser.next()
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun postSoap(controlUrl: String, soapAction: String, body: String): Int {
        var conn: HttpURLConnection? = null
        return try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
                setFixedLengthStreamingMode(bytes.size)
            }
            conn.outputStream.use { it.write(bytes) }
            conn.responseCode
        } finally {
            conn?.disconnect()
        }
    }
}
