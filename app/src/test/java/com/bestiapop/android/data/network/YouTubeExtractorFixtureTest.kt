package com.bestiapop.android.data.network

import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.MockWebServerRule
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.TimeUnit

@Category(MediumTest::class)
class YouTubeExtractorFixtureTest {
    @get:Rule
    val server = MockWebServerRule()

    @Before
    fun setUp() {
        val localBaseUrl = server.url("/").toString()
        YouTubeExtractor.configureForTest(
            http =
                OkHttpClient
                    .Builder()
                    .callTimeout(1, TimeUnit.SECONDS)
                    .build(),
            endpoints =
                YouTubeEndpoints(
                    webBaseUrl = localBaseUrl,
                    googleApiBaseUrl = localBaseUrl,
                ),
        )
    }

    @After
    fun tearDown() {
        YouTubeExtractor.resetTestOverrides()
    }

    @Test
    fun searchFixture_returnsCatalogTrackWithoutLiveNetwork() =
        runBlocking {
            enqueueJson(SEARCH_FIXTURE)

            val tracks = YouTubeExtractor.searchYouTube("anonymous fixture")

            assertEquals(1, tracks.size)
            with(tracks.single()) {
                assertEquals(VIDEO_ID, id)
                assertEquals("Fixture Song", title)
                assertEquals("Fixture Artist", artist)
                assertEquals(203_000L, durationMs)
                assertEquals("https://fixtures.invalid/thumb.jpg", artworkUri)
                assertEquals("YouTube", provider)
            }
            with(server.takeRequest()) {
                assertEquals("POST", method)
                assertEquals("/youtubei/v1/search", requestUrl?.encodedPath)
                assertEquals("3", getHeader("X-YouTube-Client-Name"))
                assertEquals(
                    "anonymous fixture",
                    JSONObject(body.readUtf8()).getString("query"),
                )
            }
        }

    @Test
    fun searchFixture_withExpected_cachesRawHitsAndReRanksOnSubsequentCall() {
        runBlocking {
            enqueueJson(SEARCH_FIXTURE)

            val expected = TrackIdentity(title = "Fixture Song", artist = "Fixture Artist", durationMs = 203_000L)
            val firstCall = YouTubeExtractor.searchYouTube("anonymous fixture", expected)
            assertEquals(1, firstCall.size)
            assertEquals("Fixture Song", firstCall.first().title)

            // Second call with different expected: should use cache without hitting network
            val secondExpected = TrackIdentity(title = "Another Song", artist = "Another Artist")
            val secondCall = YouTubeExtractor.searchYouTube("anonymous fixture", secondExpected)
            assertEquals(1, secondCall.size)

            // Third call with null expected: should also use cache without hitting network
            val thirdCall = YouTubeExtractor.searchYouTube("anonymous fixture")
            assertEquals(1, thirdCall.size)

            // Verify only ONE network request was received by the mock server
            assertEquals(1, server.server.requestCount)
            server.takeRequest()
        }
    }

