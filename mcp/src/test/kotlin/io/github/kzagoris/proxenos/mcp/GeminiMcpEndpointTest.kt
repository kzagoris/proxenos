package io.github.kzagoris.proxenos.mcp

import io.github.kzagoris.proxenos.core.Activity
import io.github.kzagoris.proxenos.core.WorkspaceOperationsPipeline
import io.github.kzagoris.proxenos.core.WorkspaceRegistry
import io.github.kzagoris.proxenos.coreapi.AccessLevel
import io.github.kzagoris.proxenos.coreapi.ManagementAct
import io.github.kzagoris.proxenos.coreapi.Origin
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.unixSocket
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.io.TempDir

class GeminiMcpEndpointTest {
  @TempDir
  lateinit var temporary: Path

  private fun currentUid(): Int =
    requireNotNull(PeerCheckingUnixBridge.currentProcessUid()) { "Could not read current UID from /proc/self/status" }

  private fun minimalPng(): ByteArray {
    val bytes = ByteArray(40)
    byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10).copyInto(bytes, 0)
    "IHDR".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
    return bytes
  }

  @Test
  fun `Gemini endpoint enforces SO_PEERCRED UID, socket mode 0660, Host, Origin, binding header, route, and body limit`() = runBlocking {
    val registry = WorkspaceRegistry(temporary.resolve("registry"))
    val activity = Activity(temporary.resolve("activity"))
    val pipeline = WorkspaceOperationsPipeline(registry, activity)
    val binding = AtomicReference("binding-abc")
    val external = temporary.resolve("gemini.sock")
    val internal = temporary.resolve("gemini-internal.sock")
    val host = LogicalHost("proxenos-gemini.internal")

    // 1. Wrong peer UID closes the connection before HTTP.
    val wrongUidEndpoint = McpEndpoint(
      pipeline.operationsFor(Origin.Gemini, bindingId = { binding.get() }),
      external,
      host,
      McpClientProfile.Gemini,
      GeminiTransportGuard(
        expectedGatewayUid = currentUid() + 9999,
        expectedBindingId = { binding.get() },
        allowedOrigins = setOf("https://gemini.google.com"),
        maxBodyBytes = 1024,
        internalSocket = internal,
      ),
    )
    wrongUidEndpoint.start()
    try {
      assertEquals("rw-rw----", PosixFilePermissions.toString(Files.getPosixFilePermissions(external)))
      HttpClient(CIO).use { client ->
        assertFails {
          client.post("http://proxenos-gemini.internal/mcp") {
            unixSocket(external.toString())
            header(McpEndpoint.BINDING_HEADER, "binding-abc")
            setBody("{}")
          }
        }
      }
    } finally {
      wrongUidEndpoint.stop()
      assertFalse(Files.exists(external))
    }

    // 2. Authorized peer UID: verify Host, Origin, binding header, route, and body limit.
    val endpoint = McpEndpoint(
      pipeline.operationsFor(Origin.Gemini, bindingId = { binding.get() }),
      external,
      host,
      McpClientProfile.Gemini,
      GeminiTransportGuard(
        expectedGatewayUid = currentUid(),
        expectedBindingId = { binding.get() },
        allowedOrigins = setOf("https://gemini.google.com"),
        maxBodyBytes = 512,
        internalSocket = internal,
      ),
    )
    endpoint.start()
    try {
      HttpClient(CIO).use { client ->
        // Wrong route -> 404
        val notFound = client.post("http://proxenos-gemini.internal/other") {
          unixSocket(external.toString())
          header(McpEndpoint.BINDING_HEADER, "binding-abc")
          setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, notFound.status)

        // Wrong Host -> 403
        val badHost = client.post("http://evil.internal/mcp") {
          unixSocket(external.toString())
          header(McpEndpoint.BINDING_HEADER, "binding-abc")
          setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, badHost.status)

        // Untrusted browser Origin -> 403
        val badOrigin = client.post("http://proxenos-gemini.internal/mcp") {
          unixSocket(external.toString())
          header(HttpHeaders.Origin, "https://evil.example")
          header(McpEndpoint.BINDING_HEADER, "binding-abc")
          setBody("{}")
        }
        assertEquals(HttpStatusCode.Forbidden, badOrigin.status)

        // Missing or forged binding -> 401
        val noBinding = client.post("http://proxenos-gemini.internal/mcp") {
          unixSocket(external.toString())
          setBody("{}")
        }
        assertEquals(HttpStatusCode.Unauthorized, noBinding.status)

        val forgedBinding = client.post("http://proxenos-gemini.internal/mcp") {
          unixSocket(external.toString())
          header(McpEndpoint.BINDING_HEADER, "forged-binding")
          setBody("{}")
        }
        assertEquals(HttpStatusCode.Unauthorized, forgedBinding.status)

        // Oversized body -> 413
        val tooBig = client.post("http://proxenos-gemini.internal/mcp") {
          unixSocket(external.toString())
          header(McpEndpoint.BINDING_HEADER, "binding-abc")
          contentType(ContentType.Application.Json)
          setBody("x".repeat(1024))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, tooBig.status)
      }
    } finally {
      endpoint.stop()
      pipeline.stop()
    }
  }

  @Test
  fun `Gemini and ChatGPT serve all 15 tools over real Unix sockets with independent provider metadata`() = runBlocking {
    val registry = WorkspaceRegistry(temporary.resolve("registry"))
    val activity = Activity(temporary.resolve("activity"))
    val pipeline = WorkspaceOperationsPipeline(registry, activity)
    val root = Files.createDirectories(temporary.resolve("workspace"))
    Files.writeString(root.resolve("hello.txt"), "hello world\n")
    val ws = registry.perform(ManagementAct.Register(root.toString(), "demo"))
    registry.perform(ManagementAct.SetLevel(ws.id, AccessLevel.Command))

    val chatSocket = temporary.resolve("chat.sock")
    val geminiSocket = temporary.resolve("gemini.sock")
    val geminiInternal = temporary.resolve("gemini-internal.sock")
    val chatHost = LogicalHost("proxenos.internal")
    val geminiHost = LogicalHost("proxenos-gemini.internal")

    val chatEndpoint = McpEndpoint(pipeline.operationsFor(Origin.ChatGpt), chatSocket, chatHost, McpClientProfile.ChatGpt)
    val geminiEndpoint = McpEndpoint(
      pipeline.operationsFor(Origin.Gemini, bindingId = { "bind-live" }),
      geminiSocket,
      geminiHost,
      McpClientProfile.Gemini,
      GeminiTransportGuard(
        expectedGatewayUid = currentUid(),
        expectedBindingId = { "bind-live" },
        internalSocket = geminiInternal,
      ),
    )

    chatEndpoint.start()
    geminiEndpoint.start()
    try {
      // Independent rendered catalog fingerprints.
      assertNotEquals(
        renderedCatalogFingerprint(pipeline.catalog, McpClientProfile.ChatGpt),
        renderedCatalogFingerprint(pipeline.catalog, McpClientProfile.Gemini),
      )

      // Connect real MCP client to Gemini Unix socket with gateway binding header.
      HttpClient(CIO).use { http ->
        val transport = StreamableHttpClientTransport(
          client = http,
          url = geminiHost.url,
          requestBuilder = {
            unixSocket(geminiSocket.toString())
            header(McpEndpoint.BINDING_HEADER, "bind-live")
          },
        )
        val client = Client(clientInfo = Implementation(name = "gemini-test", version = "1.0"))
        client.connect(transport)
        try {
          val tools = client.listTools().tools
          assertEquals(15, tools.size)
          // Gemini tools must not carry OpenAI-specific metadata.
          val importTool = tools.single { it.name == "import_attachment" }
          assertNull(importTool.meta?.get("openai/fileParams"))

          // Exercise read, write, edit, command, inline import, and export with vision=true.
          val listed = client.callTool("list_workspaces", emptyMap())
          assertFalse(listed.isError == true)
          assertContains((listed.content.first() as TextContent).text, "demo")

          val written = client.callTool(
            "write_file",
            mapOf("workspace" to "demo", "path" to "out.txt", "content" to "alpha\n", "request_id" to "gm-w1"),
          )
          assertFalse(written.isError == true)
          assertEquals("alpha\n", Files.readString(root.resolve("out.txt")))

          val edited = client.callTool(
            "edit_file",
            mapOf(
              "workspace" to "demo", "path" to "out.txt",
              "old_text" to "alpha", "new_text" to "beta", "request_id" to "gm-e1",
            ),
          )
          assertFalse(edited.isError == true)
          assertEquals("beta\n", Files.readString(root.resolve("out.txt")))

          val cmd = client.callTool(
            "run_command",
            mapOf("workspace" to "demo", "command" to "echo from-gemini", "request_id" to "gm-c1"),
          )
          assertFalse(cmd.isError == true)
          assertContains((cmd.content.first() as TextContent).text, "from-gemini")

          val png = minimalPng()
          val imported = client.callTool(
            "import_attachment",
            mapOf(
              "workspace" to "demo",
              "path" to "img.png",
              "file" to JsonObject(
                mapOf(
                  "mime_type" to JsonPrimitive("image/png"),
                  "inline_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(png)),
                ),
              ),
              "request_id" to "gm-imp1",
            ),
          )
          assertFalse(imported.isError == true)
          assertContentEquals(png, Files.readAllBytes(root.resolve("img.png")))

          val exported = client.callTool(
            "export_file",
            mapOf("workspace" to "demo", "path" to "img.png", "vision" to true),
          )
          assertFalse(exported.isError == true)
          assertEquals(3, exported.content.size) // Text + EmbeddedResource + ImageContent

          // Mid-session Access Level drop to None hides the workspace.
          registry.perform(ManagementAct.SetLevel(ws.id, AccessLevel.None))
          val withheld = client.callTool("read_file", mapOf("workspace" to "demo", "path" to "out.txt"))
          assertTrue(withheld.isError == true)
          assertContains((withheld.content.first() as TextContent).text, "No such Workspace")
        } finally {
          client.close()
        }
      }

      // All Gemini operations were recorded with Origin.Gemini.
      val geminiEntries = activity.entries().filter { it.origin == Origin.Gemini }
      assertTrue(geminiEntries.size >= 6)
    } finally {
      geminiEndpoint.stop()
      chatEndpoint.stop()
      pipeline.stop()
    }
  }
}
