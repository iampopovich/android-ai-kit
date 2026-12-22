# Applied to the host app's R8 run.

## Ktor (under Koog): the HTTP engine and the JSON extension are discovered with ServiceLoader.
-keep class io.ktor.client.engine.okhttp.OkHttpEngineContainer { *; }
-keep class io.ktor.serialization.kotlinx.json.KotlinxSerializationJsonExtensionProvider { *; }

## Koog ships no rules; its clients look up serializers of their DTOs through serializer(KType).
-keep class ai.koog.prompt.** { *; }
-keep class ai.koog.http.** { *; }

## LiteRT-LM ships no rules, and its native code finds classes and callbacks by name. A host may leave the engine out.
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