    @Test
    fun playerFixture_returnsAudioStreamAndProfileUserAgentWithoutLiveNetwork() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""<html>"visitorData":"fixture-visitor"</html>"""),
            )
            enqueueJson(PLAYER_FIXTURE)

            val result = YouTubeExtractor.extractAudioStreamDetailed(VIDEO_ID)

            assertTrue(result is YouTubeExtractResult.Success)
            val stream = (result as YouTubeExtractResult.Success).result
            assertEquals(VIDEO_ID, stream.videoId)
            assertEquals("Fixture Song", stream.title)
            assertEquals("Fixture Artist", stream.artist)
            assertEquals(203_000L, stream.durationMs)
            assertEquals("https://media.invalid/fixture-audio.m4a", stream.audioUrl)
            assertTrue(stream.userAgent.isNotBlank())
            org.junit.Assert.assertFalse(stream.userAgent.endsWith("gzip"))

            with(server.takeRequest()) {
                assertEquals("GET", method)
                assertEquals("/watch", requestUrl?.encodedPath)
                assertEquals(VIDEO_ID, requestUrl?.queryParameter("v"))
            }
            with(server.takeRequest()) {
                assertEquals("POST", method)
                assertEquals("/youtubei/v1/player", requestUrl?.encodedPath)
                assertEquals(VIDEO_ID, JSONObject(body.readUtf8()).getString("videoId"))
            }
        }

    @Test
    fun extractAudioStreamDetailed_fallsBackToNextCandidateVideo_whenFirstCandidateFails() =
        runBlocking {
            // 1. Search response with 2 candidate videos
            enqueueJson(MULTI_CANDIDATE_SEARCH_FIXTURE)

            // 2. Watch request (visitorData cached in extractor for subsequent video requests)
            server.enqueue(MockResponse().setResponseCode(200).setBody("<html>\"visitorData\":\"test-visitor\"</html>"))

            // 3. First candidate player attempts (all 5 clients fail with LOGIN_REQUIRED)
            repeat(AUDIO_CLIENTS_COUNT) {
                enqueueJson(LOGIN_REQUIRED_FIXTURE)
            }

            // 4. Second candidate player attempt (succeeds on first client)
            enqueueJson(PLAYER_FIXTURE)

            val result =
                YouTubeExtractor.extractAudioStreamDetailed(
                    urlOrQuery = "Artist - Song",
                )

            assertTrue(result is YouTubeExtractResult.Success)
            val stream = (result as YouTubeExtractResult.Success).result
            assertEquals("cand2_vid34", stream.videoId)
            assertEquals("https://media.invalid/fixture-audio.m4a", stream.audioUrl)
        }

    @Test
    fun fetchVisitorData_doesNotCacheNegativeFailurePermanently() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(500))
            enqueueJson(PLAYER_FIXTURE)
            val result1 = YouTubeExtractor.extractAudioStreamDetailed(VIDEO_ID)
            assertTrue(result1 is YouTubeExtractResult.Success)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""<html>"visitorData":"recovered-visitor"</html>"""),
            )
            enqueueJson(PLAYER_FIXTURE)

            val result2 = YouTubeExtractor.extractAudioStreamDetailed(VIDEO_ID)
            assertTrue(result2 is YouTubeExtractResult.Success)

            val firstWatch = server.takeRequest()
            assertEquals("GET", firstWatch.method)
            assertEquals("/watch", firstWatch.requestUrl?.encodedPath)

            val firstPlayer = server.takeRequest()
            assertEquals("POST", firstPlayer.method)
            assertEquals("/youtubei/v1/player", firstPlayer.requestUrl?.encodedPath)

            val secondWatch = server.takeRequest()
            assertEquals("GET", secondWatch.method)
            assertEquals("/watch", secondWatch.requestUrl?.encodedPath)

            val secondPlayer = server.takeRequest()
            assertEquals("POST", secondPlayer.method)
            assertEquals("/youtubei/v1/player", secondPlayer.requestUrl?.encodedPath)
        }

    @Test
    fun jsonStreamReader_parsesEscapesAndNestedStructuresCorrectly() {
        val json =
            """
            {
              "str": "Hello \"World\" \\ \/ \b \f \n \r \t \u0041",
              "nested": {
                "arr": [1, "two", {"three": true}],
                "num": 42
              },
              "other": "skip me"
            }
            """.trimIndent()
        val reader = JsonStreamReader(java.io.StringReader(json))
        assertEquals('{'.code, reader.skipWhitespace())
        reader.nextChar()
        assertTrue(reader.hasNext())
        assertEquals("str", reader.readString())
        reader.skipWhitespace()
        assertEquals(':'.code, reader.nextChar())
        val decoded = reader.readString()
        assertEquals("Hello \"World\" \\ / \b \u000C \n \r \t A", decoded)
        assertTrue(reader.hasNext())
        assertEquals("nested", reader.readString())
        reader.skipWhitespace()
        assertEquals(':'.code, reader.nextChar())
        val subtree = reader.readSubtreeJson()
        assertTrue(subtree.startsWith("{"))
        assertTrue(subtree.contains("\"num\": 42"))
        assertTrue(reader.hasNext())
        assertEquals("other", reader.readString())
        reader.skipWhitespace()
        assertEquals(':'.code, reader.nextChar())
        reader.skipValue()
        org.junit.Assert.assertFalse(reader.hasNext())
        reader.close()
    }

    @Test
    fun extractSearchItemObjects_handlesTwoColumnSearchResults() {
        val json =
            """
            {
              "responseContext": {"serviceTrackingParams": []},
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [{
                        "itemSectionRenderer": {
                          "contents": [
                            {"videoRenderer": {"videoId": "vid_col1"}},
                            {"compactVideoRenderer": {"videoId": "vid_col2"}}
                          ]
                        }
                      }]
                    }
                  }
                }
              }
            }
            """.trimIndent()
        val items = mutableListOf<String>()
        extractSearchItemObjects(java.io.StringReader(json)) { obj ->
            val vid =
                obj.optJSONObject("videoRenderer")?.optString("videoId")
                    ?: obj.optJSONObject("compactVideoRenderer")?.optString("videoId")
            if (vid != null) items.add(vid)
        }
        assertEquals(listOf("vid_col1", "vid_col2"), items)
    }

    @Test
    fun extractSearchItemObjects_skipsNonVideoSectionWhenPredicateRejectsItems() {
        val json =
            """
            {
              "responseContext": {"visitorData": "harvested-vd-1"},
              "contents": {
                "sectionListRenderer": {
                  "contents": [
                    {
                      "itemSectionRenderer": {
                        "contents": [
                          {"chipCloudRenderer": {}},
                          {}
                        ]
                      }
                    },
                    {
                      "itemSectionRenderer": {
                        "contents": [
                          {"compactVideoRenderer": {"videoId": "vid_real_1"}}
                        ]
                      }
                    },
                    {
                      "itemSectionRenderer": {
                        "contents": [
                          {"compactVideoRenderer": {"videoId": "vid_later_2"}}
                        ]
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent()
        val items = mutableListOf<String>()
        var capturedVisitor: String? = null
        extractSearchItemObjects(
            reader = java.io.StringReader(json),
            maxItems = 25,
            stopAfterFirstNonEmptySection = true,
            onVisitorData = { capturedVisitor = it },
            itemPredicate = { it.has("compactVideoRenderer") || it.has("videoRenderer") },
        ) { obj ->
            obj.optJSONObject("compactVideoRenderer")?.optString("videoId")?.let(items::add)
        }
        assertEquals("harvested-vd-1", capturedVisitor)
        assertEquals(listOf("vid_real_1"), items)
    }

    @Test
    fun searchWithVisitorData_skipsWatchHtmlFetchOnSubsequentPlayerCall() =
        runBlocking {
            val searchWithVisitor =
                """
                {
                  "responseContext": {"visitorData": "search-harvested-vd"},
                  "contents": {
                    "sectionListRenderer": {
                      "contents": [{
                        "itemSectionRenderer": {
                          "contents": [{
                            "videoRenderer": {
                              "videoId": "$VIDEO_ID",
                              "title": {"runs": [{"text": "Fixture Artist - Fixture Song (Official Audio)"}]},
                              "ownerText": {"runs": [{"text": "Fixture Artist - Topic"}]},
                              "lengthText": {"simpleText": "3:23"}
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
                """
            enqueueJson(searchWithVisitor)
            enqueueJson(PLAYER_FIXTURE)

            val result = YouTubeExtractor.extractAudioStreamDetailed("Fixture Artist Fixture Song")

            assertTrue(result is YouTubeExtractResult.Success)
            assertEquals(2, server.server.requestCount)
            val searchReq = server.takeRequest()
            assertEquals("/youtubei/v1/search", searchReq.requestUrl?.encodedPath)
            assertTrue(searchReq.requestUrl?.queryParameter("\$fields")?.contains("visitorData") == true)
            val playerReq = server.takeRequest()
            assertEquals("/youtubei/v1/player", playerReq.requestUrl?.encodedPath)
            val clientObj = JSONObject(playerReq.body.readUtf8()).getJSONObject("context").getJSONObject("client")
            assertEquals("search-harvested-vd", clientObj.getString("visitorData"))
        }

    private fun enqueueJson(body: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body.trimIndent()),
        )
    }

    private companion object {
        const val VIDEO_ID = "abc123DEF45"
        const val AUDIO_CLIENTS_COUNT = 5

        val LOGIN_REQUIRED_FIXTURE = """
            {
              "playabilityStatus": {
                "status": "LOGIN_REQUIRED",
                "reason": "Inicia sesión para confirmar que no eres un bot"
              }
            }
        """

        val MULTI_CANDIDATE_SEARCH_FIXTURE = """
            {
              "contents": {
                "sectionListRenderer": {
                  "contents": [{
                    "itemSectionRenderer": {
                      "contents": [
                        {
                          "videoRenderer": {
                            "videoId": "cand1_vid12",
                            "title": {"runs": [{"text": "Artist - Song (Official Video)"}]},
                            "ownerText": {"runs": [{"text": "Artist - Topic"}]},
                            "lengthText": {"simpleText": "3:23"}
                          }
                        },
                        {
                          "videoRenderer": {
                            "videoId": "cand2_vid34",
                            "title": {"runs": [{"text": "Artist - Song (Alternative Upload)"}]},
                            "ownerText": {"runs": [{"text": "Alternative Channel"}]},
                            "lengthText": {"simpleText": "3:23"}
                          }
                        }
                      ]
                    }
                  }]
                }
              }
            }
        """

        val SEARCH_FIXTURE = """
            {
              "contents": {
                "sectionListRenderer": {
                  "contents": [{
                    "itemSectionRenderer": {
                      "contents": [{
                        "videoRenderer": {
                          "videoId": "$VIDEO_ID",
                          "title": {"runs": [{"text": "Fixture Artist - Fixture Song (Official Audio)"}]},
                          "ownerText": {"runs": [{"text": "Fixture Artist - Topic"}]},
                          "lengthText": {"simpleText": "3:23"},
                          "thumbnail": {
                            "thumbnails": [{"url": "https://fixtures.invalid/thumb.jpg"}]
                          }
                        }
                      }]
                    }
                  }]
                }
              }
            }
        """

        val PLAYER_FIXTURE = """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {
                "title": "Fixture Artist - Fixture Song (Official Audio)",
                "author": "Fixture Artist - Topic",
                "lengthSeconds": "203",
                "thumbnail": {
                  "thumbnails": [{"url": "https://fixtures.invalid/player-thumb.jpg"}]
                }
              },
              "streamingData": {
                "adaptiveFormats": [{
                  "url": "https://media.invalid/fixture-audio.m4a",
                  "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                  "bitrate": 128000
                }]
              }
            }
        """
    }
}
