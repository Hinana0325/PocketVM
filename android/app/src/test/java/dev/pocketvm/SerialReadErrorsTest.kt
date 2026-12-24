package dev.pocketvm

import dev.pocketvm.runtime.SerialReadErrors
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * 串口读异常判读：LocalSocket 的读超时是 `IOException("Try again")`（真机实测），
 * 只说明客户机没说话，不能像坏 socket 那样把 watcher 计数退掉。
 */
class SerialReadErrorsTest {

    @Test
    fun `local socket eagain message counts as idle timeout`() {
        assertTrue(SerialReadErrors.isIdleTimeout(IOException("Try again")))
        assertTrue(SerialReadErrors.isIdleTimeout(IOException("try again")))
        assertTrue(SerialReadErrors.isIdleTimeout(SocketTimeoutException("timeout")))
    }

    @Test
    fun `real socket failures are not idle timeouts`() {
        assertFalse(SerialReadErrors.isIdleTimeout(IOException("Broken pipe")))
        assertFalse(SerialReadErrors.isIdleTimeout(IOException("Bad file descriptor")))
        assertFalse(SerialReadErrors.isIdleTimeout(IOException("Connection reset by peer")))
        assertFalse(SerialReadErrors.isIdleTimeout(RuntimeException("boom")))
        assertFalse(SerialReadErrors.isIdleTimeout(IOException()))
    }

    @Test
    fun `wrapped idle timeout in the cause chain is still an idle timeout`() {
        assertTrue(SerialReadErrors.isIdleTimeout(IOException("read failed", IOException("Try again"))))
        assertTrue(SerialReadErrors.isIdleTimeout(RuntimeException("outer", SocketTimeoutException("t"))))
        assertFalse(SerialReadErrors.isIdleTimeout(IOException("outer", IOException("EPIPE"))))
    }
}