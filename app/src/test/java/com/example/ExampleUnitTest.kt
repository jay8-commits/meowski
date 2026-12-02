package com.example

import com.example.data.parser.ChatGptShareParser
import com.example.data.parser.MarkdownBlockParser
import com.example.domain.model.ContentBlock
import com.example.domain.model.SpeakerRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun `extractValidShareUrl extracts clean chatgpt share link from shared text`() {
        val shared = "Check this chat out! https://chatgpt.com/share/6741f9ab-1234-8000-abcd-ef0123456789."
        val extracted = ChatGptShareParser.extractValidShareUrl(shared)
        assertEquals("https://chatgpt.com/share/6741f9ab-1234-8000-abcd-ef0123456789", extracted)

        val withQuery = "https://chatgpt.com/share/6b104c09-d8a8-83ec-b06e-4d4317f54002?ogimg=plain"
        assertEquals(withQuery, ChatGptShareParser.extractValidShareUrl(withQuery))

        val privateChat = "https://chatgpt.com/c/6b104c09-d8a8-83ec-b06e-4d4317f54002"
        assertEquals(privateChat, ChatGptShareParser.extractValidShareUrl(privateChat))

        assertNull(ChatGptShareParser.extractValidShareUrl("https://google.com/search?q=hello"))
    }

    @Test
    fun `parseBridgeJson resolves relative image paths and detects error payload`() {
        val errorJson = """{"error":"ChatGPT reported this shared link is unavailable or deleted."}"""
        assertEquals(
            "ChatGPT reported this shared link is unavailable or deleted.",
            ChatGptShareParser.extractBridgeError(errorJson),
        )
        assertNull(ChatGptShareParser.parseBridgeJson(errorJson, "https://chatgpt.com/share/test"))

        val bridgeJson = """
            {
              "title": "ChatGPT - Image Thread",
              "snapshotLabel": "Dec 2, 2026",
              "turns": [
                {
                  "role": "user",
                  "text": "Draw a diagram",
                  "timestampText": "2026-12-02T09:15:00Z",
                  "images": []
                },
                {
                  "role": "assistant",
                  "text": "Here is the diagram.",
                  "timestampText": "",
                  "images": [{ "url": "/backend-api/estuary/content?id=123", "alt": "Diagram" }]
                }
              ]
            }
        """.trimIndent()
        val parsed = ChatGptShareParser.parseBridgeJson(bridgeJson, "https://chatgpt.com/share/test?ogimg=plain")
        assertNotNull(parsed)
        assertEquals("Image Thread", parsed!!.title)
        assertEquals(2, parsed.turns.size)
        assertEquals(
            "https://chatgpt.com/backend-api/estuary/content?id=123",
            parsed.turns[1].images[0].sourceUrl,
        )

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
                    "message": { "author": { "role": "assistant" }, "create_time": 1796231860, "content": { "content_type": "multimodal_text", "parts": ["Here you go", { "content_type": "image_asset_pointer", "asset_pointer": "sediment://file_abc" }] } }
                  }
                }
              },
              "domTurnImages": [
                [],
                [{ "url": "https://files.oaiusercontent.com/signed-image.png", "alt": "Generated" }]
              ]
            }
        """.trimIndent()
        val apiParsed = ChatGptShareParser.parseBridgeJson(apiWrappedJson, "https://chatgpt.com/c/abc")
        assertNotNull(apiParsed)
        assertEquals("Backend API Chat", apiParsed!!.title)
        assertEquals(
            "https://files.oaiusercontent.com/signed-image.png",
            apiParsed.turns[1].images[0].sourceUrl,
        )
    }

    @Test
    fun `markdown parser preserves headings lists quotes and code blocks`() {
        val md = """
            # Architecture Overview
            Here is a quick summary with **bold** text.
            
            > Keep everything offline-ready.
            
            - Fast parsing
            - Crisp layout
            
            ```kotlin
            fun greet() = "Hello"
            ```
        """.trimIndent()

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
                                    "Plants convert light into chemical energy.",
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
        assertEquals(1, transcript.turns[1].images.size)
        assertEquals("https://cdn.example.com/diagram.png", transcript.turns[1].images[0].sourceUrl)
    }
}
