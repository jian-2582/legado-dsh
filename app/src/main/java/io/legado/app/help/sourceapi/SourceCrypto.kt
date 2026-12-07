package io.legado.app.help.sourceapi

import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.*

private fun String.unbase64() = Base64.getDecoder().decode(this)
private fun ByteArray.output(format: Any?, default: String): Any = when (format ?: default) {
    "base64" -> Base64.getEncoder().encodeToString(this)
    "bytes" -> jsBytes()
    "text" -> toString(Charsets.UTF_8)
    else -> throw IllegalArgumentException("output must be base64, bytes or text")
}
private fun ciphertext(input: Any?) = if (input is CharSequence) input.toString().unbase64() else input.bytes()

internal fun cryptoNamespace(defaultKey: () -> SecretKey) = jsObject().apply {
    for ((name, alg) in mapOf("md5" to "MD5", "sha1" to "SHA-1", "sha256" to "SHA-256")) {
        method(name, 1) { it.arg(0).bytes().digest(alg).hex() }
    }
    method("hmac", 3) { args ->
        val alg = when (args.arg(0).string("algorithm").uppercase().replace("-", "")) {
            "MD5" -> "HmacMD5"; "SHA1" -> "HmacSHA1"; "SHA256" -> "HmacSHA256"; "SHA512" -> "HmacSHA512"
            else -> throw IllegalArgumentException("Unsupported HMAC")
        }
        Mac.getInstance(alg).run { init(SecretKeySpec(args.arg(1).bytes(), alg)); doFinal(args.arg(2).bytes()).hex() }
    }
    method("base64Encode", 1) { Base64.getEncoder().encodeToString(it.arg(0).bytes()) }
    method("base64Decode", 1) { it.arg(0).string("base64").unbase64().output(it.arg(1), "bytes") }
    for ((name, encrypt) in listOf("aesEncrypt" to true, "aesDecrypt" to false)) {
        method(name, 2) { args -> aes(encrypt, args.arg(0), args.arg(1).fields(), defaultKey) }
    }
    for ((name, encrypt) in listOf("rsaEncrypt" to true, "rsaDecrypt" to false)) {
        method(name, 3) { args -> rsa(encrypt, args.arg(0), args.arg(1), args.arg(2).fields()) }
    }
    field("protobuf", protobufNamespace())
}

private fun aes(encrypt: Boolean, input: Any?, opts: Map<String, Any?>, defaultKey: () -> SecretKey): Any {
    val mode = (opts["mode"]?.toString() ?: "CBC").uppercase()
    require(mode == "CBC" || mode == "ECB") { "Expected AES CBC or ECB" }
    val rawKey = opts["key"]?.bytes()
    val key = rawKey?.let { SecretKeySpec(it, "AES") } ?: defaultKey()
    val padding = when (opts["padding"] ?: "pkcs7") {
        "none" -> "NoPadding"
        "pkcs7" -> if (rawKey == null && key.format == null) "PKCS7Padding" else "PKCS5Padding"
        else -> throw IllegalArgumentException("Expected pkcs7 or none")
    }
    val cipher = Cipher.getInstance("AES/$mode/$padding")
    val op = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
    val data = if (encrypt) input.bytes() else ciphertext(input)
    val supplied = opts["iv"]?.bytes()
    require(mode == "CBC" || supplied == null) { "ECB has no IV" }
    var offset = 0
    val iv = when {
        mode == "ECB" -> null
        supplied != null -> supplied.also { require(it.size == 16) { "CBC IV must be 16 bytes" } }
        encrypt -> ByteArray(16).also(SecureRandom()::nextBytes)
        else -> { require(data.size >= 16) { "Missing CBC IV prefix" }; offset = 16; data.copyOf(16) }
    }
    if (iv == null) cipher.init(op, key) else cipher.init(op, key, IvParameterSpec(iv))
    val payload = cipher.doFinal(data, offset, data.size - offset)
    return (if (encrypt && iv != null && supplied == null) iv + payload else payload)
        .output(opts["output"], if (encrypt) "base64" else "bytes")
}

private fun rsa(encrypt: Boolean, input: Any?, key: Any?, opts: Map<String, Any?>): Any {
    val label = if (encrypt) "PUBLIC KEY" else "PRIVATE KEY"
    val der = if (key is CharSequence) key.toString().replace("-----BEGIN $label-----", "")
        .replace("-----END $label-----", "").filterNot(Char::isWhitespace).unbase64() else key.bytes()
    val factory = KeyFactory.getInstance("RSA")
    val rsaKey = if (encrypt) factory.generatePublic(X509EncodedKeySpec(der)) else factory.generatePrivate(PKCS8EncodedKeySpec(der))
    val op = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
    val cipher = when (opts["padding"] ?: "oaep-sha256") {
        "oaep-sha256" -> Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
            init(op, rsaKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        }
        "pkcs1" -> Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(op, rsaKey) }
        else -> throw IllegalArgumentException("Unsupported RSA padding")
    }
    return cipher.doFinal(if (encrypt) input.bytes() else ciphertext(input)).output(opts["output"], if (encrypt) "base64" else "bytes")
}
