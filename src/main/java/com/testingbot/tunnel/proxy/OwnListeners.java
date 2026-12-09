package com.testingbot.tunnel.proxy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * This process's own listeners, which tunnel traffic must never be dialled back into.
 *
 * <p>The remote browser reaches this machine through the tunnel, and under the default
 * {@code --localhost-policy allow} that includes its loopback -- deliberately, since a local
 * dev server is what many customers are testing. But the Selenium relay listens there too, and
 * it attaches the account key and secret to everything it forwards to the hub. So any script on
 * a page under test, a third-party tag included, could {@code POST} to
 * {@code http://localhost:4445/wd/hub/session} and start sessions on the customer's account; a
 * cross-origin {@code text/plain} POST needs no preflight. The metrics port and the proxy
 * itself are refused for the same reason: they are this process, not something being tested.
 *
 * <p>Judged on the resolved address at dial time, on all three egress paths, and independent of
 * {@code --localhost-policy}. Name checks alone are not enough: {@code local.testingbot.com}
 * resolves to 127.0.0.1, and with {@code --bind-address 0.0.0.0} the relay also answers on
 * this machine's LAN address. {@code --web}'s port is deliberately not listed: serving files to
 * the remote browser is what it is for.
 */
public final class OwnListeners {

    private static final OwnListeners NONE = new OwnListeners(Collections.emptySet());

    private final Set<Integer> ports;

    private OwnListeners(Set<Integer> ports) {
        this.ports = ports;
    }

    /** @param ports listener ports; zero and negative values (not listening) are ignored */
    public static OwnListeners of(int... ports) {
        Set<Integer> set = new LinkedHashSet<>();
        for (int port : ports) {
            if (port > 0 && port <= 65535) {
                set.add(port);
            }
        }
        return set.isEmpty() ? NONE : new OwnListeners(Collections.unmodifiableSet(set));
    }

    public static OwnListeners none() {
        return NONE;
    }

    public boolean isEmpty() {
        return ports.isEmpty();
    }

    /** True when dialling {@code address} would reach one of this process's listeners. */
    public boolean targets(InetSocketAddress address) {
        if (address == null || address.getAddress() == null
                || !ports.contains(address.getPort())) {
            return false;
        }
        return isThisMachine(address.getAddress());
    }

    /**
     * @return {@code address} unchanged
     * @throws Refused when it is one of this process's listeners
     */
    public InetSocketAddress refuse(String host, InetSocketAddress address) {
        if (targets(address)) {
            throw new Refused(host, address);
        }
        return address;
    }

    static boolean isThisMachine(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()) {
            return true;
        }
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException unknown) {
            return false;
        }
    }

    /**
     * A dial refused because it would reach this process. Unchecked for the same reason as
     * {@link LocalhostPolicy.Denied}: it is thrown from Jetty callbacks that fail the connection.
     */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Refused(String host, InetSocketAddress address) {
            super(host + " resolves to " + address.getAddress().getHostAddress() + ":"
                    + address.getPort() + ", which is this tunnel's own listener");
        }
    }
}
