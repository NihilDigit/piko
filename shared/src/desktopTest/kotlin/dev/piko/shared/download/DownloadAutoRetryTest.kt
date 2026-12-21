package dev.piko.shared.download

import dev.piko.shared.media.TRANSCODE_GONE_MESSAGE
import io.github.nihildigit.pikpak.PikPakException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.file.AccessDeniedException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadAutoRetryTest {

    @Test
    fun retriesTruncatedStreamWrappedInPikPakException() {
        val cause = ProtocolException("unexpected end of stream")
        val wrapped = PikPakException(-1, "download failed at offset 148635648", cause = cause)
        assertTrue(isRetryableDownloadTransferError(wrapped))
    }

    @Test
    fun retriesTimeoutsAndTransientHttpStatuses() {
        assertTrue(isRetryableDownloadTransferError(SocketTimeoutException("Read timed out")))
        assertTrue(isRetryableDownloadTransferError(PikPakException(503, "service unavailable", httpStatus = 503)))
        assertTrue(isRetryableDownloadTransferError(PikPakException(429, "rate limited", httpStatus = 429)))
        assertTrue(isRetryableDownloadTransferError(PikPakException(408, "request timeout", httpStatus = 408)))
    }

    @Test
    fun doesNotRetryPermanentHttpOrLocalFilesystemErrors() {
        assertFalse(isRetryableDownloadTransferError(PikPakException(404, "not found", httpStatus = 404)))
        assertFalse(isRetryableDownloadTransferError(PikPakException(403, "forbidden", httpStatus = 403)))
        assertFalse(isRetryableDownloadTransferError(AccessDeniedException("target.mp4")))
        assertFalse(isRetryableDownloadTransferError(IOException("No space left on device")))
        assertFalse(isRetryableDownloadTransferError(IllegalStateException(TRANSCODE_GONE_MESSAGE)))
        assertFalse(isRetryableDownloadTransferError(IllegalArgumentException("bad argument")))
    }
}
