package io.github.kowx712.mmuautoqr.utils

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val HAR_RECORDER_LOG_TAG = "WebViewHarRecorder"
private const val DEVTOOLS_SOCKET_PREFIX = "webview_devtools_remote_"
private const val CDP_MAX_TOTAL_BUFFER_SIZE = 50 * 1024 * 1024
private const val CDP_MAX_RESOURCE_BUFFER_SIZE = 10 * 1024 * 1024
private const val CDP_MAX_POST_DATA_SIZE = 1 * 1024 * 1024

internal data class CdpTargetInfo(
    val id: String,
    val type: String,
    val url: String,
    val webSocketPath: String,
    val attached: Boolean,
)

internal fun selectWebViewCdpTarget(targetsJson: String): CdpTargetInfo? {
    val parsed = runCatching { Json.parseToJsonElement(targetsJson) }.getOrNull() as? JsonArray
        ?: return null

    val pageTargets = parsed.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (type != "page") return@mapNotNull null

        val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val wsUrl = obj["webSocketDebuggerUrl"]?.jsonPrimitive?.contentOrNull
        val wsPath = extractWebSocketPath(wsUrl, id) ?: return@mapNotNull null
        val description = obj["description"]?.jsonPrimitive?.contentOrNull
        val attached = parseTargetAttachedFlag(description)
        CdpTargetInfo(
            id = id,
            type = type,
            url = url,
            webSocketPath = wsPath,
            attached = attached,
        )
    }

    if (pageTargets.isEmpty()) return null

    return pageTargets.firstOrNull { !it.attached && it.url == "about:blank" }
        ?: pageTargets.firstOrNull { !it.attached }
        ?: pageTargets.first()
}

internal fun extractWebSocketPath(webSocketDebuggerUrl: String?, fallbackId: String): String? {
    if (!webSocketDebuggerUrl.isNullOrBlank()) {
        val parsedPath = runCatching { URI(webSocketDebuggerUrl).rawPath }.getOrNull()
        if (!parsedPath.isNullOrBlank()) {
            return parsedPath
        }
        val marker = "/devtools/"
        val idx = webSocketDebuggerUrl.indexOf(marker)
        if (idx >= 0) {
            return webSocketDebuggerUrl.substring(idx)
        }
    }
    return fallbackId.takeIf { it.isNotBlank() }?.let { "/devtools/page/$it" }
}

private fun parseTargetAttachedFlag(description: String?): Boolean {
    if (description.isNullOrBlank()) return false
    val descObj = runCatching { Json.parseToJsonElement(description) }.getOrNull() as? JsonObject
        ?: return false
    return descObj["attached"]?.jsonPrimitive?.booleanOrNull == true
}

