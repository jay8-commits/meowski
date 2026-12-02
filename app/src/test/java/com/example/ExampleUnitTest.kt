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

