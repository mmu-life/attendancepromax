package io.github.kowx712.mmuautoqr.utils

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

private val HAR_ISO_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .withZone(ZoneOffset.UTC)

internal sealed interface CdpFollowUpAction {
    data class FetchRequestPostData(val requestId: String, val entryId: Long) : CdpFollowUpAction

    data class FetchResponseBody(val requestId: String, val entryId: Long) : CdpFollowUpAction
}

internal data class HarNameValue(
    val name: String,
    val value: String,
)

private data class HarCookie(
    val name: String,
    val value: String,
    val path: String? = null,
    val domain: String? = null,
    val expires: String? = null,
    val httpOnly: Boolean = false,
    val secure: Boolean = false,
)

private data class CdpResourceTiming(
    val requestTime: Double,
    val dnsStart: Double,
    val dnsEnd: Double,
    val connectStart: Double,
    val connectEnd: Double,
    val sslStart: Double,
    val sslEnd: Double,
    val sendStart: Double,
    val sendEnd: Double,
    val receiveHeadersStart: Double,
    val receiveHeadersEnd: Double,
)

private data class PendingResponseExtraInfo(
    val statusCode: Int,
    val headers: List<HarNameValue>,
    val headersText: String?,
)

private data class PendingRequestExtraInfo(
    val headers: List<HarNameValue>,
)

private class HarPageState(
    val id: String,
    val loaderId: String?,
    val startedWallTimeSec: Double,
    val startedMonotonicSec: Double,
    var title: String,
    var onContentLoadMs: Double = -1.0,
    var onLoadMs: Double = -1.0,
)

private class HarEntryState(
    val entryId: Long,
    val requestId: String,
    val loaderId: String?,
    var pageRef: String?,
    var resourceType: String?,
    val startedWallTimeSec: Double,
    val requestTimestampSec: Double,
    val method: String,
    val url: String,
    val requestHeaders: MutableList<HarNameValue>,
    var hasExtraRequestHeaders: Boolean = false,
    var postData: String? = null,
    var hasPostData: Boolean = false,
    var protocol: String = "",
    var status: Int = 0,
    var statusText: String = "",
    val responseHeaders: MutableList<HarNameValue> = mutableListOf(),
    var hasExtraResponseHeaders: Boolean = false,
    var responseHeadersText: String? = null,
    var mimeType: String = "",
    var redirectUrl: String = "",
    var remoteIpAddress: String? = null,
    var connectionId: String? = null,
    var fromDiskCache: Boolean = false,
    var fromServiceWorker: Boolean = false,
    var timing: CdpResourceTiming? = null,
    var responseEncodedDataLength: Long = -1L,
    var finishedEncodedDataLength: Long = -1L,
    var receivedDecodedBodyBytes: Long = 0L,
    var finishedTimestampSec: Double? = null,
    var errorText: String? = null,
    var responseBody: String? = null,
    var responseBodyBase64: Boolean = false,
    var isRedirectHop: Boolean = false,
)

