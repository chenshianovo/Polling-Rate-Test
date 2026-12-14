package com.gamepad.rate;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;
import static org.junit.Assert.*;

public class UpdateErrorsTest {
    @Test public void wrappedDnsFailureIsNotReportedAsLatestVersionOrTimeout() {
        IOException error = new IOException("request failed", new UnknownHostException("api.github.com"));
        String text = UpdateErrors.describe(error);
        assertTrue(UpdateErrors.canRetry(error));
        assertTrue(UpdateErrors.isDnsFailure(error));
        assertTrue(text.contains("域名"));
        assertFalse(text.contains("最新版本"));
        assertFalse(text.contains("超时"));
        assertFalse(text.contains("Unable to resolve"));
    }

    @Test public void temporaryConnectionAndServerErrorsCanRetry() {
        assertTrue(UpdateErrors.canRetry(new SocketTimeoutException()));
        assertTrue(UpdateErrors.canRetry(new ConnectException()));
        assertTrue(UpdateErrors.canRetry(new IOException(new SocketException("reset"))));
        assertTrue(UpdateErrors.canRetry(new EOFException()));
        assertFalse(UpdateErrors.isDnsFailure(new SocketTimeoutException()));
        assertTrue(UpdateErrors.describe(new EOFException()).contains("中断"));
        for (int status : new int[] {408, 500, 502, 503, 504}) {
            assertTrue(UpdateErrors.canRetry(new UpdateErrors.HttpFailure(status)));
        }
    }

    @Test public void serverBackoffAndPermanentFailuresDoNotRetry() {
        for (int status : new int[] {400, 401, 403, 404, 429, 501}) {
            assertFalse(UpdateErrors.canRetry(new UpdateErrors.HttpFailure(status)));
        }
        assertFalse(UpdateErrors.canRetry(new UpdateErrors.HttpFailure(503, true)));
        SSLHandshakeException tls = new SSLHandshakeException("TLS failed");
        tls.initCause(new SocketException("reset"));
        assertFalse(UpdateErrors.canRetry(new IOException(tls)));
        assertFalse(UpdateErrors.canRetry(new IOException("安装包校验失败")));
        assertFalse(UpdateErrors.canRetry(new IOException("操作已取消")));
    }

    @Test public void timeoutTlsAndRateLimitHaveDifferentRecoveryMessages() {
        assertTrue(UpdateErrors.describe(new SocketTimeoutException()).contains("超时"));
        assertTrue(UpdateErrors.describe(new SSLHandshakeException("TLS failed")).contains("证书"));
        assertTrue(UpdateErrors.describe(new UpdateErrors.HttpFailure(429)).contains("限制访问"));
        assertTrue(UpdateErrors.describe(new UpdateErrors.HttpFailure(404)).contains("不存在"));
        assertEquals("安装包校验失败", UpdateErrors.describe(new IOException("安装包校验失败")));
    }
}
