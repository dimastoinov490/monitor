package com.example.wps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AircrackManagerTest {

  @Test
  fun parsesKeyFound() {
    val output = """
      Opening capture.cap
      Read 1234 packets.
      KEY FOUND! [ super-secret ]
    """.trimIndent()
    assertEquals("super-secret", AircrackCracker.parseKey(output))
  }

  @Test
  fun parsesKeyWithSpaces() {
    val output = "KEY FOUND! [ my pass word ]"
    assertEquals("my pass word", AircrackCracker.parseKey(output))
  }

  @Test
  fun returnsNullWhenNoKey() {
    assertNull(AircrackCracker.parseKey("Passphrase not in dictionary.\nQuitting aircrack-ng..."))
  }

  @Test
  fun buildsArgsWithBssidAndEssid() {
    val args = AircrackCracker.buildArgs(
      capturePath = "/data/local/tmp/wm_crack/handshake.cap",
      wordlistPath = "/data/local/tmp/wm_crack/wordlist.txt",
      bssid = "AA:BB:CC:DD:EE:FF",
      essid = "HomeNet",
    )
    assertTrue(args.contains("-w \"/data/local/tmp/wm_crack/wordlist.txt\""))
    assertTrue(args.contains("-b \"AA:BB:CC:DD:EE:FF\""))
    assertTrue(args.contains("-e \"HomeNet\""))
    assertTrue(args.endsWith("\"/data/local/tmp/wm_crack/handshake.cap\""))
  }

  @Test
  fun buildsArgsWithoutBssid() {
    val args = AircrackCracker.buildArgs("/tmp/a.cap", "/tmp/w.txt")
    assertEquals("-w \"/tmp/w.txt\" \"/tmp/a.cap\"", args)
  }
}
