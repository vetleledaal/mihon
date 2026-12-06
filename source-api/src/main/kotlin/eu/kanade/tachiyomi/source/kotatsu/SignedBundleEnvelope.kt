package eu.kanade.tachiyomi.source.kotatsu

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

internal data class SignedBundlePayload(
    val format: Int,
    val api: Int,
    val version: Int,
    val revision: String,
    val minSdk: Int,
    val file: String,
    val size: Long,
    val sha256: String,
    val dex: List<SignedDex>,
)

internal data class SignedDex(
    val name: String,
    val size: Long,
    val sha256: String,
)

internal object SignedBundleEnvelope {
    fun parsePayload(root: JsonObject): SignedBundlePayload? {
        val payloadText = runCatching {
            String(Base64.getDecoder().decode(root["payload"]?.jsonPrimitive?.content.orEmpty()), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val payload = runCatching {
            kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.parseToJsonElement(payloadText) as? JsonObject
        }.getOrNull() ?: return null

        fun int(name: String): Int? = payload[name]?.jsonPrimitive?.content?.toIntOrNull()
        fun long(name: String): Long? = payload[name]?.jsonPrimitive?.content?.toLongOrNull()
        fun string(name: String): String? = payload[name]?.jsonPrimitive?.content

        val dexElements = payload["dex"] as? kotlinx.serialization.json.JsonArray ?: return null
        val dex = dexElements.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            SignedDex(
                name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                size = obj["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@mapNotNull null,
                sha256 = obj["sha256"]?.jsonPrimitive?.content ?: return@mapNotNull null,
            )
        }
        if (dex.size != dexElements.size || dex.map { it.name }.toSet().size != dex.size) return null

        val format = int("format") ?: return null
        val api = int("api") ?: return null
        val version = int("version") ?: return null
        val minSdk = int("minSdk") ?: return null
        val revision = string("revision") ?: return null
        val file = string("file") ?: return null
        val size = long("size") ?: return null
        val sha256 = string("sha256") ?: return null
        if (format != 1 || api < 1 || version < 1 || minSdk < 1 || size < 1) return null
        if (dex.isEmpty() || dex.size > 16) return null
        if (!file.matches(Regex("[A-Za-z0-9._-]{1,120}\\.zip"))) return null
        if (!sha256.matches(Regex("[0-9a-f]{64}"))) return null
        if (!revision.matches(Regex("[A-Za-z0-9._-]{1,64}"))) return null
        if (dex.any {
                it.size < 1 || !it.name.matches(Regex("classes[0-9]{0,2}\\.dex")) ||
                    !it.sha256.matches(Regex("[0-9a-f]{64}"))
            }
        ) {
            return null
        }

        return SignedBundlePayload(format, api, version, revision, minSdk, file, size, sha256, dex)
    }

    fun verifyEnvelope(root: JsonObject, payload: SignedBundlePayload, publicKey: PublicKey): Boolean {
        return verifyEnvelope(root, payload, setOf(publicKey))
    }

    fun verifyEnvelope(
        root: JsonObject,
        payload: SignedBundlePayload,
        publicKeys: Iterable<PublicKey>,
    ): Boolean {
        val trustedKeys = publicKeys.toList()
        if (trustedKeys.isEmpty()) return false

        val payloadText = runCatching {
            Base64.getDecoder().decode(root["payload"]?.jsonPrimitive?.content.orEmpty())
        }.getOrNull() ?: return false
        val signatureBytes = runCatching {
            Base64.getDecoder().decode(root["signature"]?.jsonPrimitive?.content.orEmpty())
        }.getOrNull() ?: return false
        return trustedKeys.any { publicKey ->
            val signature = try {
                Signature.getInstance("SHA256withECDSA").apply {
                    initVerify(publicKey)
                    update(payloadText)
                }
            } catch (_: Exception) {
                null
            } ?: return@any false

            runCatching { signature.verify(signatureBytes) }.getOrDefault(false)
        }
    }
}
