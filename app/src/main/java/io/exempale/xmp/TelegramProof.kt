package io.exempale.xmp

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.json.*

internal data class TelegramIdentity(val id: Long, val name: String)

internal fun verifyTelegramProof(
    proof: String, nonce: String?, issued: Long, now: Long,
    publicKey: String = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAENt6OQJ5HcBQWT/dvUIxU2fumUK2XmBEtc0H9VrNogQ1oBcb6TqnyAYjLGfbfS/mlNRquNbmZDCa494eZCJTOZg==",
): TelegramIdentity? = runCatching {
    require(nonce != null && now - issued in 0..600 && proof.length <= 2048)
    val parts = proof.split('.')
    require(parts.size == 3 && parts[0] == "XMP1")
    val key = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))
    )
    val verifier = Signature.getInstance("SHA256withECDSA")
    verifier.initVerify(key)
    verifier.update(proof.substringBeforeLast('.').toByteArray())
    val decoder = Base64.getUrlDecoder()
    require(verifier.verify(decoder.decode(parts[2])))
    val data = Json.parseToJsonElement(decoder.decode(parts[1]).decodeToString()).jsonArray
    require(data.size == 4 && data[0].jsonPrimitive.content == nonce)
    val timestamp = data[3].jsonPrimitive.long
    require(now - timestamp in -60..300 && timestamp >= issued - 60)
    TelegramIdentity(data[1].jsonPrimitive.long.also { require(it > 0) }, data[2].jsonPrimitive.content)
}.getOrNull()
