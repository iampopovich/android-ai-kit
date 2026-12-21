package io.github.iampopovich.aikit.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Explains a property (or a class) to the model; goes into the JSON schema as `description`. */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
public annotation class AiDescription(val value: String)

/**
 * JSON schema of a `@Serializable` class, for tool arguments and structured answers. Supported: primitives,
 * enums, lists, string-keyed maps, nested classes, nullable and optional properties. Recursive and polymorphic
 * classes are refused with a clear error, because providers do not accept them uniformly.
 */
@OptIn(ExperimentalSerializationApi::class)
public object JsonSchema {
    public fun of(descriptor: SerialDescriptor): JsonObject {
        require(descriptor.kind == StructureKind.CLASS || descriptor.kind == StructureKind.OBJECT) {
            "${descriptor.serialName}: a class with properties is required at the top level"
        }
        return schema(descriptor, emptyList())
    }

    private fun schema(d: SerialDescriptor, path: List<String>): JsonObject {
        if (d.isInline) return schema(d.getElementDescriptor(0), path)
        val fields: Map<String, JsonElement> = when (val kind = d.kind) {
            PrimitiveKind.BOOLEAN -> type("boolean")
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> type("integer")
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")
            SerialKind.ENUM -> type("string") + ("enum" to JsonArray(d.elementNames.map(::JsonPrimitive)))
            StructureKind.LIST -> type("array") + ("items" to schema(d.getElementDescriptor(0), path))
            StructureKind.MAP -> {
                require(d.getElementDescriptor(0).kind == PrimitiveKind.STRING) { "${path.joinToString(".")}: only maps with String keys are supported" }
                type("object") + ("additionalProperties" to schema(d.getElementDescriptor(1), path))
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val id = d.serialName.removeSuffix("?")
                require(id !in path) { "$id: recursive classes are not supported" }
                val properties = (0 until d.elementsCount).associate { i ->
                    val name = d.getElementName(i)
                    val own = schema(d.getElementDescriptor(i), path + id)
                    val text = d.getElementAnnotations(i).filterIsInstance<AiDescription>().firstOrNull()?.value
                    name to if (text == null) own else JsonObject(own + ("description" to JsonPrimitive(text)))
                }
                type("object") + mapOf(
                    "properties" to JsonObject(properties),
                    "required" to JsonArray((0 until d.elementsCount).filterNot { d.isElementOptional(it) }.map { JsonPrimitive(d.getElementName(it)) }),
                )
            }
            is PolymorphicKind, SerialKind.CONTEXTUAL -> throw IllegalArgumentException("${d.serialName}: $kind classes are not supported")
        }
        val described = d.annotations.filterIsInstance<AiDescription>().firstOrNull()?.let { fields + ("description" to JsonPrimitive(it.value)) } ?: fields
        return JsonObject(if (d.isNullable) nullable(described) else described)
    }

    private fun type(name: String): Map<String, JsonElement> = mapOf("type" to JsonPrimitive(name))

    private fun nullable(fields: Map<String, JsonElement>): Map<String, JsonElement> =
        fields + ("type" to JsonArray(listOf(fields.getValue("type"), JsonPrimitive("null"))))
}
