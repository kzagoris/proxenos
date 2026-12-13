package io.github.kzagoris.proxenos.mcp

import io.github.kzagoris.proxenos.coreapi.*
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.json.*

/** All constraints, including nested ones, are owned by the core catalog. */
internal fun OperationSpec.inputSchema(): ToolSchema = objectSchema(arguments)
internal fun OperationSpec.outputSchema(): ToolSchema? = output?.let { objectSchema(it.properties, it.definitions) }
internal fun OperationSpec.toolAnnotations() = ToolAnnotations(
  readOnlyHint = annotations.readOnly, destructiveHint = annotations.destructive, openWorldHint = annotations.openWorld,
)

/** Provider-specific tool metadata. OpenAI file metadata stays on the ChatGPT profile only. */
internal fun OperationSpec.providerMeta(profile: McpClientProfile): JsonObject? = when (profile) {
  McpClientProfile.ChatGpt -> if (fileArguments.isEmpty()) null else buildJsonObject {
    put("openai/fileParams", JsonArray(fileArguments.map(::JsonPrimitive)))
  }
  McpClientProfile.Gemini -> null
}

/**
 * Fingerprints the actual rendered catalog for [profile] (tool names, descriptions, rendered
 * schemas, annotations, provider metadata, and omissions) independently of ChatGPT's core
 * catalog fingerprint.
 */
fun renderedCatalogFingerprint(catalog: List<OperationSpec>, profile: McpClientProfile = McpClientProfile.Gemini): String {
  val digest = java.security.MessageDigest.getInstance("SHA-256")
  val json = Json { encodeDefaults = true }
  fun field(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    digest.update(java.nio.ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
    digest.update(bytes)
  }
  field(profile.name)
  field(catalog.size.toString())
  for (spec in catalog) {
    field(spec.name)
    field(spec.description)
    field(json.encodeToString(ToolSchema.serializer(), spec.inputSchema()))
    field(spec.outputSchema()?.let { json.encodeToString(ToolSchema.serializer(), it) }.orEmpty())
    field(json.encodeToString(ToolAnnotations.serializer(), spec.toolAnnotations()))
    field(spec.providerMeta(profile)?.toString().orEmpty())
  }
  return java.util.HexFormat.of().formatHex(digest.digest())
}

private fun objectSchema(arguments: List<ArgumentSpec>, definitions: List<ArgumentSpec> = emptyList()) = ToolSchema(
  properties = buildJsonObject { arguments.forEach { put(it.name, it.schema()) } },
  required = arguments.filter { it.required }.map { it.name },
  defs = if (definitions.isEmpty()) null else buildJsonObject { definitions.forEach { put(it.name, it.schema()) } },
)

private fun ArgumentSpec.schema(): JsonObject = buildJsonObject {
  if (reference != null) put("$" + "ref", reference)
  else if (alternatives.isNotEmpty()) put("anyOf", JsonArray(alternatives.map { it.schema() }))
  else {
    val kind = when (type) {
      ArgumentType.Text -> "string"
      ArgumentType.Integer -> "integer"
      ArgumentType.Flag -> "boolean"
      ArgumentType.Array -> "array"
      ArgumentType.Object -> "object"
      ArgumentType.Number -> "number"
    }
    put("type", if (nullable) JsonArray(listOf(JsonPrimitive(kind), JsonPrimitive("null"))) else JsonPrimitive(kind))
    if (type == ArgumentType.Object) {
      put("properties", buildJsonObject { properties.forEach { put(it.name, it.schema()) } })
      put("required", JsonArray(properties.filter { it.required }.map { JsonPrimitive(it.name) }))
    }
  }
  if (description.isNotEmpty()) put("description", description)
  items?.let { put("items", it.schema()) }
  if (enumValues.isNotEmpty()) put("enum", JsonArray(enumValues.map(::JsonPrimitive)))
  minimum?.let { put("minimum", it) }; maximum?.let { put("maximum", it) }
  minItems?.let { put("minItems", it) }; maxItems?.let { put("maxItems", it) }
}
