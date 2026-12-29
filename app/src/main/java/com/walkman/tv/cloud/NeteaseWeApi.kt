package com.walkman.tv.cloud

import android.util.Base64
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** NetEase's double AES + RSA (`weapi`) and AES-ECB (`eapi`) form envelopes. */
internal object NeteaseWeApi {
    private const val NONCE = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val EAPI_KEY = "e82ckenh8dichen8"
    private const val EAPI_DELIMITER = "-36cd479b6b5-"
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val MODULUS =
        "e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152" +
        "b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557" +
        "c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047" +
        "b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    private val random = SecureRandom()
    private val exponent = BigInteger("10001", 16)
    private val modulus = BigInteger(MODULUS, 16)

    fun encode(json: String): Pair<String, String> {
        val secret = buildString {
            repeat(16) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
        val first = aes(json, NONCE)
        val params = aes(first, secret)
        val reversed = secret.toByteArray(Charsets.UTF_8).reversedArray()
        val encSecKey = BigInteger(1, reversed).modPow(exponent, modulus)
            .toString(16).padStart(256, '0')
        return params to encSecKey
    }

    /**
     * NetEase EAPI AES-128-ECB form envelope (`params=<HEX>`), pure JVM so unit tests can
     * verify it directly without Android Base64.
     */
    fun encodeEapi(url: String, json: String): String {
        val message = "nobody${url}use${json}md5forencrypt"
        val digest = MessageDigest.getInstance("MD5")
            .digest(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val payload = "$url$EAPI_DELIMITER$json$EAPI_DELIMITER$digest"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(EAPI_KEY.toByteArray(Charsets.UTF_8), "AES"))
        return cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
    }

    private fun aes(value: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(IV.toByteArray(Charsets.UTF_8)))
        return Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
}
