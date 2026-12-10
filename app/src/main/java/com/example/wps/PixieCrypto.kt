package com.example.wps

import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Криптографические примитивы WPS / pixiewps:
 * SHA-256, HMAC-SHA-256, KDF (Wi-Fi Easy and Secure Key Derivation),
 * AES-128-CBC для расшифровки M5/M7 и контрольная цифра WPS PIN.
 */
object PixieCrypto {
  const val PKEY_LEN = 192
  const val NONCE_LEN = 16
  const val HASH_LEN = 32
  const val AUTHKEY_LEN = 32
  const val KEYWRAPKEY_LEN = 16
  const val PSK_LEN = 16
  const val BSSID_LEN = 6
  const val PIN_LEN = 8

  /** DH group 5 (1536-bit MODP, RFC 3526), который использует WPS. */
  val DH_GROUP5_PRIME: ByteArray = hexToBytes(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
      "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
      "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
      "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
      "98DA48361C55D9A69A163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
      "9ED529077096966D670C354E4ABC9804F1746C08CA237327FFFFFFFFFFFFFFFF",
  )!!

  private val KDF_SALT = "Wi-Fi Easy and Secure Key Derivation".toByteArray(Charsets.US_ASCII)
  private const val KDF_BITS = (AUTHKEY_LEN + KEYWRAPKEY_LEN + 32) * 8

  fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

  fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
  }

  fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    for (part in parts) mac.update(part)
    return mac.doFinal()
  }

  /** KDF из WPS: 96 байт (AuthKey 32 | KeyWrapKey 16 | EMSK 32 | 16 запасных). */
  fun kdf(kdk: ByteArray): ByteArray {
    require(kdk.size == HASH_LEN) { "KDK должен быть 32 байта" }
    val out = ByteArray(HASH_LEN * 3)
    for (i in 1..3) {
      val counter = byteArrayOf(0, 0, 0, i.toByte())
      val bits = byteArrayOf(
        (KDF_BITS ushr 24).toByte(),
        (KDF_BITS ushr 16).toByte(),
        (KDF_BITS ushr 8).toByte(),
        KDF_BITS.toByte(),
      )
      System.arraycopy(hmacSha256(kdk, counter, KDF_SALT, bits), 0, out, (i - 1) * HASH_LEN, HASH_LEN)
    }
    return out
  }

  /** Контрольная цифра WPS PIN (последняя цифра 8-значного PIN). */
  fun pinChecksum(pin: Int): Int {
    var value = pin
    var acc = 0
    while (value != 0) {
      acc += 3 * (value % 10)
      value /= 10
      acc += value % 10
      value /= 10
    }
    return (10 - acc % 10) % 10
  }

  fun pinValid(pin: Int): Boolean = pinChecksum(pin / 10) == pin % 10

  /** PIN с контрольной цифрой: 7 цифр -> 8 цифр. */
  fun completePin(first7: Int): String {
    val body = first7.coerceIn(0, 9_999_999)
    val checksum = pinChecksum(body)
    return "%07d%d".format(body, checksum)
  }

  /** AES-128-CBC без выравнивания. Возвращает null при ошибке. */
  fun aes128CbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray? {
    if (key.size != 16 || iv.size != 16 || data.isEmpty() || data.size % 16 != 0) return null
    return runCatching {
      val cipher = Cipher.getInstance("AES/CBC/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
      cipher.doFinal(data)
    }.getOrNull()
  }

  /** Расшифровка Encrypted Settings (M5/M7): первые 16 байт — IV, далее AES-CBC + PKCS#5 padding. */
  fun decryptEncryptedSettings(keyWrapKey: ByteArray, encrypted: ByteArray): ByteArray? {
    if (encrypted.size < 32 || encrypted.size % 16 != 0) return null
    val iv = encrypted.copyOfRange(0, 16)
    val body = encrypted.copyOfRange(16, encrypted.size)
    val plain = aes128CbcDecrypt(keyWrapKey, iv, body) ?: return null
    if (plain.isEmpty()) return null
    val pad = plain.last().toInt() and 0xFF
    if (pad == 0 || pad > plain.size) return null
    for (i in 0 until pad) {
      if ((plain[plain.size - 1 - i].toInt() and 0xFF) != pad) return null
    }
    return plain.copyOfRange(0, plain.size - pad)
  }

  /** Поиск TLV-атрибута WPS (id: 2 байта BE, длина: 2 байта BE). */
  fun findAttribute(data: ByteArray, id: Int): ByteArray? {
    var offset = 0
    while (offset + 4 <= data.size) {
      val tag = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
      val len = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
      if (offset + 4 + len > data.size) return null
      if (tag == id) return data.copyOfRange(offset + 4, offset + 4 + len)
      offset += 4 + len
    }
    return null
  }

  /** modPow(base, exp, mod) с результатом, дополненным нулями слева до 192 байт. */
  fun modExp(base: ByteArray, exponent: ByteArray, modulus: ByteArray, outLen: Int = PKEY_LEN): ByteArray {
    val result = BigInteger(1, base).modPow(BigInteger(1, exponent), BigInteger(1, modulus)).toByteArray()
    val unsigned = if (result.size > 1 && result[0] == 0.toByte()) result.copyOfRange(1, result.size) else result
    if (unsigned.size >= outLen) return unsigned.copyOfRange(unsigned.size - outLen, unsigned.size)
    return ByteArray(outLen - unsigned.size) + unsigned
  }

  fun hexToBytes(hex: String): ByteArray? {
    val cleaned = cleanHex(hex)
    if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
    if (!cleaned.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
    return ByteArray(cleaned.length / 2) { i ->
      cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  fun cleanHex(hex: String): String =
    hex.trim().lowercase()
      .removePrefix("0x")
      .replace(":", "")
      .replace("-", "")
      .replace(" ", "")
      .replace("\n", "")

  fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

  fun intToHex4(value: Long): String = "%08x".format(value and 0xFFFFFFFFL)
}
