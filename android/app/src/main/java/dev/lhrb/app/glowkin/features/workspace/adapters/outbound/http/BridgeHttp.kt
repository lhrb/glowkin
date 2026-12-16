package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import okio.Buffer
import retrofit2.Call
import retrofit2.Converter
import retrofit2.Invocation
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Streaming
import retrofit2.http.Url
import java.lang.reflect.Type
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal const val DraftAck = "X-Glowkin-Draft-Revision"
internal const val ChatUnread = "X-Glowkin-Pi-Unread"
internal const val DraftFrameLimit = 256 * 1024
private const val JsonType = "application/json"
private val JsonMediaType = JsonType.toMediaType()
private const val NdjsonType = "application/x-ndjson"

private enum class Reply(val mediaType: String, val shape: WireShape? = null, val limit: Long = 0) {
    SNAPSHOT(JsonType, WireShape.SNAPSHOT, 64 * 1024),
    CHAT(JsonType, WireShape.CHAT, 256 * 1024),
    COMMANDS(JsonType, WireShape.COMMANDS, 512 * 1024),
    HISTORY(JsonType, WireShape.HISTORY, 1024 * 1024),
    MODEL_SETTINGS(JsonType, WireShape.MODEL_SETTINGS, 256 * 1024),
    GIT_CHANGES(JsonType, WireShape.GIT_CHANGES, 2 * 1024 * 1024),
    // A folder ID can occupy six bytes per byte of decoded text when JSON-escaped.
    PROJECT_FOLDERS(JsonType, WireShape.PROJECT_FOLDERS, 16 * 1024 * 1024),
    SAVED_CHATS(JsonType, WireShape.SAVED_CHATS, 16 * 1024 * 1024),
    SAVED_OUTCOME(JsonType, WireShape.SAVED_OUTCOME, 16 * 1024),
    TERMINAL("text/plain", limit = 64 * 1024),
    FEED(NdjsonType),
}

@Target(AnnotationTarget.FUNCTION)
private annotation class ReadReply(val value: Reply)

@Target(AnnotationTarget.FUNCTION)
private annotation class GitOperation

internal interface BridgeApi {
    @GET @ReadReply(Reply.SNAPSHOT)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun snapshot(@Url url: HttpUrl): Response<SnapshotDto>

    @POST @ReadReply(Reply.TERMINAL)
    @Headers("Accept: text/plain", "Cache-Control: no-cache, no-store", "X-Glowkin-Terminal: 1")
    suspend fun readTerminal(@Url url: HttpUrl, @Body body: PaneRequest): Response<String>