class WebViewHarBuilder(
    private val creatorName: String = "Attendance Pro Max",
    private val creatorVersion: String = "1.0",
) {
    private val lock = Any()
    private val jsonPretty = Json { prettyPrint = false }

    private var nextEntryId = 1L
    private var nextPageIndex = 1

    private val pages = mutableListOf<HarPageState>()
    private val pagesByLoaderId = mutableMapOf<String, HarPageState>()
    private var currentPage: HarPageState? = null

    private val orderedEntries = mutableListOf<HarEntryState>()
    private val entriesById = mutableMapOf<Long, HarEntryState>()
    private val activeEntryByRequestId = mutableMapOf<String, HarEntryState>()
    private val allEntriesByRequestId = mutableMapOf<String, MutableList<HarEntryState>>()

    private val pendingRequestExtraInfo = mutableMapOf<String, ArrayDeque<PendingRequestExtraInfo>>()
    private val pendingResponseExtraInfo = mutableMapOf<String, ArrayDeque<PendingResponseExtraInfo>>()

    fun entryCount(): Int = synchronized(lock) { orderedEntries.size }

    internal fun onCdpEvent(method: String, params: JsonObject): List<CdpFollowUpAction> = synchronized(lock) {
        when (method) {
            "Page.frameNavigated" -> {
                handleFrameNavigated(params)
                emptyList()
            }
            "Page.domContentEventFired" -> {
                handleDomContentEventFired(params)
                emptyList()
            }
            "Page.loadEventFired" -> {
                handleLoadEventFired(params)
                emptyList()
            }
            "Network.requestWillBeSent" -> handleRequestWillBeSent(params)
            "Network.requestWillBeSentExtraInfo" -> {
                handleRequestWillBeSentExtraInfo(params)
                emptyList()
            }
            "Network.responseReceived" -> {
                handleResponseReceived(params)
                emptyList()
            }
            "Network.responseReceivedExtraInfo" -> {
                handleResponseReceivedExtraInfo(params)
                emptyList()
            }
            "Network.dataReceived" -> {
                handleDataReceived(params)
                emptyList()
            }
            "Network.loadingFinished" -> handleLoadingFinished(params)
            "Network.loadingFailed" -> {
                handleLoadingFailed(params)
                emptyList()
            }
            else -> emptyList()
        }
    }

    internal fun attachRequestPostData(entryId: Long, postData: String) = synchronized(lock) {
        val entry = entriesById[entryId] ?: return@synchronized
        entry.postData = postData
        entry.hasPostData = true
    }

    internal fun attachResponseBody(entryId: Long, body: String, base64Encoded: Boolean) = synchronized(lock) {
        val entry = entriesById[entryId] ?: return@synchronized
        entry.responseBody = body
        entry.responseBodyBase64 = base64Encoded
    }

    fun buildHarJson(): String = synchronized(lock) {
        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("version", "1.2")
                put("creator", buildJsonObject {
                    put("name", creatorName)
                    put("version", creatorVersion)
                })
                put("pages", buildJsonArray {
                    pages.forEach { page ->
                        add(buildJsonObject {
                            put("startedDateTime", formatIsoTimestamp(page.startedWallTimeSec))
                            put("id", page.id)
                            put("title", page.title)
                            put("pageTimings", buildJsonObject {
                                put("onContentLoad", page.onContentLoadMs)
                                put("onLoad", page.onLoadMs)
                            })
                        })
                    }
                })
                put("entries", buildJsonArray {
                    orderedEntries.forEach { entry ->
                        add(buildEntryJson(entry))
                    }
                })
            })
        }
        jsonPretty.encodeToString(JsonObject.serializer(), root)
    }

    private fun handleFrameNavigated(params: JsonObject) {
        val frame = params["frame"] as? JsonObject ?: return
        val parentId = frame["parentId"]?.jsonPrimitive?.contentOrNull
        if (!parentId.isNullOrBlank()) {
            return
        }
        val url = frame["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val loaderId = frame["loaderId"]?.jsonPrimitive?.contentOrNull
        val existing = loaderId?.let { pagesByLoaderId[it] } ?: currentPage
        if (existing != null) {
            if (url.isNotBlank()) {
                existing.title = url
            }
        } else if (url.isNotBlank() && url != "about:blank") {
            val nowWall = System.currentTimeMillis() / 1000.0
            registerPage(loaderId = loaderId, wallTimeSec = nowWall, monotonicSec = 0.0, title = url)
        }
    }

    private fun handleDomContentEventFired(params: JsonObject) {
        val ts = params["timestamp"]?.jsonPrimitive?.doubleOrNull ?: return
        val page = currentPage ?: return
        if (page.startedMonotonicSec > 0.0) {
            page.onContentLoadMs = max(0.0, (ts - page.startedMonotonicSec) * 1000.0)
        }
    }

    private fun handleLoadEventFired(params: JsonObject) {
        val ts = params["timestamp"]?.jsonPrimitive?.doubleOrNull ?: return
        val page = currentPage ?: return
        if (page.startedMonotonicSec > 0.0) {
            page.onLoadMs = max(0.0, (ts - page.startedMonotonicSec) * 1000.0)
        }
    }

    private fun handleRequestWillBeSent(params: JsonObject): List<CdpFollowUpAction> {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val loaderId = params["loaderId"]?.jsonPrimitive?.contentOrNull
        val wallTime = params["wallTime"]?.jsonPrimitive?.doubleOrNull
            ?: (System.currentTimeMillis() / 1000.0)
        val timestamp = params["timestamp"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val resourceType = params["type"]?.jsonPrimitive?.contentOrNull
        val requestObj = params["request"] as? JsonObject ?: return emptyList()
        val url = requestObj["url"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val method = requestObj["method"]?.jsonPrimitive?.contentOrNull ?: "GET"

        // If this event includes a redirectResponse, finalize the prior hop for the same requestId first.
        val redirectResponse = params["redirectResponse"] as? JsonObject
        if (redirectResponse != null) {
            val previousEntry = activeEntryByRequestId[requestId]
            if (previousEntry != null) {
                applyResponseMetadata(previousEntry, redirectResponse)
                previousEntry.redirectUrl = url
                previousEntry.finishedTimestampSec = timestamp
                previousEntry.isRedirectHop = true
                applyMatchingPendingResponseExtraInfo(previousEntry)
            }
        }

        // Create a page entry for top-level document navigations.
        val pageRef = if (resourceType == "Document" && loaderId != null && requestId == loaderId && redirectResponse == null) {
            registerPage(
                loaderId = loaderId,
                wallTimeSec = wallTime,
                monotonicSec = timestamp,
                title = url,
            ).id
        } else {
            val page = loaderId?.let { pagesByLoaderId[it] } ?: currentPage
            page?.id ?: run {
                if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                    registerPage(
                        loaderId = loaderId,
                        wallTimeSec = wallTime,
                        monotonicSec = timestamp,
                        title = url,
                    ).id
                } else {
                    null
                }
            }
        }

        val headers = parseHeadersObject(requestObj["headers"] as? JsonObject)
        val postData = extractInlinePostData(requestObj)
        val hasPostData = requestObj["hasPostData"]?.jsonPrimitive?.booleanOrNull == true || postData != null

        val entry = HarEntryState(
            entryId = nextEntryId++,
            requestId = requestId,
            loaderId = loaderId,
            pageRef = pageRef,
            resourceType = resourceType,
            startedWallTimeSec = wallTime,
            requestTimestampSec = timestamp,
            method = method,
            url = url,
            requestHeaders = headers.toMutableList(),
            postData = postData,
            hasPostData = hasPostData,
        )

        orderedEntries.add(entry)
        entriesById[entry.entryId] = entry
        activeEntryByRequestId[requestId] = entry
        allEntriesByRequestId.getOrPut(requestId) { mutableListOf() }.add(entry)

        // Apply any requestWillBeSentExtraInfo that arrived early.
        val queuedExtra = pendingRequestExtraInfo[requestId]?.removeFirstOrNull()
        if (queuedExtra != null) {
            mergeRequestExtraHeaders(entry, queuedExtra.headers)
        }

        val actions = mutableListOf<CdpFollowUpAction>()
        if (hasPostData && postData == null) {
            actions.add(CdpFollowUpAction.FetchRequestPostData(requestId = requestId, entryId = entry.entryId))
        }
        return actions
    }

    private fun handleRequestWillBeSentExtraInfo(params: JsonObject) {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        val headers = parseHeadersObject(params["headers"] as? JsonObject)
        if (headers.isEmpty()) return

        val entry = activeEntryByRequestId[requestId]
        if (entry != null && !entry.hasExtraRequestHeaders) {
            mergeRequestExtraHeaders(entry, headers)
        } else {
            pendingRequestExtraInfo.getOrPut(requestId) { ArrayDeque() }
                .addLast(PendingRequestExtraInfo(headers))
        }
    }

    private fun handleResponseReceived(params: JsonObject) {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        val responseObj = params["response"] as? JsonObject ?: return
        val entry = activeEntryByRequestId[requestId] ?: return

        val resourceType = params["type"]?.jsonPrimitive?.contentOrNull
        if (entry.resourceType == null && resourceType != null) {
            entry.resourceType = resourceType
        }
        applyResponseMetadata(entry, responseObj)
        applyMatchingPendingResponseExtraInfo(entry)
    }

    private fun handleResponseReceivedExtraInfo(params: JsonObject) {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        val statusCode = params["statusCode"]?.jsonPrimitive?.intOrNull ?: 0
        val headers = parseHeadersObject(params["headers"] as? JsonObject)
        val headersText = params["headersText"]?.jsonPrimitive?.contentOrNull

        val candidates = allEntriesByRequestId[requestId].orEmpty()
        val matchingEntry = candidates.firstOrNull { candidate ->
            !candidate.hasExtraResponseHeaders &&
                candidate.status != 0 &&
                (statusCode == 0 || candidate.status == statusCode)
        }
        if (matchingEntry != null) {
            mergeResponseExtraHeaders(matchingEntry, headers, headersText)
        } else {
            pendingResponseExtraInfo.getOrPut(requestId) { ArrayDeque() }
                .addLast(PendingResponseExtraInfo(statusCode, headers, headersText))
        }
    }

    private fun handleDataReceived(params: JsonObject) {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        val dataLength = params["dataLength"]?.jsonPrimitive?.longOrNull ?: 0L
        val entry = activeEntryByRequestId[requestId] ?: return
        if (dataLength > 0L) {
            entry.receivedDecodedBodyBytes += dataLength
        }
    }

    private fun handleLoadingFinished(params: JsonObject): List<CdpFollowUpAction> {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val entry = activeEntryByRequestId[requestId] ?: return emptyList()
        entry.finishedTimestampSec = params["timestamp"]?.jsonPrimitive?.doubleOrNull
        params["encodedDataLength"]?.jsonPrimitive?.longOrNull?.let {
            entry.finishedEncodedDataLength = it
        }
        applyMatchingPendingResponseExtraInfo(entry)

        // Skip fetching response bodies for inline data:/blob: URLs or empty 204/304 responses.
        val isHttpLike = entry.url.startsWith("http://", ignoreCase = true) ||
            entry.url.startsWith("https://", ignoreCase = true)
        if (!isHttpLike || entry.status == 204 || entry.status == 304) {
            return emptyList()
        }
        return listOf(CdpFollowUpAction.FetchResponseBody(requestId = requestId, entryId = entry.entryId))
    }

    private fun handleLoadingFailed(params: JsonObject) {
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        val entry = activeEntryByRequestId[requestId] ?: return
        entry.finishedTimestampSec = params["timestamp"]?.jsonPrimitive?.doubleOrNull
        entry.errorText = params["errorText"]?.jsonPrimitive?.contentOrNull ?: "Request failed"
    }

    private fun registerPage(
        loaderId: String?,
        wallTimeSec: Double,
        monotonicSec: Double,
        title: String,
    ): HarPageState {
        val page = HarPageState(
            id = "page_${nextPageIndex++}",
            loaderId = loaderId,
            startedWallTimeSec = wallTimeSec,
            startedMonotonicSec = monotonicSec,
            title = title,
        )
        pages.add(page)
        if (loaderId != null) {
            pagesByLoaderId[loaderId] = page
        }
        currentPage = page
        return page
    }

    private fun applyResponseMetadata(entry: HarEntryState, responseObj: JsonObject) {
        entry.status = responseObj["status"]?.jsonPrimitive?.intOrNull ?: entry.status
        entry.statusText = responseObj["statusText"]?.jsonPrimitive?.contentOrNull ?: entry.statusText
        entry.mimeType = responseObj["mimeType"]?.jsonPrimitive?.contentOrNull ?: entry.mimeType
        entry.protocol = responseObj["protocol"]?.jsonPrimitive?.contentOrNull ?: entry.protocol
        entry.remoteIpAddress = responseObj["remoteIPAddress"]?.jsonPrimitive?.contentOrNull ?: entry.remoteIpAddress
        entry.connectionId = responseObj["connectionId"]?.jsonPrimitive?.contentOrNull ?: entry.connectionId
        entry.fromDiskCache = responseObj["fromDiskCache"]?.jsonPrimitive?.booleanOrNull ?: entry.fromDiskCache
        entry.fromServiceWorker = responseObj["fromServiceWorker"]?.jsonPrimitive?.booleanOrNull ?: entry.fromServiceWorker
        responseObj["encodedDataLength"]?.jsonPrimitive?.longOrNull?.let {
            entry.responseEncodedDataLength = it
        }
        responseObj["headersText"]?.jsonPrimitive?.contentOrNull?.let {
            if (entry.responseHeadersText == null) {
                entry.responseHeadersText = it
            }
        }
        val headers = parseHeadersObject(responseObj["headers"] as? JsonObject)
        if (!entry.hasExtraResponseHeaders && headers.isNotEmpty()) {
            entry.responseHeaders.clear()
            entry.responseHeaders.addAll(headers)
        } else if (entry.hasExtraResponseHeaders && headers.isNotEmpty()) {
            mergeFallbackHeaders(entry.responseHeaders, headers)
        }

        val timingObj = responseObj["timing"] as? JsonObject
        if (timingObj != null) {
            entry.timing = parseResourceTiming(timingObj)
        }
    }

    private fun applyMatchingPendingResponseExtraInfo(entry: HarEntryState) {
        if (entry.hasExtraResponseHeaders) return
        val queue = pendingResponseExtraInfo[entry.requestId] ?: return
        val matchIndex = queue.indexOfFirst { pending ->
            pending.statusCode == 0 || entry.status == 0 || pending.statusCode == entry.status
        }
        if (matchIndex >= 0) {
            val matched = queue.removeAt(matchIndex)
            mergeResponseExtraHeaders(entry, matched.headers, matched.headersText)
        }
    }

    private fun mergeRequestExtraHeaders(entry: HarEntryState, extraHeaders: List<HarNameValue>) {
        val baseHeaders = entry.requestHeaders.toList()
        entry.requestHeaders.clear()
        entry.requestHeaders.addAll(extraHeaders)
        mergeFallbackHeaders(entry.requestHeaders, baseHeaders)
        entry.hasExtraRequestHeaders = true
    }

    private fun mergeResponseExtraHeaders(
        entry: HarEntryState,
        extraHeaders: List<HarNameValue>,
        headersText: String?,
    ) {
        val baseHeaders = entry.responseHeaders.toList()
        entry.responseHeaders.clear()
        entry.responseHeaders.addAll(extraHeaders)
        mergeFallbackHeaders(entry.responseHeaders, baseHeaders)
        if (!headersText.isNullOrBlank()) {
            entry.responseHeadersText = headersText
        }
        entry.hasExtraResponseHeaders = true
    }

    private fun mergeFallbackHeaders(target: MutableList<HarNameValue>, fallback: List<HarNameValue>) {
        val existingNames = target.map { it.name.lowercase(Locale.US) }.toHashSet()
        for (header in fallback) {
            val lower = header.name.lowercase(Locale.US)
            if (lower !in existingNames) {
                target.add(header)
                existingNames.add(lower)
            }
        }
    }

    private fun buildEntryJson(entry: HarEntryState): JsonObject {
        val httpVersion = formatHttpVersion(entry.protocol)
        val timings = computeTimings(entry)
        val requestCookies = parseRequestCookies(entry.requestHeaders)
        val responseCookies = parseResponseCookies(entry.responseHeaders)
        val queryString = parseQueryString(entry.url)
        val postBodyBytes = entry.postData?.toByteArray(Charsets.UTF_8)?.size ?: 0
        val decodedContentSize = computeDecodedContentSize(entry)
        val responseBodySize = computeEncodedBodySize(entry)
        val responseHeadersSize = entry.responseHeadersText?.toByteArray(Charsets.UTF_8)?.size ?: -1
        val redirectUrl = entry.redirectUrl.ifBlank {
            entry.responseHeaders.firstOrNull { it.name.equals("location", ignoreCase = true) }?.value.orEmpty()
        }

        return buildJsonObject {
            entry.pageRef?.let { put("pageref", it) }
            put("startedDateTime", formatIsoTimestamp(entry.startedWallTimeSec))
            put("time", timings.totalMs)
            put("request", buildJsonObject {
                put("method", entry.method)
                put("url", entry.url)
                put("httpVersion", httpVersion)
                put("cookies", buildJsonArray {
                    requestCookies.forEach { cookie ->
                        add(buildJsonObject {
                            put("name", cookie.name)
                            put("value", cookie.value)
                        })
                    }
                })
                put("headers", buildNameValueArray(entry.requestHeaders))
                put("queryString", buildNameValueArray(queryString))
                entry.postData?.let { text ->
                    val contentType = entry.requestHeaders
                        .firstOrNull { it.name.equals("content-type", ignoreCase = true) }
                        ?.value
                        .orEmpty()
                    put("postData", buildJsonObject {
                        put("mimeType", contentType)
                        put("text", text)
                        if (contentType.startsWith("application/x-www-form-urlencoded", ignoreCase = true)) {
                            put("params", buildNameValueArray(parseFormUrlEncoded(text)))
                        }
                    })
                }
                put("headersSize", -1)
                put("bodySize", postBodyBytes)
            })
            put("response", buildJsonObject {
                put("status", entry.status)
                put("statusText", entry.statusText)
                put("httpVersion", httpVersion)
                put("cookies", buildJsonArray {
                    responseCookies.forEach { cookie ->
                        add(buildJsonObject {
                            put("name", cookie.name)
                            put("value", cookie.value)
                            cookie.path?.let { put("path", it) }
                            cookie.domain?.let { put("domain", it) }
                            cookie.expires?.let { put("expires", it) }
                            put("httpOnly", cookie.httpOnly)
                            put("secure", cookie.secure)
                        })
                    }
                })
                put("headers", buildNameValueArray(entry.responseHeaders))
                put("content", buildJsonObject {
                    put("size", decodedContentSize)
                    put("mimeType", entry.mimeType.ifBlank { "x-unknown" })
                    if (responseBodySize > 0 && decodedContentSize > responseBodySize) {
                        put("compression", decodedContentSize - responseBodySize)
                    }
                    entry.responseBody?.let { bodyText ->
                        put("text", bodyText)
                        if (entry.responseBodyBase64) {
                            put("encoding", "base64")
                        }
                    }
                })
                put("redirectURL", redirectUrl)
                put("headersSize", responseHeadersSize)
                put("bodySize", responseBodySize)
                entry.errorText?.let { put("_error", it) }
            })
            put("cache", buildJsonObject {})
            put("timings", buildJsonObject {
                put("blocked", timings.blockedMs)
                put("dns", timings.dnsMs)
                put("connect", timings.connectMs)
                put("ssl", timings.sslMs)
                put("send", timings.sendMs)
                put("wait", timings.waitMs)
                put("receive", timings.receiveMs)
            })
            entry.remoteIpAddress?.takeIf { it.isNotBlank() }?.let { put("serverIPAddress", it) }
            entry.connectionId?.takeIf { it.isNotBlank() }?.let { put("connection", it) }
            entry.resourceType?.takeIf { it.isNotBlank() }?.let {
                put("_resourceType", it.lowercase(Locale.US))
            }
            if (entry.fromDiskCache) {
                put("_fromCache", "disk")
            } else if (entry.fromServiceWorker) {
                put("_fromCache", "serviceWorker")
            }
        }
    }

    private data class ComputedTimings(
        val blockedMs: Double,
        val dnsMs: Double,
        val connectMs: Double,
        val sslMs: Double,
        val sendMs: Double,
        val waitMs: Double,
        val receiveMs: Double,
        val totalMs: Double,
    )

    private fun computeTimings(entry: HarEntryState): ComputedTimings {
        val timing = entry.timing
        val finishedTs = entry.finishedTimestampSec
        if (timing == null) {
            val elapsed = if (finishedTs != null && finishedTs >= entry.requestTimestampSec) {
                (finishedTs - entry.requestTimestampSec) * 1000.0
            } else {
                0.0
            }
            return ComputedTimings(
                blockedMs = -1.0,
                dnsMs = -1.0,
                connectMs = -1.0,
                sslMs = -1.0,
                sendMs = 0.0,
                waitMs = elapsed,
                receiveMs = 0.0,
                totalMs = elapsed,
            )
        }

        val firstStart = listOf(timing.dnsStart, timing.connectStart, timing.sendStart)
            .firstOrNull { it >= 0.0 }
        val blocked = firstStart ?: -1.0
        val dns = if (timing.dnsStart >= 0.0 && timing.dnsEnd >= timing.dnsStart) {
            timing.dnsEnd - timing.dnsStart
        } else {
            -1.0
        }
        val connect = if (timing.connectStart >= 0.0 && timing.connectEnd >= timing.connectStart) {
            timing.connectEnd - timing.connectStart
        } else {
            -1.0
        }
        val ssl = if (timing.sslStart >= 0.0 && timing.sslEnd >= timing.sslStart) {
            timing.sslEnd - timing.sslStart
        } else {
            -1.0
        }
        val send = if (timing.sendStart >= 0.0 && timing.sendEnd >= timing.sendStart) {
            timing.sendEnd - timing.sendStart
        } else {
            0.0
        }
        val headersEnd = when {
            timing.receiveHeadersEnd >= 0.0 -> timing.receiveHeadersEnd
            timing.receiveHeadersStart >= 0.0 -> timing.receiveHeadersStart
            else -> -1.0
        }
        val wait = if (headersEnd >= 0.0 && timing.sendEnd >= 0.0) {
            max(0.0, headersEnd - timing.sendEnd)
        } else {
            0.0
        }
        val receive = if (finishedTs != null && timing.requestTime > 0.0 && headersEnd >= 0.0) {
            max(0.0, (finishedTs - timing.requestTime) * 1000.0 - headersEnd)
        } else {
            0.0
        }
        // Per HAR 1.2 spec, connect includes ssl, so sum non-negative phases excluding ssl.
        val phaseSum = listOf(blocked, dns, connect, send, wait, receive)
            .filter { it >= 0.0 }
            .sum()
        val total = if (phaseSum > 0.0) {
            phaseSum
        } else if (finishedTs != null && finishedTs >= entry.requestTimestampSec) {
            (finishedTs - entry.requestTimestampSec) * 1000.0
        } else {
            0.0
        }

        return ComputedTimings(
            blockedMs = blocked,
            dnsMs = dns,
            connectMs = connect,
            sslMs = ssl,
            sendMs = send,
            waitMs = wait,
            receiveMs = receive,
            totalMs = total,
        )
    }

    private fun computeDecodedContentSize(entry: HarEntryState): Long {
        val body = entry.responseBody
        if (body != null) {
            val fromBody = if (entry.responseBodyBase64) {
                runCatching { Base64.getDecoder().decode(body).size.toLong() }
                    .getOrElse { body.length.toLong() }
            } else {
                body.toByteArray(Charsets.UTF_8).size.toLong()
            }
            return max(fromBody, entry.receivedDecodedBodyBytes)
        }
        return max(0L, entry.receivedDecodedBodyBytes)
    }

    private fun computeEncodedBodySize(entry: HarEntryState): Long {
        val raw = when {
            entry.finishedEncodedDataLength >= 0L -> entry.finishedEncodedDataLength
            entry.responseEncodedDataLength >= 0L -> entry.responseEncodedDataLength
            else -> -1L
        }
        if (raw < 0L) return -1L
        val headersBytes = entry.responseHeadersText?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
        return if (headersBytes > 0L && raw >= headersBytes) raw - headersBytes else raw
    }

    private fun extractInlinePostData(requestObj: JsonObject): String? {
        val direct = requestObj["postData"]?.jsonPrimitive?.contentOrNull
        if (direct != null) return direct
        val entries = requestObj["postDataEntries"] as? JsonArray ?: return null
        val decoded = StringBuilder()
        var foundAny = false
        for (element in entries) {
            val bytesB64 = (element as? JsonObject)?.get("bytes")?.jsonPrimitive?.contentOrNull ?: continue
            foundAny = true
            val chunk = runCatching {
                String(Base64.getDecoder().decode(bytesB64), Charsets.UTF_8)
            }.getOrDefault(bytesB64)
            decoded.append(chunk)
        }
        return if (foundAny) decoded.toString() else null
    }

    private fun parseHeadersObject(headersObj: JsonObject?): List<HarNameValue> {
        if (headersObj == null) return emptyList()
        val result = mutableListOf<HarNameValue>()
        for ((name, rawValue) in headersObj) {
            val valueStr = (rawValue as? JsonPrimitive)?.contentOrNull ?: continue
            if (valueStr.contains('\n')) {
                valueStr.split('\n').forEach { part ->
                    result.add(HarNameValue(name, part.trimEnd('\r')))
                }
            } else {
                result.add(HarNameValue(name, valueStr))
            }
        }
        return result
    }

    private fun parseResourceTiming(timingObj: JsonObject): CdpResourceTiming {
        return CdpResourceTiming(
            requestTime = timingObj["requestTime"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            dnsStart = timingObj["dnsStart"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            dnsEnd = timingObj["dnsEnd"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            connectStart = timingObj["connectStart"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            connectEnd = timingObj["connectEnd"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            sslStart = timingObj["sslStart"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            sslEnd = timingObj["sslEnd"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            sendStart = timingObj["sendStart"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            sendEnd = timingObj["sendEnd"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            receiveHeadersStart = timingObj["receiveHeadersStart"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
            receiveHeadersEnd = timingObj["receiveHeadersEnd"]?.jsonPrimitive?.doubleOrNull ?: -1.0,
        )
    }

    private fun buildNameValueArray(items: List<HarNameValue>): JsonArray {
        return buildJsonArray {
            items.forEach { item ->
                add(buildJsonObject {
                    put("name", item.name)
                    put("value", item.value)
                })
            }
        }
    }

    private fun formatHttpVersion(protocol: String): String {
        val trimmed = protocol.trim()
        return when {
            trimmed.isEmpty() -> "HTTP/1.1"
            trimmed.equals("http/1.1", ignoreCase = true) -> "HTTP/1.1"
            trimmed.equals("http/1.0", ignoreCase = true) -> "HTTP/1.0"
            trimmed.equals("h2", ignoreCase = true) -> "http/2.0"
            else -> trimmed
        }
    }

    private fun formatIsoTimestamp(wallTimeSec: Double): String {
        val millis = (wallTimeSec * 1000.0).roundToLong()
        return HAR_ISO_FORMATTER.format(Instant.ofEpochMilli(millis))
    }

    private fun parseRequestCookies(headers: List<HarNameValue>): List<HarCookie> {
        val cookies = mutableListOf<HarCookie>()
        headers.filter { it.name.equals("cookie", ignoreCase = true) }.forEach { header ->
            header.value.split(';').forEach { segment ->
                val trimmed = segment.trim()
                if (trimmed.isNotEmpty()) {
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        cookies.add(
                            HarCookie(
                                name = trimmed.substring(0, eq).trim(),
                                value = trimmed.substring(eq + 1).trim(),
                            )
                        )
                    }
                }
            }
        }
        return cookies
    }

    private fun parseResponseCookies(headers: List<HarNameValue>): List<HarCookie> {
        val cookies = mutableListOf<HarCookie>()
        headers.filter { it.name.equals("set-cookie", ignoreCase = true) }.forEach { header ->
            val parts = header.value.split(';')
            val nameValue = parts.firstOrNull()?.trim().orEmpty()
            val eq = nameValue.indexOf('=')
            if (eq <= 0) return@forEach

            var path: String? = null
            var domain: String? = null
            var expires: String? = null
            var httpOnly = false
            var secure = false

            for (i in 1 until parts.size) {
                val attr = parts[i].trim()
                val attrEq = attr.indexOf('=')
                val attrName = (if (attrEq >= 0) attr.substring(0, attrEq) else attr).trim().lowercase(Locale.US)
                val attrVal = if (attrEq >= 0) attr.substring(attrEq + 1).trim() else ""
                when (attrName) {
                    "path" -> path = attrVal
                    "domain" -> domain = attrVal
                    "expires" -> expires = attrVal
                    "httponly" -> httpOnly = true
                    "secure" -> secure = true
                }
            }
            cookies.add(
                HarCookie(
                    name = nameValue.substring(0, eq).trim(),
                    value = nameValue.substring(eq + 1).trim(),
                    path = path,
                    domain = domain,
                    expires = expires,
                    httpOnly = httpOnly,
                    secure = secure,
                )
            )
        }
        return cookies
    }

    private fun parseQueryString(url: String): List<HarNameValue> {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return emptyList()
        val fragmentStart = url.indexOf('#', queryStart + 1)
        val rawQuery = if (fragmentStart >= 0) {
            url.substring(queryStart + 1, fragmentStart)
        } else {
            url.substring(queryStart + 1)
        }
        return parseFormUrlEncoded(rawQuery)
    }

    private fun parseFormUrlEncoded(raw: String): List<HarNameValue> {
        if (raw.isBlank()) return emptyList()
        return raw.split('&').mapNotNull { pair ->
            if (pair.isEmpty()) return@mapNotNull null
            val eq = pair.indexOf('=')
            val rawName = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            HarNameValue(
                name = safeUrlDecode(rawName),
                value = safeUrlDecode(rawValue),
            )
        }
    }

    private fun safeUrlDecode(value: String): String {
        return runCatching {
            URLDecoder.decode(value, Charsets.UTF_8.name())
        }.getOrDefault(value)
    }
}
