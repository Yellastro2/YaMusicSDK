package com.yellastrodev.yamusicsdk.artists

import com.yellastrodev.yamusicsdk.network.YamHttpMethod
import com.yellastrodev.yamusicsdk.network.YamHttpRequest
import com.yellastrodev.yamusicsdk.network.YamHttpResponse
import com.yellastrodev.yamusicsdk.network.YamResult
import com.yellastrodev.yamusicsdk.network.YamTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверяет путь, параметры и декодирование запросов каталога артиста. */
class ArtistApiTest {
    @Test
    fun briefInfoUsesEndpointAndDecodesStatsAndPopularTracks() = runBlocking {
        val transport = RecordingTransport(
            """{"result":{"artist":{"id":7,"name":"Artist"},"popularTracks":[{"id":"10","title":"Track","available":true,"artists":[],"albums":[]}],"stats":{"lastMonthListeners":1234,"lastMonthListenersDelta":12}}}""",
        )

        val result = ArtistApi(transport).briefInfo(7)

        assertTrue(result is YamResult.Success)
        val value = (result as YamResult.Success).value
        assertEquals("Artist", value.artist?.name)
        assertEquals(1234L, value.stats?.lastMonthListeners)
        assertEquals("10", value.popularTracks.single().id)
        assertEquals(YamHttpMethod.GET, transport.request?.method)
        assertEquals("/artists/7/brief-info", transport.request?.path)
    }

    /** Проверяет нумерацию страниц в запросе и формат пагинатора в ответе Яндекс Музыки. */
    @Test
    fun tracksUsesRequestedPageAndDecodesPager() = runBlocking {
        val transport = RecordingTransport(
            """{"result":{"tracks":[{"id":"10","title":"Track"}],"pager":{"page":2,"perPage":20,"total":41}}}""",
        )

        val result = ArtistApi(transport).tracks(7, page = 2, pageSize = 20)
        assertTrue(result is YamResult.Success)
        val value = (result as YamResult.Success).value
        assertEquals(listOf("10"), value.tracks.map { it.id })
        assertEquals(ArtistTracksPager(page = 2, perPage = 20, total = 41), value.pager)
        assertEquals(YamHttpMethod.GET, transport.request?.method)
        assertEquals("/artists/7/tracks", transport.request?.path)
        assertEquals(mapOf("page" to "2", "page-size" to "20"), transport.request?.query)
    }

    private class RecordingTransport(private val body: String) : YamTransport {
        var request: YamHttpRequest? = null
        override suspend fun execute(request: YamHttpRequest): YamResult<YamHttpResponse> {
            this.request = request
            return YamResult.Success(YamHttpResponse(200, body))
        }
    }
}
