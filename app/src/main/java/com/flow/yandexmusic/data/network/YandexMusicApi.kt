package com.flow.yandexmusic.data.network

import com.flow.yandexmusic.domain.model.YMAccountStatus
import com.flow.yandexmusic.domain.model.YMAlbumWithTracks
import com.flow.yandexmusic.domain.model.YMArtistBriefInfo
import com.flow.yandexmusic.domain.model.YMArtistTracksResponse
import com.flow.yandexmusic.domain.model.YMChartResponse
import com.flow.yandexmusic.domain.model.YMDownloadInfo
import com.flow.yandexmusic.domain.model.YMFileInfoPayload
import com.flow.yandexmusic.domain.model.YMLikesLibraryResponse
import com.flow.yandexmusic.domain.model.YMLyricsDownloadResponse
import com.flow.yandexmusic.domain.model.YMPlaylist
import com.flow.yandexmusic.domain.model.YMResponse
import com.flow.yandexmusic.domain.model.YMSearchResponse
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMTrackCreditsResult
import com.flow.yandexmusic.domain.model.YMTrackSupplement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

@Serializable
data class YMSimilarTracksResult(
    @SerialName("similarTracks")
    val similarTracks: List<YMTrack> = emptyList()
)

interface YandexMusicApi {

    @GET("account/status")
    suspend fun getAccountStatus(): Response<ResponseBody>

    @GET("tracks/{trackId}/download-info")
    suspend fun getDownloadInfo(
        @Path("trackId") trackId: String
    ): YMResponse<List<YMDownloadInfo>>

    @GET("get-file-info")
    suspend fun getFileInfo(
        @Query("ts") ts: String,
        @Query("trackId") trackId: String,
        @Query("quality") quality: String,
        @Query("codecs") codecs: String,
        @Query("transports") transports: String,
        @Query("sign") sign: String,
        @Header("X-Yandex-Music-Client") clientHeader: String? = null,
        @Header("Cache-Control") cacheControl: String = "no-cache"
    ): Response<ResponseBody>

    @FormUrlEncoded
    @POST("tracks")
    suspend fun fetchTracks(
        @Field("track-ids") trackIdsCommaSeparated: String
    ): YMResponse<List<YMTrack>>

    @GET("tracks/{trackId}/credits")
    suspend fun fetchTrackCredits(
        @Path("trackId") trackId: String
    ): YMResponse<YMTrackCreditsResult>

    @GET("tracks/{trackId}/supplement")
    suspend fun fetchTrackSupplement(
        @Path("trackId") trackId: String
    ): YMResponse<YMTrackSupplement>

    @GET("tracks/{trackId}/lyrics")
    suspend fun fetchTrackLyricsEnvelope(
        @Path("trackId") trackId: String,
        @Query("format") format: String = "LRC",
        @Query("timeStamp") timeStamp: Long,
        @Query("sign") sign: String,
        @Header("Cache-Control") cacheControl: String = "no-cache"
    ): YMResponse<YMLyricsDownloadResponse>

    @GET("tracks/{trackId}/similar")
    suspend fun fetchSimilarTracks(
        @Path("trackId") trackId: String
    ): YMResponse<YMSimilarTracksResult>

    @GET("users/{uid}/likes/tracks")
    suspend fun fetchLikedTracks(
        @Path("uid") uid: String
    ): YMResponse<YMLikesLibraryResponse>

    @POST("users/{uid}/likes/tracks/add-multiple")
    suspend fun addLikedTracksRaw(
        @Path("uid") uid: String,
        @Body body: RequestBody
    ): Response<ResponseBody>

    @POST("users/{uid}/likes/tracks/remove")
    suspend fun removeLikedTracksRaw(
        @Path("uid") uid: String,
        @Body body: RequestBody
    ): Response<ResponseBody>

    @GET("users/{uid}/playlists/list")
    suspend fun fetchUserPlaylists(
        @Path("uid") uid: String
    ): YMResponse<List<YMPlaylist>>

    @GET("users/{uid}/playlists/{kind}")
    suspend fun fetchPlaylistDetails(
        @Path("uid") uid: String,
        @Path("kind") kind: Int
    ): YMResponse<YMPlaylist>

    @POST("users/{uid}/playlists/create")
    suspend fun createPlaylistRaw(
        @Path("uid") uid: String,
        @Body body: RequestBody
    ): YMResponse<YMPlaylist>

    @FormUrlEncoded
    @POST("users/{uid}/playlists/{kind}/name")
    suspend fun updatePlaylistName(
        @Path("uid") uid: String,
        @Path("kind") kind: Int,
        @Field("value") title: String
    ): YMResponse<YMPlaylist>

    @FormUrlEncoded
    @POST("users/{uid}/playlists/{kind}/description")
    suspend fun updatePlaylistDescription(
        @Path("uid") uid: String,
        @Path("kind") kind: Int,
        @Field("value") description: String
    ): YMResponse<YMPlaylist>

    @FormUrlEncoded
    @POST("users/{uid}/playlists/{kind}/visibility")
    suspend fun updatePlaylistVisibility(
        @Path("uid") uid: String,
        @Path("kind") kind: Int,
        @Field("value") visibility: String
    ): YMResponse<YMPlaylist>

    @POST("users/{uid}/playlists/{kind}/delete")
    suspend fun deletePlaylist(
        @Path("uid") uid: String,
        @Path("kind") kind: Int
    ): Response<ResponseBody>

    @FormUrlEncoded
    @POST("users/{uid}/playlists/{kind}/change-relative")
    suspend fun changePlaylistRelative(
        @Path("uid") uid: String,
        @Path("kind") kind: Int,
        @Field("kind") kindField: String,
        @Field("diff") diffJson: String,
        @Field("revision") revision: String
    ): Response<ResponseBody>

    @FormUrlEncoded
    @POST("users/{uid}/playlists/{kind}/change")
    suspend fun changePlaylistLegacy(
        @Path("uid") uid: String,
        @Path("kind") kind: Int,
        @Field("kind") kindField: String,
        @Field("diff") diffJson: String,
        @Field("revision") revision: String
    ): Response<ResponseBody>

    @GET("artists/{artistId}/tracks")
    suspend fun fetchArtistTracks(
        @Path("artistId") artistId: String,
        @Query("page") page: Int,
        @Query("page-size") pageSize: Int
    ): YMResponse<YMArtistTracksResponse>

    @GET("artists/{artistId}/brief-info")
    suspend fun fetchArtistBriefInfo(
        @Path("artistId") artistId: String
    ): YMResponse<YMArtistBriefInfo>

    @GET("albums/{albumId}/with-tracks")
    suspend fun fetchAlbumWithTracks(
        @Path("albumId") albumId: String
    ): YMResponse<YMAlbumWithTracks>

    @GET("landing3/chart")
    suspend fun fetchChart(): YMResponse<YMChartResponse>

    @GET("search")
    suspend fun search(
        @Query("text") text: String,
        @Query("type") type: String,
        @Query("page") page: Int,
        @Query("nocorrect") noCorrect: String = "false"
    ): YMResponse<YMSearchResponse>
}