    @POST
    suspend fun sendTerminalInput(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST @ReadReply(Reply.CHAT)
    @Headers(
        "Accept: application/json", "Cache-Control: no-cache, no-store", "X-Glowkin-Chat-Details: 1",
        "X-Glowkin-Pi-Stop: 1", "X-Glowkin-Chat-Activity: 1",
    )
    suspend fun readChat(@Url url: HttpUrl, @Body body: PaneRequest, @Header(ChatUnread) opening: String?): Response<ChatDto>

    @POST
    suspend fun editDraft(@Url url: HttpUrl, @Body body: PaneRequest, @Header(DraftAck) ack: String?): Response<Unit>

    @POST
    suspend fun sendDraft(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST @ReadReply(Reply.COMMANDS)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun listPiCommands(@Url url: HttpUrl, @Body body: PaneRequest): Response<PiCommandCatalogDto>

    @POST @ReadReply(Reply.HISTORY)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun listPiHistory(@Url url: HttpUrl, @Body body: PaneRequest): Response<PiHistoryDto>

    @POST @ReadReply(Reply.MODEL_SETTINGS)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun piModelSettings(@Url url: HttpUrl, @Body body: PaneRequest): Response<PiModelSettingsDto>

    @POST
    suspend fun navigatePiHistory(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST
    suspend fun runPiCommand(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST
    suspend fun stopPiRun(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST @GitOperation @ReadReply(Reply.GIT_CHANGES)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun readGitChanges(@Url url: HttpUrl, @Body body: PaneRequest): Response<GitChangesDto>

    @POST @GitOperation
    suspend fun commitGitChanges(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST
    suspend fun newPiSession(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST
    suspend fun startAgent(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    @POST @ReadReply(Reply.SAVED_CHATS)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun listSavedChats(@Url url: HttpUrl, @Body body: SavedChatRequestDto): Response<SavedChatListDto>

    @POST @ReadReply(Reply.SAVED_OUTCOME)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun resumeSavedChat(@Url url: HttpUrl, @Body body: SavedChatRequestDto): Response<SavedChatOutcomeDto>

    @POST @ReadReply(Reply.SAVED_OUTCOME)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun savedChatOutcome(@Url url: HttpUrl, @Body body: SavedChatOutcomeRequest): Response<SavedChatOutcomeDto>

    @POST @ReadReply(Reply.PROJECT_FOLDERS)
    @Headers("Accept: application/json", "Cache-Control: no-cache, no-store")
    suspend fun listProjectFolders(@Url url: HttpUrl, @Body body: ProjectFoldersRequest): Response<ProjectFoldersDto>

    @POST
    suspend fun openProject(@Url url: HttpUrl, @Body body: OpenProjectRequest): Response<Unit>

    @POST
    suspend fun closePane(@Url url: HttpUrl, @Body body: ClosePaneRequest): Response<Unit>

    @POST
    suspend fun acknowledgeUnread(@Url url: HttpUrl, @Body body: PaneRequest): Response<Unit>

    // Keep an explicit Call so the owner can cancel while reading the NDJSON body.
    @Streaming @POST @ReadReply(Reply.FEED)
    @Headers("Accept: application/x-ndjson")
    fun draftFeed(@Url url: HttpUrl, @Body body: PaneRequest): Call<ResponseBody>
}

internal class BridgeHttp(timeoutMillis: Int = 3000, exchange: Interceptor? = null) {
    val json = Json { encodeDefaults = false }

    init { require(timeoutMillis > 0) }

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE) // The trusted-network bridge is anonymous.
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .addInterceptor(::applyWirePolicy)
        .apply { exchange?.let(::addInterceptor) }
        .build()

    // Each call supplies an absolute URL from the configured endpoint, including its current port.
    val api: BridgeApi = Retrofit.Builder()
        .baseUrl("http://localhost/")
        .client(client)
        .addConverterFactory(CheckedResponseConverter(json))
        .addConverterFactory(json.asConverterFactory(JsonMediaType))
        .build()
        .create(BridgeApi::class.java)
}

private fun applyWirePolicy(chain: Interceptor.Chain): okhttp3.Response {
    val request = chain.request()
    val body = request.body
    // Preserve fixed-length POSTs without automatic replay, including status-driven follow-ups.
    val outgoing = if (body == null) request else request.newBuilder().method(request.method, object : RequestBody() {
        // The bridge requires the exact media type, without the converter’s charset parameter.
        override fun contentType() = JsonMediaType
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }).build()
    val method = request.tag(Invocation::class.java)?.method()
    val reply = method?.getAnnotation(ReadReply::class.java)?.value
    val exchange = when {
        reply == Reply.SAVED_CHATS || reply == Reply.SAVED_OUTCOME -> chain.withReadTimeout(15, TimeUnit.SECONDS)
        method?.isAnnotationPresent(GitOperation::class.java) == true -> chain.withReadTimeout(10, TimeUnit.SECONDS)
        else -> chain
    }
    val response = exchange.proceed(outgoing)
    if (reply == null || response.code != 200) {
        response.body.discard()
        if (reply?.shape != null && response.isSuccessful) invalidProtocol()
        // Retrofit buffers error responses even for @Streaming methods. Their bodies are not part of this contract.
        return response.newBuilder().body(byteArrayOf().toResponseBody()).build()
    }
    val contentType = response.header("Content-Type")
    val actualType = if (reply == Reply.FEED) contentType else contentType?.substringBefore(';')?.trim()
    if (actualType != reply.mediaType) {
        response.body.discard()
        invalidProtocol()
    }
    return response
}

private fun ResponseBody.discard() {
    // OkHttp normally tries to drain unread HTTP/1 bodies before closing. Do not wait for them.
    if (contentLength() != 0L) source().timeout().deadlineNanoTime(System.nanoTime())
    close()
}

private class CheckedResponseConverter(private val json: Json) : Converter.Factory() {
    override fun responseBodyConverter(type: Type, annotations: Array<Annotation>, retrofit: Retrofit): Converter<ResponseBody, *>? {
        val reply = annotations.filterIsInstance<ReadReply>().singleOrNull()?.value ?: return null
        if (reply == Reply.TERMINAL) return Converter<ResponseBody, String> { response ->
            response.use { it.readBounded(reply.limit).decodeToString(throwOnInvalidSequence = true) }
        }
        val shape = reply.shape ?: return null
        val delegate = retrofit.nextResponseBodyConverter<Any>(this, type, annotations)
        return Converter { response ->
            val bytes = response.use { it.readBounded(reply.limit) }
            val body = bytes.decodeToString(throwOnInvalidSequence = reply != Reply.SNAPSHOT)
            delegate.convert(json.checkWireJson(body, shape).encodeToByteArray().toResponseBody())
        }
    }
}

private fun ResponseBody.readBounded(limit: Long): ByteArray {
    if (contentLength() > limit) invalidProtocol()
    val source = source()
    val buffer = Buffer()
    while (true) {
        val read = source.read(buffer, minOf(8192L, limit + 1 - buffer.size))
        if (read == -1L) return buffer.readByteArray()
        if (buffer.size > limit) invalidProtocol()
    }
}
