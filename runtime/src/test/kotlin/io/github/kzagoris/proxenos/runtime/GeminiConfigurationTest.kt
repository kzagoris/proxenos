package io.github.kzagoris.proxenos.runtime

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class GeminiConfigurationTest {
  @TempDir
  lateinit var temporary: Path

  private val home get() = temporary.resolve("home")
  private val runtimeDir get() = temporary.resolve("run")
  private val configFile get() = home.resolve(".config/proxenos/config.toml")

  private fun env(vararg extra: Pair<String, String>): Map<String, String> = mapOf(
    "HOME" to home.toString(),
    "XDG_RUNTIME_DIR" to runtimeDir.toString(),
    "PATH" to temporary.resolve("empty-path").toString(),
  ) + extra

  private fun writeToml(content: String) {
    Files.createDirectories(configFile.parent)
    Files.writeString(configFile, content.trimIndent() + "\n")
  }

  @Test
  fun `Gemini-only installation starts without OpenAI credentials or tunnel-client`() {
    val geminiSocket = runtimeDir.resolve("gemini/mcp.sock")
    writeToml(
      """
      gemini_socket = "$geminiSocket"
      gemini_gateway_uid = 995
      gemini_logical_host = "gemini.local"
      gemini_allowed_origins = "https://gemini.google.com"
      """,
    )
    val sourced = sourceConfiguration(env())
    assertNull(sourced.credentials)
    assertFalse(sourced.config.openaiConfigured)
    assertTrue(sourced.config.geminiConfigured)
    assertNull(sourced.config.mcpSocket)
    assertNull(sourced.config.tunnelExecutable)
    assertEquals(geminiSocket, sourced.config.geminiSocket)
    assertEquals(995, sourced.config.geminiGatewayUid)
    assertEquals("gemini.local", sourced.geminiLogicalHost.name)
    assertEquals(listOf("https://gemini.google.com"), sourced.config.geminiAllowedOrigins)
  }

  @Test
  fun `invalid explicitly enabled OpenAI config is refused without falling back to Gemini-only`() {
    val geminiSocket = runtimeDir.resolve("gemini/mcp.sock")
    writeToml(
      """
      mcp_socket = "${runtimeDir.resolve("proxenos/mcp.sock")}"
      gemini_socket = "$geminiSocket"
      gemini_gateway_uid = 995
      """,
    )
    // OpenAI mcp_socket was explicitly set, so missing OpenAI credentials must be refused.
    assertFailsWith<StartRefused> { sourceConfiguration(env()) }
  }

  @Test
  fun `partial Gemini configuration is refused`() {
    writeToml("""gemini_socket = "${runtimeDir.resolve("gemini/mcp.sock")}"""")
    val missingUid = assertFailsWith<StartRefused> { sourceConfiguration(env()) }
    assertContains(missingUid.message!!, "gemini_gateway_uid")

    writeToml("gemini_gateway_uid = 995")
    val missingSock = assertFailsWith<StartRefused> { sourceConfiguration(env()) }
    assertContains(missingSock.message!!, "gemini_socket")
  }

  @Test
  fun `socket collision between gemini_socket and control_socket is refused`() {
    val shared = runtimeDir.resolve("proxenos/control.sock")
    writeToml(
      """
      control_socket = "$shared"
      gemini_socket = "$shared"
      gemini_gateway_uid = 995
      """,
    )
    val refused = assertFailsWith<StartRefused> { sourceConfiguration(env()) }
    assertContains(refused.message!!, "collision")
  }

  @Test
  fun `oversized gemini_socket path is refused before bind`() {
    val deep = runtimeDir.resolve("g".repeat(120)).resolve("mcp.sock")
    writeToml(
      """
      gemini_socket = "$deep"
      gemini_gateway_uid = 995
      """,
    )
    val refused = assertFailsWith<StartRefused> { sourceConfiguration(env()) }
    assertContains(refused.message!!, "108")
  }
}
