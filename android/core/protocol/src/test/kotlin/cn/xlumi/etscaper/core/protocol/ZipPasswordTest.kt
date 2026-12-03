package cn.xlumi.etscaper.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** 试卷包密码推导：尾部 336 字节、双签名、"大写 hex 的 ASCII 再 md5" 这三步。 */
class ZipPasswordTest {

    private fun footer(): ByteArray {
        val bytes = ByteArray(EtsConfig.ZIP_FOOTER_SIZE)
        "MSTCHINA".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        // 种子 footer[16:144] = 0..127
        for (index in 0 until 128) {
            bytes[16 + index] = index.toByte()
        }
        return bytes
    }

    private fun md5Upper(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        return digest.joinToString("") { "%02X".format(it.toInt() and 0xFF) }.uppercase()
    }

    @Test
    fun `first hop matches python for the same seed`() {
        val password = ZipPassword.passwordFromFooter(footer())
        assertNotNull(password)
        // python: hashlib.md5(bytes(range(128))).hexdigest().upper()
        assertEquals("37EFF01866BA3F538421B30B7CBEFCAC", password!!.substring(0, 32))
    }

    @Test
    fun `password is 64 chars of two chained md5`() {
        val password = ZipPassword.passwordFromFooter(footer())!!
        assertEquals(64, password.length)
        val first = password.substring(0, 32)
        // 第二步的输入是大写 hex 的 ASCII，不是原始种子——这条错了就解不开
        assertEquals(md5Upper(first.toByteArray(Charsets.US_ASCII)), password.substring(32))
    }

    @Test
    fun `unsigned footer yields null password`() {
        val bytes = ByteArray(EtsConfig.ZIP_FOOTER_SIZE) { 0x41 }
        assertNull(ZipPassword.passwordFromFooter(bytes))
        assertTrue(!ZipPassword.isSignedFooter(bytes))
    }

    @Test
    fun `second signature alone is enough`() {
        val bytes = ByteArray(EtsConfig.ZIP_FOOTER_SIZE) { 0x00 }
        "EPLAT".toByteArray(Charsets.US_ASCII).copyInto(bytes, 144)
        for (index in 0 until 128) {
            bytes[16 + index] = index.toByte()
        }
        assertTrue(ZipPassword.isSignedFooter(bytes))
        assertEquals(64, ZipPassword.passwordFromFooter(bytes)!!.length)
    }

    @Test
    fun `logical size drops the signature block only when signed`() {
        val signed = ZipPassword.logicalSize(1000L, footer())
        assertEquals(1000L - EtsConfig.ZIP_FOOTER_SIZE, signed)
        val unsigned = ZipPassword.logicalSize(1000L, ByteArray(EtsConfig.ZIP_FOOTER_SIZE) { 0x41 })
        assertEquals(1000L, unsigned)
    }
}
