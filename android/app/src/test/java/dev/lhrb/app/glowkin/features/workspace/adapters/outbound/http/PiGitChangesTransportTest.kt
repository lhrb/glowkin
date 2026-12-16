package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.*
import java.io.IOException
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class PiGitChangesTransportTest {
    private val target = PiWorkspaceTarget(Endpoint.parse("bridge.test", 8080),
        PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3"), "bridge", "pi")
    private val revision = "a".repeat(64)
    private val identity = """{"sessionId":"${'$'}1","generation":"generation","windowId":"@2","paneId":"%3","instanceId":"pi","bridgeRevision":"bridge"}"""

    @Test fun readsTheReviewAndPostsOnlySelectedPathsAndMessageWithoutReplay() {
        var calls = 0
        val transport = HttpSnapshotTransport(BridgeHttp(exchange = Interceptor { chain ->
            val request = chain.request()
            val body = checkNotNull(request.body)
            val encoded = Buffer().also(body::writeTo).readUtf8()
            assertEquals("POST", request.method)
            assertTrue(body.isOneShot())
            when (++calls) {
                1 -> {
                    assertEquals("/v1/workspace/read-git-changes", request.url.encodedPath)
                    assertEquals(Json.parseToJsonElement(identity), Json.parseToJsonElement(encoded))
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Type", "application/json")
                        .body("""{"worktree":"notes","branch":"main","revision":"$revision","files":[{"path":"a.txt","diffLines":["+a"]},{"path":"b.txt","diffLines":["+b"]}]}""".toResponseBody())
                        .build()
                }
                2 -> {
                    assertEquals("/v1/workspace/commit-git-changes", request.url.encodedPath)
                    val expected = identity.dropLast(1) + ""","revision":"$revision","paths":["a.txt"],"message":"Update"}"""
                    assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(encoded))
                    throw IOException("lost response")
                }
                else -> error("unexpected replay")
            }
        }))
        val pending = PiGitChanges(target).refreshing().afterRefresh(transport.readGitChanges(target))
        val shown = checkNotNull(pending.snapshot)
        assertEquals(listOf("a.txt", "b.txt"), shown.files.map { it.path })
        val drafting = pending.select(shown, setOf("a.txt")).copy(message = "Update")
        val commit = checkNotNull(drafting.commit(shown))
        val result = drafting.committing().afterCommit(transport.commitGitChanges(target, commit))
        assertEquals(GitChangesFailure.UNAVAILABLE, result.commitFailure)
        assertEquals("Update", result.message)
        assertNull(result.commit(shown))
        assertEquals(2, calls)
    }
}
