package com.testingbot.tunnel.integration;

import com.testingbot.tunnel.App;
import com.testingbot.tunnel.Await;
import com.testingbot.tunnel.HttpProxy;
import com.testingbot.tunnel.TestPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The proxy's own failure lines, as opposed to {@code HttpLogHandler}'s, redact the request
 * target.
 *
 * <p>{@code TunnelProxyHandler} logs a failed exchange and a refused loop whatever
 * {@code --log-http} says, and it used to log the raw URI: one failed request produced a
 * redacted line from {@code HttpLogHandler} and an unredacted one beside it, so an
 * {@code access_token} or a presigned URL's signature reached the log in clear -- under
 * {@code --log-http none} as well. Reported externally against 5.2.
 */
class ProxyFailureLogRedactionTest {

    private static final String SECRETS =
            "X-Amz-Credential=AKIAEXAMPLE%2F20261209&X-Amz-Signature=SIG123"
                    + "&access_token=TOK123&api_key=KEY123&page=2";

    private HttpProxy httpProxy;
    private int proxyPort;
    private Capturing captured;
    private Logger proxyLogger;

    private static final class Capturing extends Handler {
        private final SimpleFormatter formatter = new SimpleFormatter();
        private final List<String> lines = new ArrayList<>();

        @Override
        public synchronized void publish(LogRecord record) {
            lines.add(formatter.formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        synchronized String matching(String needle) {
            return String.join("\n", lines.stream().filter(l -> l.contains(needle)).toList());
        }

        synchronized String all() {
            return String.join("\n", lines);
        }
    }

    private void startProxy(String logHttp) throws Exception {
        proxyPort = TestPorts.free();
        App app = new App();
        app.setJettyPort(proxyPort);
        app.setClientKey("test_key");
        app.setClientSecret("test_secret");
        if (logHttp != null) {
            app.setLogHttp(logHttp);
        }
        captured = new Capturing();
        // The package logger, so both TunnelProxyHandler and HttpLogHandler are seen.
        proxyLogger = Logger.getLogger("com.testingbot.tunnel.proxy");
        proxyLogger.addHandler(captured);
        proxyLogger.setLevel(Level.ALL);
        httpProxy = new HttpProxy(app);
        for (int i = 0; i < 100; i++) {
            try (Socket ignored = new Socket("127.0.0.1", proxyPort)) {
                return;
            } catch (IOException retry) {
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException("Proxy did not start on port " + proxyPort);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (proxyLogger != null) {
            proxyLogger.removeHandler(captured);
            proxyLogger.setLevel(null);
        }
        if (httpProxy != null) {
            httpProxy.stop();
        }
    }

    private void send(String target) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            socket.setSoTimeout(15_000);
            String host = target.replaceFirst("^http://", "").replaceFirst("/.*$", "");
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            in.readAllBytes();
        }
    }

    private static void assertNoSecrets(String logged) {
        assertThat(logged)
                .doesNotContain("SIG123")
                .doesNotContain("TOK123")
                .doesNotContain("KEY123")
                .doesNotContain("AKIAEXAMPLE");
    }

    @Test
    void aFailedExchangeLogsTheTargetRedacted() throws Exception {
        startProxy(null);
        int closed = TestPorts.free();
        send("http://127.0.0.1:" + closed + "/callback?" + SECRETS);

        String line = Await.value("the proxy's failure line",
                () -> captured.matching("/callback?"));
        assertThat(line).contains("<redacted>").contains("page=2");
        assertNoSecrets(captured.all());
    }

    @Test
    void theFailureLineIsRedactedUnderLogHttpNone() throws Exception {
        // The line that leaked does not depend on --log-http, so neither may the redaction.
        startProxy("none");
        int closed = TestPorts.free();
        send("http://127.0.0.1:" + closed + "/callback?" + SECRETS);

        String line = Await.value("the proxy's failure line",
                () -> captured.matching("/callback?"));
        assertThat(line).contains("<redacted>");
        assertNoSecrets(captured.all());
    }

    @Test
    void aRefusedLoopLogsTheTargetRedacted() throws Exception {
        startProxy(null);
        send("http://127.0.0.1:" + proxyPort + "/self?" + SECRETS);

        String line = Await.value("the loop refusal line",
                () -> captured.matching("targets the proxy itself"));
        assertThat(line).contains("<redacted>");
        assertNoSecrets(captured.all());
    }
}
