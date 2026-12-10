package com.example.wps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixieDustEngineTest {

  private val authKey = ByteArray(32) { it.toByte() }
  private val pke = ByteArray(PixieCrypto.PKEY_LEN) { (it * 7 + 3).toByte() }
  private val pkr = ByteArray(PixieCrypto.PKEY_LEN) { (it * 11 + 5).toByte() }
  private val eNonce = ByteArray(16) { (it + 1).toByte() }
  private val rNonce = ByteArray(16) { (it + 101).toByte() }
  private val bssid = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
  private val secret1 = ByteArray(16) { 0x42 }
  private val secret2 = ByteArray(16) { 0x24 }

  private fun psk(pinHalf: String): ByteArray =
    PixieCrypto.hmacSha256(authKey, pinHalf.toByteArray(Charsets.US_ASCII))
      .copyOfRange(0, PixieCrypto.PSK_LEN)

  private fun hash(secret: ByteArray, pinHalf: String): ByteArray =
    PixieCrypto.hmacSha256(authKey, secret + psk(pinHalf) + pke + pkr)

  private fun handshake(
    eS1: ByteArray = secret1,
    eS2: ByteArray = secret2,
    pin: String = "12345670",
  ): WpsHandshake = WpsHandshake(
    pkeHex = PixieCrypto.bytesToHex(pke),
    pkrHex = PixieCrypto.bytesToHex(pkr),
    eHash1Hex = PixieCrypto.bytesToHex(hash(eS1, pin.substring(0, 4))),
    eHash2Hex = PixieCrypto.bytesToHex(hash(eS2, pin.substring(4, 8))),
    eNonceHex = PixieCrypto.bytesToHex(eNonce),
    rNonceHex = PixieCrypto.bytesToHex(rNonce),
    bssidHex = PixieCrypto.bytesToHex(bssid),
    authKeyHex = PixieCrypto.bytesToHex(authKey),
  )

  @Test
  fun `hmac-sha256 matches RFC 4231 test vector`() {
    val key = ByteArray(20) { 0x0b }
    val digest = PixieCrypto.hmacSha256(key, "Hi There".toByteArray())
    assertEquals(
      "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
      PixieCrypto.bytesToHex(digest),
    )
  }

  @Test
  fun `pin checksum completes seven digits`() {
    assertEquals(0, PixieCrypto.pinChecksum(1234567))
    assertEquals("12345670", PixieCrypto.completePin(1234567))
    assertTrue(PixieCrypto.pinValid(12345670))
  }

  @Test
  fun `kdf returns authkey wrapkey and emsk`() {
    val out = PixieCrypto.kdf(authKey)
    assertEquals(96, out.size)
    assertEquals(32, out.copyOfRange(0, 32).size)
  }

  @Test
  fun `crack with known E-S1 and E-S2 recovers pin`() {
    val engine = PixieDustEngine()
    val ctx = PixieDustEngine.Ctx(
      pke = pke,
      pkr = pkr,
      ehash1 = hash(secret1, "1234"),
      ehash2 = hash(secret2, "5670"),
      authKey = authKey,
    )
    val found = engine.crackWithEs(ctx, secret1, secret2)
    assertNotNull(found)
    assertEquals("12345670", found!!.pin)
    assertEquals(PixieCrypto.bytesToHex(psk("1234")), PixieCrypto.bytesToHex(found.psk1))
    assertEquals(PixieCrypto.bytesToHex(psk("5670")), PixieCrypto.bytesToHex(found.psk2))
  }

  @Test
  fun `ralink mode with zero secret nonces finds pin end to end`() {
    val engine = PixieDustEngine()
    val hs = handshake(eS1 = ByteArray(16), eS2 = ByteArray(16), pin = "00001234")
    val outcome = engine.crack(hs, modes = listOf(PixieMode.RALINK))
    assertTrue("Ожидался найденный PIN, получено: $outcome", outcome is PixieOutcome.Found)
    assertEquals("00001234", (outcome as PixieOutcome.Found).result.pin)
    assertEquals(PixieMode.RALINK, outcome.result.mode)
  }

  @Test
  fun `invalid handshake returns error`() {
    val engine = PixieDustEngine()
    val outcome = engine.crack(handshake().copy(pkeHex = "00"))
    assertTrue(outcome is PixieOutcome.Error)
  }

  @Test
  fun `wash output parsing`() {
    val manager = FakeManager()
    val text = """
      BSSID               Ch  dBm  WPS  Lck  Vendor    ESSID
      -----------------------------------------------------------------
      00:11:22:33:44:55    6  -52  2.0  No   Broadcom  HomeNet
      AA:BB:CC:DD:EE:FF   11  -70  1.0  Yes  Ralink    Office
    """.trimIndent()
    val aps = manager.fetchWash(text)
    assertEquals(2, aps.size)
    assertEquals("HomeNet", aps[0].ssid)
    assertEquals(6, aps[0].channel ?: -1)
    assertTrue(aps[1].locked)
  }

  @Test
  fun `reaver output parsing finds pin psk and ssid`() {
    val manager = FakeManager()
    val text = """
      [+] Pin cracked in 21 seconds
      [+] WPS PIN: '12345670'
      [+] WPA PSK: 'super-secret'
      [+] AP SSID: 'HomeNet'
    """.trimIndent()
    val parsed = manager.fetchReaver(text)
    assertEquals("12345670", parsed.pin)
    assertEquals("super-secret", parsed.psk)
    assertEquals("HomeNet", parsed.ssid)
  }

  /** Обёртка для доступа к парсерам без корневого shell. */
  private class FakeManager {
    private val manager by lazy {
      WpsAttackManager(com.example.RootExecutor(), com.example.NoOpBinaryExtractor)
    }

    fun fetchWash(text: String) = manager.parseWashOutput(text)
    fun fetchReaver(text: String) = manager.parseReaverOutput(text)
  }
}
