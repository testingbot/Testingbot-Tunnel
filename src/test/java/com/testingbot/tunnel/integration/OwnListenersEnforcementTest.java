package com.testingbot.tunnel.integration;

import com.sun.net.httpserver.HttpServer;
import com.testingbot.tunnel.App;
import com.testingbot.tunnel.HttpProxy;
import com.testingbot.tunnel.TestPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tunnel traffic cannot be dialled into the Selenium relay.
 *
 * <p>The relay attaches the account key and secret to everything it forwards, and under the
 * default {@code --localhost-policy allow} a page in the remote browser could reach it through
 * the tunnel -- a cross-origin {@code POST http://localhost:4445/wd/hub/session} started a
 * session on the customer's account. A stand-in listens on the relay port here and counts what
 * reaches it; every path must leave the count at zero.
 */
class OwnListenersEnforcementTest {

    /** Resolves, via --connect-to, to the relay's loopback address. */
    private static final String NAME = "relay-alias.example";

    private HttpServer relay;
    private HttpServer otherOrigin;
    private HttpProxy httpProxy;
    private int proxyPort;
    private int relayPort;
    private int otherPort;
    private final AtomicInteger relayHits = new AtomicInteger();

    @AfterEach
    void tearDown() {
        if (httpProxy != null) {
            httpProxy.stop();
        }
        if (relay != null) {
            relay.stop(0);
        }
        if (otherOrigin != null) {
            otherOrigin.stop(0);
        }
    }

    private static HttpServer server(int port, AtomicInteger hits) throws IOException {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", exchange -> {
            if (hits != null) {
                hits.incrementAndGet();
            }
            exchange.getRequestBody().readAllBytes();
            byte[] body = "reached".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private void start() throws Exception {
        relayPort = TestPorts.free();
        relay = server(relayPort, relayHits);
        otherPort = TestPorts.free();
        otherOrigin = server(otherPort, null);

        proxyPort = TestPorts.free();
        App app = new App();
        app.setClientKey("key");
        app.setClientSecret("secret");
        app.setJettyPort(proxyPort);
        app.setSeleniumPort(relayPort);
        app.setConnectTo(new String[]{NAME + ":" + relayPort + ":127.0.0.1:" + relayPort});
        httpProxy = new HttpProxy(app);
        for (int i = 0; i < 100; i++) {
            try (Socket ignored = new Socket("127.0.0.1", proxyPort)) {
                return;
            } catch (IOException retry) {
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException("proxy did not start");
    }

    private String through(String request) throws Exception {
        StringBuilder response = new StringBuilder();
        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) {
                response.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                if (response.indexOf("\r\n\r\n") >= 0 && !response.toString().startsWith("HTTP/1.1 200 Connection")) {
                    break;
                }
            }
        } catch (IOException closedOrIdle) {
            // a refused tunnel may simply close
        }
        return response.toString();
    }

    private static String sessionPost(String host, int port) {
        String body = "{\"capabilities\":{}}";
        return "POST http://" + host + ":" + port + "/wd/hub/session HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\nContent-Type: text/plain\r\n"
                + "Content-Length: " + body.length() + "\r\nConnection: close\r\n\r\n" + body;
    }

    @Test
    void plainHttpToTheRelayIsRefused() throws Exception {
        start();
        assertThat(through(sessionPost("127.0.0.1", relayPort))).startsWith("HTTP/1.1 508");
        assertThat(through(sessionPost("localhost", relayPort))).startsWith("HTTP/1.1 508");
        assertThat(relayHits).hasValue(0);
    }

    @Test
    void aNameThatResolvesToTheRelayIsRefusedAtDialTime() throws Exception {
        // The name check cannot see this; only the resolved address can.
        start();
        assertThat(through(sessionPost(NAME, relayPort))).startsWith("HTTP/1.1 508");
        assertThat(relayHits).hasValue(0);
    }

    @Test
    void connectToTheRelayIsRefused() throws Exception {
        start();
        String response = through("CONNECT 127.0.0.1:" + relayPort + " HTTP/1.1\r\nHost: 127.0.0.1:"
                + relayPort + "\r\n\r\n");
        assertThat(response).startsWith("HTTP/1.1 508");
        assertThat(relayHits).hasValue(0);
    }

    @Test
    void aWebSocketUpgradeToTheRelayIsRefused() throws Exception {
        start();
        String response = through("GET http://127.0.0.1:" + relayPort + "/wd/hub/session HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + relayPort + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n");
        assertThat(response).startsWith("HTTP/1.1 508");
        assertThat(relayHits).hasValue(0);
    }

    @Test
    void otherLoopbackServicesAreStillReachableUnderTheDefaultPolicy() throws Exception {
        // A local dev server is what many customers test; only this process's ports are refused.
        start();
        String response = through("GET http://127.0.0.1:" + otherPort + "/ HTTP/1.1\r\nHost: 127.0.0.1:"
                + otherPort + "\r\nConnection: close\r\n\r\n");
        assertThat(response).startsWith("HTTP/1.1 200").contains("reached");
    }
}