class WebViewCdpHarRecorder(
    private val snapshotStore: WebViewHtmlSnapshotStore,
    private val initialUrl: String?,
    creatorName: String = "Attendance Pro Max",
    creatorVersion: String = "1.0",
) {
    private sealed interface PendingCommand {
        data object NetworkEnable : PendingCommand

        data class GetResponseBody(val entryId: Long) : PendingCommand

        data class GetRequestPostData(val entryId: Long) : PendingCommand
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val harBuilder = WebViewHarBuilder(
        creatorName = creatorName,
        creatorVersion = creatorVersion,
    )
    private val commandIdGenerator = AtomicInteger(1)
    private val pendingCommands = ConcurrentHashMap<Int, PendingCommand>()
    private val inFlightFetches = AtomicInteger(0)
    private val pendingFetchLock = ReentrantLock()
    private val pendingFetchCondition = pendingFetchLock.newCondition()

    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val transportDisconnected = AtomicBoolean(false)
    private val readyLatch = CountDownLatch(1)
    private val saveLock = Any()

    @Volatile
    private var sessionHarFile: File? = null

    @Volatile
    private var wsConnection: CdpWebSocketConnection? = null

    @Volatile
    private var localSocket: LocalSocket? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return

        Thread({
            runRecorderLoop()
        }, "WebViewCdpHarRecorder").apply {
            isDaemon = true
            start()
        }
    }

    fun awaitReady(timeoutMs: Long = 2500L): Boolean {
        return runCatching {
            readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    fun saveSnapshotAsync(waitForPendingBodiesMs: Long = 250L) {
        Thread({
            runCatching {
                waitForPendingFetches(waitForPendingBodiesMs)
                saveHarIfNonEmpty()
            }.onFailure { error ->
                Log.w(HAR_RECORDER_LOG_TAG, "Failed to save HAR snapshot", error)
            }
        }, "WebViewHarSnapshotSave").start()
    }

    fun stopAndSaveAsync(waitForPendingBodiesMs: Long = 500L) {
        if (!stopping.compareAndSet(false, true)) return

        Thread({
            try {
                waitForPendingFetches(waitForPendingBodiesMs)
                saveHarIfNonEmpty()
            } catch (error: Throwable) {
                Log.w(HAR_RECORDER_LOG_TAG, "Failed to finalize HAR recording", error)
            } finally {
                closed.set(true)
                closeTransport()
                readyLatch.countDown()
            }
        }, "WebViewHarRecorderStop").start()
    }

    private fun runRecorderLoop() {
        val socketName = "$DEVTOOLS_SOCKET_PREFIX${Process.myPid()}"
        try {
            val target = discoverTargetWithRetry(socketName, timeoutMs = 2500L)
            if (target == null) {
                Log.w(HAR_RECORDER_LOG_TAG, "Timed out waiting for WebView DevTools target on @$socketName")
                readyLatch.countDown()
                return
            }

            if (stopping.get() || closed.get()) {
                readyLatch.countDown()
                return
            }

            val socket = LocalSocket()
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 2000
            localSocket = socket

            val connection = CdpWebSocketConnection.connect(
                inputStream = socket.inputStream,
                outputStream = socket.outputStream,
                wsPath = target.webSocketPath,
                onCloseTransport = {
                    try {
                        socket.close()
                    } catch (_: Exception) {}
                },
            )
            socket.soTimeout = 0
            wsConnection = connection

            sendCdpCommand(
                method = "Network.enable",
                params = buildJsonObject {
                    put("maxTotalBufferSize", CDP_MAX_TOTAL_BUFFER_SIZE)
                    put("maxResourceBufferSize", CDP_MAX_RESOURCE_BUFFER_SIZE)
                    put("maxPostDataSize", CDP_MAX_POST_DATA_SIZE)
                },
                tracking = PendingCommand.NetworkEnable,
            )
            sendCdpCommand(method = "Page.enable")

            while (!closed.get()) {
                val messageText = connection.readNextTextMessage() ?: break
                handleCdpMessage(messageText)
            }
        } catch (error: Throwable) {
            if (!stopping.get() && !closed.get()) {
                Log.w(HAR_RECORDER_LOG_TAG, "CDP HAR recorder loop stopped with error", error)
            }
        } finally {
            transportDisconnected.set(true)
            pendingFetchLock.withLock {
                pendingFetchCondition.signalAll()
            }
            readyLatch.countDown()
            closeTransport()
        }
    }

    private fun discoverTargetWithRetry(socketName: String, timeoutMs: Long): CdpTargetInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (!stopping.get() && !closed.get() && System.currentTimeMillis() < deadline) {
            val result = runCatching { queryDevToolsTarget(socketName) }
            val target = result.getOrNull()
            if (target != null) {
                return target
            }
            result.exceptionOrNull()?.let { lastError = it }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                return null
            }
        }
        if (lastError != null && !stopping.get() && !closed.get()) {
            Log.w(HAR_RECORDER_LOG_TAG, "Last error discovering WebView DevTools target on @$socketName", lastError)
        }
        return null
    }

    private fun queryDevToolsTarget(socketName: String): CdpTargetInfo? {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 1000
            val response = CdpHttpWire.get(
                inputStream = socket.inputStream,
                outputStream = socket.outputStream,
                path = "/json/list",
            )
            if (response.statusCode != 200) return null
            selectWebViewCdpTarget(String(response.body, Charsets.UTF_8))
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {}
        }
    }

    private fun handleCdpMessage(rawJson: String) {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: return

        val responseId = root["id"]?.jsonPrimitive?.intOrNull
        if (responseId != null) {
            handleCdpCommandResponse(responseId, root)
            return
        }

        val method = root["method"]?.jsonPrimitive?.contentOrNull ?: return
        val params = root["params"] as? JsonObject ?: return
        val followUps = harBuilder.onCdpEvent(method, params)
        followUps.forEach { action ->
            when (action) {
                is CdpFollowUpAction.FetchRequestPostData -> {
                    inFlightFetches.incrementAndGet()
                    val sent = sendCdpCommand(
                        method = "Network.getRequestPostData",
                        params = buildJsonObject { put("requestId", action.requestId) },
                        tracking = PendingCommand.GetRequestPostData(action.entryId),
                    )
                    if (!sent) {
                        decrementInFlightFetches()
                    }
                }
                is CdpFollowUpAction.FetchResponseBody -> {
                    inFlightFetches.incrementAndGet()
                    val sent = sendCdpCommand(
                        method = "Network.getResponseBody",
                        params = buildJsonObject { put("requestId", action.requestId) },
                        tracking = PendingCommand.GetResponseBody(action.entryId),
                    )
                    if (!sent) {
                        decrementInFlightFetches()
                    }
                }
            }
        }
    }

    private fun handleCdpCommandResponse(commandId: Int, root: JsonObject) {
        val pending = pendingCommands.remove(commandId) ?: return
        when (pending) {
            PendingCommand.NetworkEnable -> {
                readyLatch.countDown()
            }
            is PendingCommand.GetResponseBody -> {
                val result = root["result"] as? JsonObject
                if (result != null) {
                    val body = result["body"]?.jsonPrimitive?.contentOrNull
                    val base64Encoded = result["base64Encoded"]?.jsonPrimitive?.booleanOrNull == true
                    if (body != null) {
                        harBuilder.attachResponseBody(pending.entryId, body, base64Encoded)
                    }
                }
                decrementInFlightFetches()
            }
            is PendingCommand.GetRequestPostData -> {
                val result = root["result"] as? JsonObject
                val postData = result?.get("postData")?.jsonPrimitive?.contentOrNull
                if (postData != null) {
                    harBuilder.attachRequestPostData(pending.entryId, postData)
                }
                decrementInFlightFetches()
            }
        }
    }

    private fun sendCdpCommand(
        method: String,
        params: JsonObject? = null,
        tracking: PendingCommand? = null,
    ): Boolean {
        val connection = wsConnection ?: return false
        val id = commandIdGenerator.getAndIncrement()
        if (tracking != null) {
            pendingCommands[id] = tracking
        }
        val payload = buildJsonObject {
            put("id", id)
            put("method", method)
            if (params != null) {
                put("params", params)
            }
        }
        return try {
            connection.sendText(json.encodeToString(JsonObject.serializer(), payload))
            true
        } catch (error: IOException) {
            pendingCommands.remove(id)
            if (!stopping.get() && !closed.get()) {
                Log.w(HAR_RECORDER_LOG_TAG, "Failed to send CDP command $method", error)
            }
            false
        }
    }

    private fun decrementInFlightFetches() {
        val remaining = inFlightFetches.decrementAndGet()
        if (remaining <= 0) {
            pendingFetchLock.withLock {
                pendingFetchCondition.signalAll()
            }
        }
    }

    private fun waitForPendingFetches(timeoutMs: Long) {
        if (timeoutMs <= 0L) return
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        pendingFetchLock.withLock {
            while (inFlightFetches.get() > 0 && !transportDisconnected.get() && remainingNanos > 0L) {
                try {
                    remainingNanos = pendingFetchCondition.awaitNanos(remainingNanos)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun saveHarIfNonEmpty() {
        synchronized(saveLock) {
            if (harBuilder.entryCount() == 0) return
            val targetFile = sessionHarFile ?: snapshotStore.createHarFile(initialUrl).also {
                sessionHarFile = it
            }
            val harJson = harBuilder.buildHarJson()
            snapshotStore.saveHar(targetFile, harJson)
        }
    }

    private fun closeTransport() {
        val conn = wsConnection
        wsConnection = null
        try {
            conn?.close()
        } catch (_: Exception) {}

        val sock = localSocket
        localSocket = null
        try {
            sock?.shutdownInput()
        } catch (_: Exception) {}
        try {
            sock?.close()
        } catch (_: Exception) {}
    }
}
