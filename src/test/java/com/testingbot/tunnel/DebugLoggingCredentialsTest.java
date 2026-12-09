package com.testingbot.tunnel;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.testingbot.tunnel.App;
import com.testingbot.tunnel.HttpForwarder;
import com.testingbot.tunnel.HttpProxy;
import com.testingbot.tunnel.TestPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code --debug} must not write the credentials this process attaches to traffic.
 *
 * <p>Debug mode raises Jetty to DEBUG, and at that level Jetty logs the headers of every
 * request it sends or relays -- the Selenium relay's {@code TB-Credentials} (the account key and
 * secret) and the pre-emptive {@code Proxy-Authorization} for {@code --proxy-userpwd}, neither
 * through the redaction the rest of the logging uses. The capability body was not observed in
 * the log even before the fix; it is asserted so that a Jetty upgrade that starts logging
 * content is caught.
 * People turn on {@code --debug} to produce a log for support, so this is the log most likely
 * to be handed to someone.
 *
 * <p>Each test class runs in its own JVM ({@code reuseForks=false}), so reconfiguring logback
 * here cannot leak into other tests.
 */
class DebugLoggingCredentialsTest {

    private static final String SECRET = "AcctS3cretValue";
    private static final String PROXY_PASSWORD = "ProxyPassw0rdValue";
    private static final String CAPABILITY_KEY = "CapabilityAccessKeyValue";

    private final Captured captured = new Captured();
    private final List<AutoCloseable> closers = new ArrayList<>();

    /** Every record from both logging stacks, formatted. */
    private static final class Captured extends AppenderBase<ILoggingEvent> {
        final List<String> lines = new ArrayList<>();

        @Override
        protected synchronized void append(ILoggingEvent event) {
            lines.add(event.getLoggerName() + " " + event.getFormattedMessage());
        }

        synchronized void add(String line) {
            lines.add(line);
        }

        synchronized List<String> containing(String needle) {
            return lines.stream().filter(l -> l.contains(needle)).toList();
        }

        synchronized int size() {
            return lines.size();
        }
    }

    @BeforeEach
    void debugLogging() throws Exception {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        App.applyLogbackLevels(context, App.resolveLogLevels("trace"));
        captured.setContext(context);
        captured.start();
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(captured);

        Handler jul = new Handler() {
            private final SimpleFormatter formatter = new SimpleFormatter();

            @Override
            public void publish(LogRecord record) {
                captured.add(record.getLoggerName() + " " + formatter.formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger julRoot = Logger.getLogger("");
        julRoot.addHandler(jul);
        julRoot.setLevel(java.util.logging.Level.ALL);
        closers.add(() -> julRoot.removeHandler(jul));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).close();
        }
    }

    private com.sun.net.httpserver.HttpServer stubServer() throws IOException {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"value\":{\"ready\":true}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        closers.add(() -> server.stop(0));
        return server;
    }

    private static void waitForPort(int port) throws Exception {
        for (int i = 0; i < 100; i++) {
            try (Socket ignored = new Socket("127.0.0.1", port)) {
                return;
            } catch (IOException retry) {
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException("nothing listening on " + port);
    }

    private static String exchange(int port, String request) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void assertNotLogged(String secret) {
        assertThat(captured.size()).as("debug logging produced records").isGreaterThan(0);
        assertThat(captured.containing(secret)).as("records containing " + secret).isEmpty();
    }

    @Test
    void theRelayDoesNotLogTheAccountSecretOrTheCapabilities() throws Exception {
        com.sun.net.httpserver.HttpServer hub = stubServer();
        int port = TestPorts.free();
        App app = new App();
        app.setClientKey("acctkey");
        app.setClientSecret(SECRET);
        app.setSeleniumPort(port);
        java.lang.reflect.Field sshPort = App.class.getDeclaredField("sshPort");
        sshPort.setAccessible(true);
        sshPort.set(app, hub.getAddress().getPort());
        HttpForwarder forwarder = new HttpForwarder(app);
        closers.add(forwarder::stop);
        waitForPort(port);

        String body = "{\"capabilities\":{\"alwaysMatch\":{\"tb:options\":{\"accessKey\":\""
                + CAPABILITY_KEY + "\"}}}}";
        String response = exchange(port, "POST /wd/hub/session HTTP/1.1\r\nHost: 127.0.0.1:"
                + port + "\r\nContent-Type: application/json\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n\r\n"
                + body);
        assertThat(response).startsWith("HTTP/1.1 200");

        assertNotLogged(SECRET);
        assertNotLogged(CAPABILITY_KEY);
    }

    @Test
    void theProxyDoesNotLogTheUpstreamProxyPassword() throws Exception {
        // The stub answers as an origin would; what matters is the request it was sent, which
        // carries Proxy-Authorization because it is the configured upstream proxy.
        com.sun.net.httpserver.HttpServer upstream = stubServer();
        int port = TestPorts.free();
        App app = new App();
        app.setClientKey("acctkey");
        app.setClientSecret(SECRET);
        app.setJettyPort(port);
        app.setProxy("127.0.0.1:" + upstream.getAddress().getPort());
        app.setProxyAuth("alice:" + PROXY_PASSWORD);
        HttpProxy proxy = new HttpProxy(app);
        closers.add(proxy::stop);
        waitForPort(port);

        String response = exchange(port, "GET http://example.invalid/page HTTP/1.1\r\n"
                + "Host: example.invalid\r\nConnection: close\r\n\r\n");
        assertThat(response).startsWith("HTTP/1.1 200");

        assertNotLogged(PROXY_PASSWORD);
        // Base64 of the credential is what a header dump would actually contain.
        assertNotLogged(java.util.Base64.getEncoder().encodeToString(
                ("alice:" + PROXY_PASSWORD).getBytes(StandardCharsets.UTF_8)));
    }
}
