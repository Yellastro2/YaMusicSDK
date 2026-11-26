package com.yellastrodev.yamusicsdk.artists

import com.yellastrodev.yamusicsdk.network.YamHttpMethod
import com.yellastrodev.yamusicsdk.network.YamHttpRequest
import com.yellastrodev.yamusicsdk.network.YamError
import com.yellastrodev.yamusicsdk.network.YamResponseDecoder
import com.yellastrodev.yamusicsdk.network.YamResult
import com.yellastrodev.yamusicsdk.network.YamTransport

/** Низкоуровневые операции страницы артиста. */
internal class ArtistApi(
    private val transport: YamTransport,
) {
    suspend fun briefInfo(artistId: Int): YamResult<ArtistBriefInfo> {
        if (artistId <= 0) {
            return YamResult.Failure(
                YamError.InvalidResponse(
                    IllegalArgumentException("artistId должен быть положительным"),
                ),
            )
        }

        return when (
            val response = transport.execute(
                YamHttpRequest(
                    method = YamHttpMethod.GET,
                    path = "/artists/$artistId/brief-info",
                ),
            )
        ) {
            is YamResult.Success -> YamResponseDecoder.decodeResult(
                response.value,
                ArtistBriefInfo.serializer(),
            )
            is YamResult.Failure -> response
        }
    }

    /** Загружает одну страницу полного списка треков артиста. */
    suspend fun tracks(artistId: Int, page: Int, pageSize: Int): YamResult<ArtistTracksPage> {
        if (artistId <= 0 || page < 0 || pageSize <= 0) {
            return YamResult.Failure(
                YamError.InvalidResponse(
                    IllegalArgumentException("Некорректный артист, номер или размер страницы"),
                ),
            )
        }

        return when (
            val response = transport.execute(
                YamHttpRequest(
                    method = YamHttpMethod.GET,
                    path = "/artists/$artistId/tracks",
                    query = mapOf("page" to page.toString(), "page-size" to pageSize.toString()),
                ),
            )
        ) {
            is YamResult.Success -> YamResponseDecoder.decodeResult(
                response.value,
                ArtistTracksPage.serializer(),
            )
            is YamResult.Failure -> response
        }
    }
}
