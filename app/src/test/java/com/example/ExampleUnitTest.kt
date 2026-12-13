package com.example

import com.example.data.media.MediaPlatformParser
import com.example.data.parser.ChatGptShareParser
import com.example.data.parser.MarkdownBlockParser
import com.example.domain.model.AiProvider
import com.example.domain.model.ContentBlock
import com.example.domain.model.MediaFormatType
import com.example.domain.model.MediaPlatform
import com.example.domain.model.SpeakerRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun `extractValidShareUrl and detectProvider support multiple AI platforms`() {
        val cases = listOf(
            "Check this chat! https://chatgpt.com/share/6741f9ab-1234-8000-abcd-ef0123456789." to AiProvider.CHATGPT,
            "https://chatgpt.com/share/e/6741f9ab-1234-8000-abcd-ef0123456789" to AiProvider.CHATGPT,
            "https://chatgpt.com/share/6b104c09-d8a8-83ec-b06e-4d4317f54002?ogimg=plain" to AiProvider.CHATGPT,
            "https://claude.ai/share/4f8e1a2b-9c3d-4e5f-8a1b-2c3d4e5f6a7b" to AiProvider.CLAUDE,
            "https://gemini.google.com/share/abc123def456" to AiProvider.GEMINI,
            "https://g.co/gemini/share/xyz987" to AiProvider.GEMINI,
            "https://www.perplexity.ai/search/quantum-computing-summary-1234abcd" to AiProvider.PERPLEXITY,
            "https://grok.com/share/b8c9d0e1f2a3" to AiProvider.GROK,
            "https://chat.deepseek.com/a/chat/s/f1e2d3c4b5a6" to AiProvider.DEEPSEEK,
            "https://poe.com/s/AbCdEfGhIj1234" to AiProvider.POE,
            "https://copilot.microsoft.com/shares/9876543210abcdef" to AiProvider.COPILOT,
        )

        for ((raw, expectedProvider) in cases) {
            val extracted = ChatGptShareParser.extractValidShareUrl(raw)
            assertNotNull("Expected valid URL for $raw", extracted)
            assertEquals(expectedProvider, ChatGptShareParser.detectProvider(extracted!!))
        }

        assertNull(ChatGptShareParser.extractValidShareUrl("https://google.com/search?q=hello"))
    }

    @Test
    fun `media parser detects platforms and parses YouTube TikTok X Reddit and Social media`() {
        val mediaUrls = listOf(
            "https://youtu.be/dQw4w9WgXcQ?si=abc" to MediaPlatform.YOUTUBE,
            "https://www.youtube.com/shorts/abcDEF12345" to MediaPlatform.YOUTUBE,
            "https://vt.tiktok.com/ZSNabc123/" to MediaPlatform.TIKTOK,
            "https://www.facebook.com/reel/1234567890" to MediaPlatform.FACEBOOK,
            "https://www.instagram.com/reel/C8abcXYZ123/" to MediaPlatform.INSTAGRAM,
            "https://pin.it/4abcDEF" to MediaPlatform.PINTEREST,
            "https://x.com/user123/status/1890123456789" to MediaPlatform.TWITTER_X,
            "https://www.reddit.com/r/androiddev/comments/abc123/cool_video/" to MediaPlatform.REDDIT,
            "https://www.threads.net/@user/post/C8xyz123" to MediaPlatform.THREADS,
            "https://vimeo.com/12345678" to MediaPlatform.VIMEO,
            "https://streamable.com/abcdef" to MediaPlatform.STREAMABLE,
        )
        for ((url, expectedPlatform) in mediaUrls) {
            val extracted = MediaPlatformParser.extractMediaUrl(url)
            assertNotNull("Expected valid media URL for $url", extracted)
            assertEquals(expectedPlatform, MediaPlatformParser.detectPlatform(extracted!!))
        }
        assertNull(MediaPlatformParser.extractMediaUrl("https://x.com/i/grok/share/abc123"))

        // YouTube InnerTube parsing (MP4 + adaptive 1080p paired with M4A + Audio)
        val ytJson = """
            {
              "videoDetails": {
                "title": "Sample Tech Demo",
                "author": "Dev Channel",
                "lengthSeconds": "125",
                "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/vi/abc/hqdefault.jpg" }] }
              },
              "streamingData": {
                "formats": [
                  { "itag": 18, "url": "https://rr1.googlevideo.com/prog360.mp4", "mimeType": "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"", "qualityLabel": "360p", "height": 360 }
                ],
                "adaptiveFormats": [
                  { "itag": 137, "url": "https://rr1.googlevideo.com/vid1080.mp4", "mimeType": "video/mp4; codecs=\"avc1.640028\"", "qualityLabel": "1080p", "height": 1080 },
                  { "itag": 140, "url": "https://rr1.googlevideo.com/audio.m4a", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000 }
                ]
              }
            }
        """.trimIndent()
        val ytParsed = MediaPlatformParser.parseYouTubePlayerJson(ytJson, "https://youtu.be/dQw4w9WgXcQ")
        assertNotNull(ytParsed)
        assertEquals("Sample Tech Demo", ytParsed!!.title)
        assertTrue(ytParsed.options.any { it.resolutionLabel == "1080p" && it.pairedAudioUrl != null })
        assertTrue(ytParsed.options.any { it.formatType == MediaFormatType.AUDIO && it.extension == "m4a" })

        // TikWM no-watermark parsing
        val tikJson = """
            {
              "code": 0,
              "data": {
                "title": "Cool Dance Clip",
                "cover": "/video/cover/123.jpg",
                "hdplay": "https://cdn.tikwm.com/hd_nowm.mp4",
                "play": "/video/media/play/123.mp4",
                "music": "https://cdn.tikwm.com/sound.mp3",
                "author": { "nickname": "Creator" }
              }
            }
        """.trimIndent()
        val tikParsed = MediaPlatformParser.parseTikWmJson(tikJson, "https://vt.tiktok.com/ZSNabc123/")
        assertNotNull(tikParsed)
        assertEquals(3, tikParsed!!.options.size)
        assertTrue(tikParsed.options.all { it.noWatermark })
        assertEquals("mp3", tikParsed.options.last().extension)

        // Facebook / TikTok / Pinterest HTML parsing with unicode escapes
        val fbHtml = """
            <html><head><meta property="og:title" content="FB Reel"/></head>
            <body><script>{"browser_native_hd_url":"https:\/\/video.xx.fbcdn.net\/hd.mp4?a=1\u0026b=2"}</script></body></html>
        """.trimIndent()
        val fbParsed = MediaPlatformParser.parseSocialHtml(fbHtml, "https://www.facebook.com/reel/123", MediaPlatform.FACEBOOK)
        assertNotNull(fbParsed)
        assertEquals("https://video.xx.fbcdn.net/hd.mp4?a=1&b=2", fbParsed!!.options[0].downloadUrl)

        val ttHtml = """
            <html><body><script>{"playAddr":"https:\u002F\u002Fv16-webapp.tiktok.com\u002Fvideo.mp4?a=1\u0026b=2"}</script></body></html>
        """.trimIndent()
        val ttParsed = MediaPlatformParser.parseSocialHtml(ttHtml, "https://www.tiktok.com/@u/video/123", MediaPlatform.TIKTOK)
        assertNotNull(ttParsed)
        assertEquals("https://v16-webapp.tiktok.com/video.mp4?a=1&b=2", ttParsed!!.options[0].downloadUrl)
    }

    @Test
    fun `updated downloader parsers handle Reddit CMAF MPD Pinterest V_720P Facebook DASH Instagram API and TikTok rehydration`() {
        // Reddit CMAF MPD audio resolution + gallery
        val redditVideoJson = """
            [
              {
                "data": {
                  "children": [
                    {
                      "data": {
                        "title": "Cool Clip",
                        "subreddit_name_prefixed": "r/videos",
                        "secure_media": {
                          "reddit_video": {
                            "fallback_url": "https://v.redd.it/abc123/CMAF_720.mp4?source=fallback",
                            "dash_url": "https://v.redd.it/abc123/DASHPlaylist.mpd",
                            "height": 720,
                            "is_gif": false
                          }
                        }
                      }
                    }
                  ]
                }
              }
            ]
        """.trimIndent()
        val mpdXml = """
            <MPD>
              <AdaptationSet contentType="audio">
                <Representation><BaseURL>CMAF_AUDIO_128.mp4</BaseURL></Representation>
              </AdaptationSet>
            </MPD>
        """.trimIndent()
        val audioCandidates = MediaPlatformParser.extractRedditAudioCandidatesFromMpd(
            mpdXml,
            "https://v.redd.it/abc123/CMAF_720.mp4?source=fallback",
        )
        assertTrue(audioCandidates.first().endsWith("/CMAF_AUDIO_128.mp4"))
        val redditParsed = MediaPlatformParser.parseRedditJson(
            redditVideoJson,
            "https://www.reddit.com/r/videos/comments/xyz/cool/",
            verifiedAudioUrl = audioCandidates.first(),
        )
        assertNotNull(redditParsed)
        assertEquals("https://v.redd.it/abc123/CMAF_AUDIO_128.mp4", redditParsed!!.options[0].pairedAudioUrl)

        // Facebook DASH manifest with escaped XML
        val fbDashHtml = """
            <html><head><meta property="og:title" content="FB DASH Reel"/></head><body>
            <script>{"dash_manifest":"<MPD><Representation mimeType=\"video\/mp4\"><BaseURL>https:\/\/scontent.xx.fbcdn.net\/v1080.mp4<\/BaseURL><\/Representation><Representation mimeType=\"audio\/mp4\"><BaseURL>https:\/\/scontent.xx.fbcdn.net\/audio.mp4<\/BaseURL><\/Representation><\/MPD>"}</script>
            </body></html>
        """.trimIndent()
        val fbDashParsed = MediaPlatformParser.parseSocialHtml(fbDashHtml, "https://www.facebook.com/reel/999", MediaPlatform.FACEBOOK)
        assertNotNull(fbDashParsed)
        assertEquals("https://scontent.xx.fbcdn.net/v1080.mp4", fbDashParsed!!.options[0].downloadUrl)
        assertEquals("https://scontent.xx.fbcdn.net/audio.mp4", fbDashParsed.options[0].pairedAudioUrl)

        // Pinterest V_720P MP4 JSON
        val pinHtml = """
            <html><body><script>{"videos":{"video_list":{"V_720P":{"url":"https://v1.pinimg.com/videos/mc/720p/aa/bb/cc.mp4"}}}}</script></body></html>
        """.trimIndent()
        val pinParsed = MediaPlatformParser.parseSocialHtml(pinHtml, "https://www.pinterest.com/pin/12345/", MediaPlatform.PINTEREST)
        assertNotNull(pinParsed)
        assertEquals("https://v1.pinimg.com/videos/mc/720p/aa/bb/cc.mp4", pinParsed!!.options[0].downloadUrl)

        // Instagram API carousel JSON
        val igJson = """
            {
              "data": {
                "xdt_shortcode_media": {
                  "edge_media_to_caption": { "edges": [{ "node": { "text": "IG Reel Caption" } }] },
                  "video_versions": [
                    { "width": 720, "url": "https://cdninstagram.com/720.mp4" },
                    { "width": 1080, "url": "https://cdninstagram.com/1080.mp4" }
                  ]
                }
              }
            }
        """.trimIndent()
        val igParsed = MediaPlatformParser.parseInstagramApiJson(igJson, "https://www.instagram.com/reel/AbCd/")
        assertNotNull(igParsed)
        assertEquals("https://cdninstagram.com/1080.mp4", igParsed!!.options[0].downloadUrl)

        // TikTok rehydration JSON with attribute order swapped
        val ttRehyd = """
            <html><body><script type="application/json" id="__UNIVERSAL_DATA_FOR_REHYDRATION__">
            {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{"desc":"Dance","author":{"nickname":"Dancer"},"video":{"duration":18,"bitrateInfo":[{"Bitrate":1200000,"GearName":"hd","PlayAddr":{"UrlList":["https://v16.tiktokcdn.com/hd.mp4"]}}]},"music":{"playUrl":"https://sf16.tiktokcdn.com/song.mp3"}}}}}}
            </script></body></html>
        """.trimIndent()
        val ttRehydParsed = MediaPlatformParser.parseTikTokRehydrationHtml(ttRehyd, "https://www.tiktok.com/@dancer/video/1")
        assertNotNull(ttRehydParsed)
        assertEquals("https://v16.tiktokcdn.com/hd.mp4", ttRehydParsed!!.options[0].downloadUrl)
        assertEquals("mp3", ttRehydParsed.options.last().extension)

        // Facebook DASH AdaptationSet-level mimeType + bandwidth sorting
        val fbAdaptHtml = """
            <html><body><script>{"dash_manifest":"<MPD><AdaptationSet mimeType=\"video\/mp4\"><Representation bandwidth=\"500000\"><BaseURL>https:\/\/fbcdn.net\/sd.mp4<\/BaseURL><\/Representation><Representation bandwidth=\"2500000\"><BaseURL>https:\/\/fbcdn.net\/hd1080.mp4<\/BaseURL><\/Representation><\/AdaptationSet><AdaptationSet mimeType=\"audio\/mp4\"><Representation bandwidth=\"128000\"><BaseURL>https:\/\/fbcdn.net\/aud.mp4<\/BaseURL><\/Representation><\/AdaptationSet><\/MPD>"}</script></body></html>
        """.trimIndent()
        val fbAdaptParsed = MediaPlatformParser.parseSocialHtml(fbAdaptHtml, "https://www.facebook.com/reel/888", MediaPlatform.FACEBOOK)
        assertNotNull(fbAdaptParsed)
        assertEquals("https://fbcdn.net/hd1080.mp4", fbAdaptParsed!!.options[0].downloadUrl)
        assertEquals("https://fbcdn.net/aud.mp4", fbAdaptParsed.options[0].pairedAudioUrl)

        // Pinterest HLS -> MP4 fallback candidate derivation
        val pinHlsHtml = """{"url":"https:\/\/v1.pinimg.com\/videos\/iht\/hls\/12\/34\/clip.m3u8"}"""
        val pinMp4Candidates = MediaPlatformParser.extractPinterestHlsToMp4Candidates(pinHlsHtml)
        assertEquals("https://v1.pinimg.com/videos/mc/720p/12/34/clip.mp4", pinMp4Candidates.first())
        assertTrue(pinMp4Candidates.contains("https://v1.pinimg.com/videos/mc/expMp4/12/34/clip.mp4"))

        // Bridge JSON preserves pairedAudioUrl, userAgent, and referer for WebView-intercepted YouTube
        val bridgeYtJson = """
            {
              "title": "YouTube Media",
              "userAgent": "Mozilla/5.0 CustomWebView",
              "referer": "https://m.youtube.com/",
              "candidates": [
                {
                  "url": "https://rr2.googlevideo.com/videoplayback?mime=video%2Fmp4",
                  "label": "MP4 HD (Muxed Audio)",
                  "type": "video",
                  "pairedAudioUrl": "https://rr2.googlevideo.com/videoplayback?mime=audio%2Fmp4"
                }
              ]
            }
        """.trimIndent()
        val bridgeYtParsed = MediaPlatformParser.parseBridgeMediaJson(bridgeYtJson, "https://youtu.be/zoU6TnMiUFk")
        assertNotNull(bridgeYtParsed)
        assertEquals("Mozilla/5.0 CustomWebView", bridgeYtParsed!!.options[0].customUserAgent)
        assertEquals("https://m.youtube.com/", bridgeYtParsed.options[0].customReferer)
        assertEquals("https://rr2.googlevideo.com/videoplayback?mime=audio%2Fmp4", bridgeYtParsed.options[0].pairedAudioUrl)

        // Piped mirror JSON parsing (adaptive video paired with M4A audio + progressive + audio-only)
        val pipedJson = """
            {
              "title": "Piped Clip",
              "uploader": "Creator",
              "duration": 95,
              "thumbnailUrl": "https://pipedproxy.example/thumb.jpg",
              "videoStreams": [
                { "url": "https://piped.example/v1080.mp4", "mimeType": "video/mp4", "quality": "1080p", "height": 1080, "videoOnly": true },
                { "url": "https://piped.example/v360.mp4", "mimeType": "video/mp4", "quality": "360p", "height": 360, "videoOnly": false }
              ],
              "audioStreams": [
                { "url": "https://piped.example/a128.m4a", "mimeType": "audio/mp4", "bitrate": 128000 }
              ]
            }
        """.trimIndent()
        val pipedParsed = MediaPlatformParser.parsePipedJson(pipedJson, "https://youtu.be/zoU6TnMiUFk")
        assertNotNull(pipedParsed)
        assertEquals("Piped Clip", pipedParsed!!.title)
        assertTrue(pipedParsed.options.any { it.resolutionLabel == "1080p" && it.pairedAudioUrl == "https://piped.example/a128.m4a" })
        assertTrue(pipedParsed.options.any { it.formatType == MediaFormatType.AUDIO && it.downloadUrl == "https://piped.example/a128.m4a" })

        // Invidious mirror JSON parsing (direct and local proxy fallback)
        val invidiousJson = """
            {
              "title": "Invidious Clip",
              "author": "Channel",
              "lengthSeconds": 60,
              "formatStreams": [
                { "itag": "18", "url": "https://rr1.googlevideo.com/360.mp4", "type": "video/mp4; codecs=\"avc1.42001E\"", "qualityLabel": "360p" }
              ],
              "adaptiveFormats": [
                { "itag": "137", "url": "https://rr1.googlevideo.com/1080.mp4", "type": "video/mp4; codecs=\"avc1.640028\"", "qualityLabel": "1080p" },
                { "itag": "140", "url": "https://rr1.googlevideo.com/aud.m4a", "type": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": "128000" }
              ]
            }
        """.trimIndent()
        val invProxyParsed = MediaPlatformParser.parseInvidiousJson(
            json = invidiousJson,
            sourceUrl = "https://youtu.be/zoU6TnMiUFk",
            instanceOrigin = "https://invidious.example",
            videoId = "zoU6TnMiUFk",
            preferLocalProxy = true,
        )
        assertNotNull(invProxyParsed)
        assertTrue(invProxyParsed!!.options.any {
            it.resolutionLabel == "1080p" &&
                it.downloadUrl == "https://invidious.example/latest_version?id=zoU6TnMiUFk&itag=137&local=true" &&
                it.pairedAudioUrl == "https://invidious.example/latest_version?id=zoU6TnMiUFk&itag=140&local=true"
        })

        // VxTwitter flat JSON format support in parseFxTwitterJson
        val vxJson = """
            {
              "user_name": "X Creator",
              "text": "Sample X clip",
              "media_extended": [
                { "type": "video", "url": "https://video.twimg.com/ext_tw_video/123.mp4", "thumbnail_url": "https://pbs.twimg.com/thumb.jpg" }
              ]
            }
        """.trimIndent()
        val vxParsed = MediaPlatformParser.parseFxTwitterJson(vxJson, "https://x.com/user/status/123")
        assertNotNull(vxParsed)
        assertEquals("https://video.twimg.com/ext_tw_video/123.mp4", vxParsed!!.options[0].downloadUrl)

        // Instagram fbcdn.net inline .mp4 extraction in parseSocialHtml
        val igFbcdnHtml = """
            <html><body><script>{"url":"https:\/\/scontent-iad3-1.xx.fbcdn.net\/o1\/v\/t16\/f2\/m82\/reel.mp4?efg=1\u0026_nc_ht=scontent"}</script></body></html>
        """.trimIndent()
        val igFbcdnParsed = MediaPlatformParser.parseSocialHtml(igFbcdnHtml, "https://www.instagram.com/reel/AbCd/", MediaPlatform.INSTAGRAM)
        assertNotNull(igFbcdnParsed)
        assertEquals("https://scontent-iad3-1.xx.fbcdn.net/o1/v/t16/f2/m82/reel.mp4?efg=1&_nc_ht=scontent", igFbcdnParsed!!.options[0].downloadUrl)

        // Facebook target-ID scoping ensures suggested/related "More Reels" with HD URL never hijacks target video
        assertEquals("555666777", MediaPlatformParser.extractFacebookVideoId("https://www.facebook.com/reel/555666777/?s=single"))
        assertEquals("888999000", MediaPlatformParser.extractFacebookVideoId("https://www.facebook.com/watch/?v=888999000"))
        val fbMultiReelHtml = """
            <html><body>
              <script>{"id":"111222333","browser_native_hd_url":"https:\/\/video.xx.fbcdn.net\/suggested_wrong_reel.mp4"}</script>
              <script>{"id":"555666777","browser_native_sd_url":"https:\/\/video.xx.fbcdn.net\/correct_target_reel.mp4"}</script>
            </body></html>
        """.trimIndent()
        val fbScopedParsed = MediaPlatformParser.parseSocialHtml(fbMultiReelHtml, "https://www.facebook.com/reel/555666777/", MediaPlatform.FACEBOOK)
        assertNotNull(fbScopedParsed)
        assertEquals("https://video.xx.fbcdn.net/correct_target_reel.mp4", fbScopedParsed!!.options[0].downloadUrl)
    }

    @Test
    fun `video harvester parser extracts YouTube feeds Reddit subreddits TikTok user posts Facebook feeds and bridge JSON`() {
        val atomXml = """
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns:media="http://search.yahoo.com/mrss/">
              <title>Tech Channel</title>
              <entry>
                <yt:videoId>dQw4w9WgXcQ</yt:videoId>
                <title>First Clip</title>
                <author><name>Tech Channel</name></author>
                <media:thumbnail url="https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"/>
              </entry>
              <entry>
                <yt:videoId>abcDEF12345</yt:videoId>
                <title>Second Clip</title>
                <author><name>Tech Channel</name></author>
              </entry>
            </feed>
        """.trimIndent()
        val (ytTitle, ytItems) = com.example.data.media.VideoHarvesterParser.parseYouTubeAtomFeed(atomXml, "https://youtube.com/@tech")
        assertEquals("Tech Channel", ytTitle)
        assertEquals(2, ytItems.size)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", ytItems[0].sourceUrl)

        val redditSubJson = """
            {
              "data": {
                "children": [
                  {
                    "data": {
                      "title": "Sub Video 1",
                      "permalink": "/r/videos/comments/111/sub_video_1/",
                      "subreddit_name_prefixed": "r/videos",
                      "secure_media": { "reddit_video": { "duration": 42, "fallback_url": "https://v.redd.it/111/CMAF_720.mp4" } }
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val (rdTitle, rdItems) = com.example.data.media.VideoHarvesterParser.parseRedditSubredditJson(redditSubJson, "https://www.reddit.com/r/videos/")
        assertEquals("r/videos Videos", rdTitle)
        assertEquals(1, rdItems.size)
        assertEquals("0:42", rdItems[0].durationLabel)

        // Facebook feed scraper extracts canonical post URLs deduplicated by video ID and ignores raw fbcdn.net ad/audio MP4s
        val fbFeedHtml = """
            <html><head><title>Creator Page | Facebook</title></head><body>
              <script>{"ad_video":"https:\/\/video.xx.fbcdn.net\/rsrc_ad_wrong.mp4"}</script>
              <a href="/reel/100200300/?__cft__[0]=abc">Reel 1</a>
              <a href="https://m.facebook.com/reel/100200300/?mibextid=xyz">Reel 1 Dup</a>
              <a href="/CreatorPage/videos/400500600/?ref=page">Video 2</a>
              <script>{"permalink":"\/watch\/?v=700800900"}</script>
            </body></html>
        """.trimIndent()
        val (fbTitle, fbItems) = com.example.data.media.VideoHarvesterParser.parseFacebookFeedHtml(fbFeedHtml, "https://www.facebook.com/CreatorPage/reels/")
        assertEquals("Creator Page", fbTitle)
        assertEquals(3, fbItems.size)
        assertEquals("https://www.facebook.com/reel/100200300/", fbItems[0].sourceUrl)
        assertEquals("https://www.facebook.com/CreatorPage/videos/400500600/", fbItems[1].sourceUrl)
        assertEquals("https://www.facebook.com/watch/?v=700800900", fbItems[2].sourceUrl)
        assertTrue(fbItems.all { it.directMediaUrl == null })

        val bridgeJson = """
            {
              "pageTitle": "Scraped Reels",
              "items": [
                { "sourceUrl": "https://www.instagram.com/reel/ABC123/", "title": "Reel 1" },
                { "sourceUrl": "https://m.facebook.com/reel/12345678/?__cft__[0]=xyz", "directMediaUrl": "https://scontent.xx.fbcdn.net/v/thumb.jpg", "title": "FB Reel" },
                { "sourceUrl": "https://www.facebook.com/watch/?v=12345678", "title": "FB Reel Dup" },
                { "sourceUrl": "https://cdn.example.com/clip.mp4", "directMediaUrl": "https://cdn.example.com/clip.mp4", "title": "Direct Clip" }
              ]
            }
        """.trimIndent()
        val (bTitle, bItems) = com.example.data.media.VideoHarvesterParser.parseBridgeHarvestJson(bridgeJson)
        assertEquals("Scraped Reels", bTitle)
        assertEquals(3, bItems.size)
        assertEquals("https://www.facebook.com/reel/12345678/", bItems[1].sourceUrl)
        assertNull(bItems[1].directMediaUrl)
        assertEquals("https://cdn.example.com/clip.mp4", bItems[2].directMediaUrl)
    }

    @Test
    fun `bare url normalization, cross-platform harvester parsers, pinterest hls paths, and fb sibling-id guard work accurately`() {
        // 1. Bare URL normalization (missing https:// scheme)
        assertEquals(
            "https://chatgpt.com/share/6741f9ab-1234-8000-abcd-ef0123456789",
            ChatGptShareParser.extractValidShareUrl("chatgpt.com/share/6741f9ab-1234-8000-abcd-ef0123456789"),
        )
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            MediaPlatformParser.extractMediaUrl("youtu.be/dQw4w9WgXcQ"),
        )
        assertEquals(
            "https://instagram.com/creator/reels",
            com.example.data.media.VideoHarvesterParser.extractUrl("instagram.com/creator/reels"),
        )

        // 2. Instagram profile JSON parser extracts videos and skips non-video images
        val igProfileJson = """
            {
              "data": {
                "user": {
                  "username": "samplecreator",
                  "full_name": "Sample Creator",
                  "edge_owner_to_timeline_media": {
                    "edges": [
                      {
                        "node": {
                          "shortcode": "REEL123",
                          "is_video": true,
                          "video_url": "https:\/\/cdninstagram.com\/v\/reel123.mp4",
                          "display_url": "https:\/\/cdninstagram.com\/v\/thumb123.jpg",
                          "video_duration": 24,
                          "edge_media_to_caption": { "edges": [{ "node": { "text": "Morning routine" } }] }
                        }
                      },
                      {
                        "node": {
                          "shortcode": "PHOTO456",
                          "is_video": false,
                          "display_url": "https:\/\/cdninstagram.com\/v\/photo456.jpg"
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val (igTitle, igItems) = com.example.data.media.VideoHarvesterParser.parseInstagramProfileJson(
            igProfileJson,
            "https://www.instagram.com/samplecreator/reels/",
        )
        assertEquals("Sample Creator", igTitle)
        assertEquals(1, igItems.size)
        assertEquals("https://www.instagram.com/reel/REEL123/", igItems[0].sourceUrl)
        assertEquals("https://cdninstagram.com/v/reel123.mp4", igItems[0].directMediaUrl)
        assertEquals("0:24", igItems[0].durationLabel)

        // 3. Twitter/X syndication HTML parser extracts highest-bitrate MP4 + canonical status URL
        val xSyndHtml = """
            <html><body><script id="__NEXT_DATA__" type="application/json">
            {
              "props": {
                "pageProps": {
                  "timeline": {
                    "entries": [
                      {
                        "content": {
                          "tweet": {
                            "id_str": "189000111222",
                            "full_text": "Launch demo clip",
                            "user": { "name": "Tech Lead", "screen_name": "techlead" },
                            "mediaDetails": [
                              {
                                "type": "video",
                                "media_url_https": "https://pbs.twimg.com/thumb.jpg",
                                "video_info": {
                                  "duration_millis": 15000,
                                  "variants": [
                                    { "content_type": "video/mp4", "bitrate": 432000, "url": "https://video.twimg.com/low.mp4" },
                                    { "content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/high.mp4" },
                                    { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/pl.m3u8" }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
            </script></body></html>
        """.trimIndent()
        val (xTitle, xItems) = com.example.data.media.VideoHarvesterParser.parseTwitterSyndicationHtml(
            xSyndHtml,
            "https://x.com/techlead",
        )
        assertEquals("Tech Lead (@techlead)", xTitle)
        assertEquals(1, xItems.size)
        assertEquals("https://x.com/techlead/status/189000111222", xItems[0].sourceUrl)
        assertEquals("https://video.twimg.com/high.mp4", xItems[0].directMediaUrl)
        assertEquals("0:15", xItems[0].durationLabel)

        // 4. Pinterest feed HTML parser extracts numeric pin IDs + nearby MP4s and ignores non-pin links
        val pinFeedHtml = """
            <html><head><title>Motion Board | Pinterest</title></head><body>
              <a href="/pin/create/button/">Create</a>
              <div data-pin="/pin/987654321/">
                <script>{"url":"https:\/\/v1.pinimg.com\/videos\/mc\/720p\/aa\/bb\/pin987.mp4"}</script>
              </div>
            </body></html>
        """.trimIndent()
        val (pinFeedTitle, pinFeedItems) = com.example.data.media.VideoHarvesterParser.parsePinterestFeedHtml(
            pinFeedHtml,
            "https://www.pinterest.com/creator/motion-board/",
        )
        assertEquals("Motion Board", pinFeedTitle)
        assertEquals(1, pinFeedItems.size)
        assertEquals("https://www.pinterest.com/pin/987654321/", pinFeedItems[0].sourceUrl)
        assertEquals("https://v1.pinimg.com/videos/mc/720p/aa/bb/pin987.mp4", pinFeedItems[0].directMediaUrl)

        // 5. Reddit crosspost + reddit_video_preview + shreddit-post HTML feed fallback
        val redditCrosspostJson = """
            {
              "data": {
                "children": [
                  {
                    "data": {
                      "title": "Crossposted Clip",
                      "permalink": "/r/clips/comments/abc1/crossposted/",
                      "subreddit_name_prefixed": "r/clips",
                      "crosspost_parent_list": [
                        {
                          "preview": {
                            "reddit_video_preview": {
                              "duration": 19,
                              "fallback_url": "https://v.redd.it/xyz/CMAF_480.mp4"
                            }
                          }
                        }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val (rdCrossTitle, rdCrossItems) = com.example.data.media.VideoHarvesterParser.parseRedditSubredditJson(
            redditCrosspostJson,
            "https://www.reddit.com/r/clips/",
        )
        assertEquals("r/clips Videos", rdCrossTitle)
        assertEquals(1, rdCrossItems.size)
        assertEquals("https://www.reddit.com/r/clips/comments/abc1/crossposted/", rdCrossItems[0].sourceUrl)
        assertEquals("0:19", rdCrossItems[0].durationLabel)

        val shredditHtml = """
            <html><head><title>r/videos</title></head><body>
              <shreddit-post post-type="video" post-title="Clean Video Post" permalink="/r/videos/comments/99zz/clean_video/"></shreddit-post>
              <shreddit-post post-type="image" post-title="Image Only" permalink="/r/videos/comments/88yy/image_only/"></shreddit-post>
            </body></html>
        """.trimIndent()
        val (_, rdHtmlItems) = com.example.data.media.VideoHarvesterParser.parseRedditHtmlFeed(
            shredditHtml,
            "https://www.reddit.com/r/videos/",
        )
        assertEquals(1, rdHtmlItems.size)
        assertEquals("https://www.reddit.com/r/videos/comments/99zz/clean_video/", rdHtmlItems[0].sourceUrl)
        assertEquals("Clean Video Post", rdHtmlItems[0].title)

        // 6. Facebook strict sibling-ID guard refuses to hijack unrelated suggested video when target has no stream
        val fbSiblingOnlyHtml = """
            <html><body>
              <script>{"id":"111222333","browser_native_hd_url":"https:\/\/video.xx.fbcdn.net\/suggested_wrong_reel.mp4"}</script>
              <script>{"id":"555666777","permalink_url":"https:\/\/www.facebook.com\/reel\/555666777\/"}</script>
            </body></html>
        """.trimIndent()
        val fbBlocked = MediaPlatformParser.parseSocialHtml(
            fbSiblingOnlyHtml,
            "https://www.facebook.com/reel/555666777/",
            MediaPlatform.FACEBOOK,
        )
        assertNull("Expected null rather than hijacking sibling video 111222333", fbBlocked)

        // 7. Pinterest /iht/exphls/ and /exphls/ candidate derivation
        val ihtExpCandidates = MediaPlatformParser.extractPinterestHlsToMp4Candidates(
            """{"url":"https:\/\/v1.pinimg.com\/videos\/iht\/exphls\/ab\/cd\/clip.m3u8"}""",
        )
        assertTrue(ihtExpCandidates.contains("https://v1.pinimg.com/videos/mc/expMp4/ab/cd/clip.mp4"))
        assertTrue(ihtExpCandidates.contains("https://v1.pinimg.com/videos/iht/expMp4/ab/cd/clip.mp4"))

        val expCandidates = MediaPlatformParser.extractPinterestHlsToMp4Candidates(
            """{"url":"https:\/\/v1.pinimg.com\/videos\/exphls\/ef\/12\/clip.m3u8"}""",
        )
        assertEquals("https://v1.pinimg.com/videos/expMp4/ef/12/clip.mp4", expCandidates.first())
        assertTrue(expCandidates.contains("https://v1.pinimg.com/videos/mc/expMp4/ef/12/clip.mp4"))

        // 8. YouTube ID boundary check, Cobalt JSON fallback, and Harvester YouTube URL deduplication
        assertEquals("zoU6TnMiUFk", MediaPlatformParser.extractYouTubeVideoId("https://youtu.be/zoU6TnMiUFk?si=abc"))
        assertNull(MediaPlatformParser.extractYouTubeVideoId("https://www.youtube.com/results?prev=12345678901"))

        val cobaltJson = """{"status":"tunnel","url":"https://cobalt.example/tunnel?t=123","filename":"sample_clip.mp4"}"""
        val cobaltParsed = MediaPlatformParser.parseCobaltJson(cobaltJson, "https://youtu.be/zoU6TnMiUFk")
        assertNotNull(cobaltParsed)
        assertEquals("https://cobalt.example/tunnel?t=123", cobaltParsed!!.options[0].downloadUrl)

        val ytDupBridge = """
            {
              "pageTitle": "YouTube Channel",
              "items": [
                { "sourceUrl": "https://www.youtube.com/watch?v=zoU6TnMiUFk&pp=ygU%3D", "title": "Main Clip" },
                { "sourceUrl": "https://youtu.be/zoU6TnMiUFk?si=xyz", "title": "Main Clip Dup" },
                { "sourceUrl": "https://www.youtube.com/shorts/zoU6TnMiUFk", "title": "Same ID Shorts" }
              ]
            }
        """.trimIndent()
        val (_, ytDeduped) = com.example.data.media.VideoHarvesterParser.parseBridgeHarvestJson(ytDupBridge)
        assertEquals(1, ytDeduped.size)
        assertEquals("https://www.youtube.com/watch?v=zoU6TnMiUFk", ytDeduped[0].sourceUrl)

        // 9. YouTube base.js signatureCipher solver & player JSON deciphering
        val mockPlayerHtml = """<script src="/s/player/a1b2c3d4/player_ias.vflset/en_US/base.js"></script>"""
        assertEquals(
            "https://www.youtube.com/s/player/a1b2c3d4/player_ias.vflset/en_US/base.js",
            com.example.data.media.YouTubeCipherSolver.extractPlayerJsUrl(mockPlayerHtml),
        )
        val mockBaseJs = """
            var Xy={
              ab:function(a){a.reverse()},
              cd:function(a,b){a.splice(0,b)},
              ef:function(a,b){var c=a[0];a[0]=a[b%a.length];a[b%a.length]=c}
            };
            var deSig=function(a){a=a.split("");Xy.cd(a,1);Xy.ab(a);Xy["ef"](a,2);return a.join("")};
        """.trimIndent()
        val ops = com.example.data.media.YouTubeCipherSolver.parseCipherOperations(mockBaseJs)
        assertNotNull(ops)
        assertEquals(3, ops!!.size)
        // Input: "012345" -> splice(1) "12345" -> reverse "54321" -> swap(2) swaps [0] and [2]: "34521"
        assertEquals("34521", com.example.data.media.YouTubeCipherSolver.executeOps("012345", ops))

        val cipherYtJson = """
            {
              "videoDetails": {
                "title": "Ciphered Video",
                "author": "Test Creator",
                "lengthSeconds": "45"
              },
              "streamingData": {
                "formats": [
                  {
                    "itag": 18,
                    "mimeType": "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"",
                    "qualityLabel": "360p",
                    "height": 360,
                    "signatureCipher": "s=012345&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D18"
                  }
                ],
                "adaptiveFormats": [
                  {
                    "itag": 137,
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "qualityLabel": "1080p",
                    "height": 1080,
                    "signatureCipher": "s=012345&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D137"
                  },
                  {
                    "itag": 140,
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "bitrate": 128000,
                    "signatureCipher": "s=012345&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D140"
                  }
                ]
              }
            }
        """.trimIndent()
        val decipheredInfo = MediaPlatformParser.parseYouTubePlayerJson(
            json = cipherYtJson,
            sourceUrl = "https://www.youtube.com/watch?v=eAnGzs99sdk",
            cipherOps = ops,
        )
        assertNotNull(decipheredInfo)
        val hdOpt = decipheredInfo!!.options.first { it.resolutionLabel == "1080p" }
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=137&sig=34521", hdOpt.downloadUrl)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140&sig=34521", hdOpt.pairedAudioUrl)
    }

    @Test
    fun `parseBridgeJson resolves relative image paths markdown images and detects error payload`() {
        val errorJson = """{"error":"This shared conversation link is unavailable or deleted."}"""
        assertEquals(
            "This shared conversation link is unavailable or deleted.",
            ChatGptShareParser.extractBridgeError(errorJson),
        )
        assertNull(ChatGptShareParser.parseBridgeJson(errorJson, "https://chatgpt.com/share/test"))

        val bridgeJson = """
            {
              "title": "Claude - Architecture Thread",
              "snapshotLabel": "Dec 2, 2026",
              "turns": [
                {
                  "role": "user",
                  "text": "Show me a sample photo and diagram",
                  "timestampText": "2026-12-02T09:15:00Z",
                  "images": []
                },
                {
                  "role": "assistant",
                  "text": "Here is the reference image:\n\n![Architecture](https://example.com/arch.png)",
                  "timestampText": "",
                  "images": [{ "url": "/media/diagram.png", "alt": "Diagram" }]
                }
              ]
            }
        """.trimIndent()
        val parsed = ChatGptShareParser.parseBridgeJson(bridgeJson, "https://claude.ai/share/abc-123")
        assertNotNull(parsed)
        assertEquals("Architecture Thread", parsed!!.title)
        assertEquals(AiProvider.CLAUDE, parsed.provider)
        assertEquals(2, parsed.turns.size)
        assertEquals(2, parsed.turns[1].images.size)
        assertEquals("https://claude.ai/media/diagram.png", parsed.turns[1].images[0].sourceUrl)
        assertEquals("https://example.com/arch.png", parsed.turns[1].images[1].sourceUrl)

        val apiWrappedJson = """
            {
              "title": "ChatGPT - Backend Test",
              "apiData": {
                "title": "Backend API Chat",
                "model_slug": "gpt-4o",
                "current_node": "n2",
                "mapping": {
                  "root": { "id": "root", "parent": null, "children": ["n1"] },
                  "n1": {
                    "id": "n1", "parent": "root", "children": ["n2"],
                    "message": { "author": { "role": "user" }, "create_time": 1796231800, "content": { "content_type": "text", "parts": ["Show me an image"] } }
                  },
                  "n2": {
                    "id": "n2", "parent": "n1", "children": [],
                    "message": { "author": { "role": "assistant" }, "create_time": 1796231860, "content": { "content_type": "multimodal_text", "parts": ["Here you go\n![Photo](https://images.example.com/shared.jpg)", { "content_type": "image_asset_pointer", "asset_pointer": "sediment://file_abc" }] } }
                  }
                }
              },
              "domTurnImages": [
                [],
                []
              ],
              "domAllImages": [
                { "url": "https://files.oaiusercontent.com/signed-file_abc.png", "alt": "Generated" }
              ]
            }
        """.trimIndent()
        val apiParsed = ChatGptShareParser.parseBridgeJson(apiWrappedJson, "https://chatgpt.com/c/abc")
        assertNotNull(apiParsed)
        assertEquals("Backend API Chat", apiParsed!!.title)
        assertEquals(2, apiParsed.turns[1].images.size)
        assertEquals(
            "https://images.example.com/shared.jpg",
            apiParsed.turns[1].images[0].sourceUrl,
        )
        assertEquals(
            "https://files.oaiusercontent.com/signed-file_abc.png",
            apiParsed.turns[1].images[1].sourceUrl,
        )
    }

    @Test
    fun `markdown parser preserves headings lists quotes code blocks and extracts inline images`() {
        val md = """
            # Architecture Overview
            Here is a quick summary with **bold** text.
            
            ![Reference Chart](https://cdn.example.com/chart.webp)
            
            > Keep everything offline-ready.
            
            - Fast parsing
            - Crisp layout
            
            ```kotlin
            fun greet() = "Hello"
            ```
        """.trimIndent()

        val extractedImages = MarkdownBlockParser.extractMarkdownImages(md)
        assertEquals(1, extractedImages.size)
        assertEquals("https://cdn.example.com/chart.webp", extractedImages[0].sourceUrl)
        assertEquals("Reference Chart", extractedImages[0].altText)

        val blocks = MarkdownBlockParser.parse(md)
        assertTrue(blocks[0] is ContentBlock.Heading)
        assertTrue(blocks[1] is ContentBlock.Paragraph)
        assertTrue(blocks[2] is ContentBlock.Quote)
        assertTrue(blocks[3] is ContentBlock.BulletList)
        val code = blocks[4] as ContentBlock.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("""fun greet() = "Hello"""", code.code)
    }

    @Test
    fun `parseHtml extracts __NEXT_DATA__ turns timestamps and images`() {
        val sampleHtml = """
            <html>
              <head><title>ChatGPT - Sample</title></head>
              <body>
                <script id="__NEXT_DATA__" type="application/json">
                {
                  "props": {
                    "pageProps": {
                      "serverResponse": {
                        "data": {
                          "title": "Sample Study Notes",
                          "model_slug": "gpt-4o",
                          "current_node": "n2",
                          "mapping": {
                            "root": { "id": "root", "parent": null, "children": ["n1"] },
                            "n1": {
                              "id": "n1",
                              "parent": "root",
                              "children": ["n2"],
                              "message": {
                                "author": { "role": "user" },
                                "create_time": 1796231800,
                                "content": { "content_type": "text", "parts": ["Explain photosynthesis"] }
                              }
                            },
                            "n2": {
                              "id": "n2",
                              "parent": "n1",
                              "children": [],
                              "message": {
                                "author": { "role": "assistant" },
                                "create_time": 1796231860,
                                "content": {
                                  "content_type": "multimodal_text",
                                  "parts": [
                                    "Plants convert light into chemical energy.\n![Leaf Diagram](https://upload.wikimedia.org/leaf.png)",
                                    { "content_type": "image_asset_pointer", "url": "https://cdn.example.com/diagram.png", "alt": "Diagram" }
                                  ]
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
                </script>
              </body>
            </html>
        """.trimIndent()

        val transcript = ChatGptShareParser.parseHtml(sampleHtml, "https://chatgpt.com/share/abc-123")
        assertNotNull(transcript)
        assertEquals("Sample Study Notes", transcript!!.title)
        assertEquals(2, transcript.turns.size)
        assertEquals(SpeakerRole.USER, transcript.turns[0].role)
        assertNotNull(transcript.turns[0].timestampLabel)
        assertEquals(SpeakerRole.ASSISTANT, transcript.turns[1].role)
        assertEquals(2, transcript.turns[1].images.size)
        assertEquals("https://cdn.example.com/diagram.png", transcript.turns[1].images[0].sourceUrl)
        assertEquals("https://upload.wikimedia.org/leaf.png", transcript.turns[1].images[1].sourceUrl)
    }
}

