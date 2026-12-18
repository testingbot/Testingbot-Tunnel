package com.testingbot.tunnel.proxy;

import java.util.Locale;

/**
 * An upstream proxy as given to {@code --proxy}.
 *
 * <p>Accepts {@code host:port} (HTTP, the historical form), {@code http://host:port} and
 * {@code socks5://host:port}. The scheme decides how both proxy paths reach the upstream:
 * the HTTP client uses Jetty's HttpProxy or Socks5Proxy, and CONNECT tunnelling issues
 * either an HTTP CONNECT or a SOCKS5 handshake.
 */
public final class ProxySpec {

    public enum Type { HTTP, SOCKS5 }

    private final Type type;
    private final String host;
    private final int port;

    private ProxySpec(Type type, String host, int port) {
        this.type = type;
        this.host = host;
        this.port = port;
    }

    public Type getType() {
        return type;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isSocks5() {
        return type == Type.SOCKS5;
    }

    /** Credentials belong to one protocol, host and port, including for PAC-selected peers. */
    public boolean sameEndpoint(ProxySpec other) {
        return other != null && type == other.type && port == other.port
                && host.equalsIgnoreCase(other.host);
    }

    /**
     * Whether {@code spec} carries credentials in curl's {@code user:password@host} form.
     *
     * <p>Not supported, and refused rather than parsed: the host:port split is on the last
     * colon, so {@code http://alice:secret@proxy:3128} used to parse with host
     * {@code alice:secret@proxy}. That host cannot be dialled, and every line naming the
     * upstream -- each failed CONNECT among them -- wrote the password into the log.
     * Credentials belong in {@code --proxy-userpwd}, which is never logged.
     */
    public static boolean hasUserInfo(String spec) {
        if (spec == null) {
            return false;
        }
        String value = spec.trim();
        int scheme = value.indexOf("://");
        if (scheme >= 0) {
            value = value.substring(scheme + 3);
        }
        return value.indexOf('@') >= 0;
    }

    /**
     * {@code spec} with any {@code user:password@} replaced, for messages that have to name a
     * value that was refused.
     */
    public static String redact(String spec) {
        if (spec == null || !hasUserInfo(spec)) {
            return spec;
        }
        String value = spec.trim();
        int scheme = value.indexOf("://");
        String prefix = scheme >= 0 ? value.substring(0, scheme + 3) : "";
        String rest = scheme >= 0 ? value.substring(scheme + 3) : value;
        return prefix + "<redacted>@" + rest.substring(rest.lastIndexOf('@') + 1);
    }

    /**
     * @return the parsed spec, or null when {@code spec} is blank, malformed or carries
     *         credentials (see {@link #hasUserInfo})
     */
    public static ProxySpec parse(String spec) {
        if (spec == null) {
            return null;
        }
        String value = spec.trim();
        if (value.isEmpty() || hasUserInfo(value)) {
            return null;
        }

        Type type = Type.HTTP;
        int scheme = value.indexOf("://");
        if (scheme >= 0) {
            String prefix = value.substring(0, scheme).toLowerCase(Locale.ROOT);
            switch (prefix) {
                case "socks5":
                case "socks5h":
                case "socks":
                    type = Type.SOCKS5;
                    break;
                case "http":
                    type = Type.HTTP;
                    break;
                default:
                    return null;
            }
            value = value.substring(scheme + 3);
        }

        // A bare hostname keeps working and defaults by scheme, as it did before ProxySpec
        // existed. Returning null here instead made "--proxy corp-proxy" silently dial origins
        // directly, bypassing an egress proxy the user believed was in force.
        int colon = value.lastIndexOf(':');
        if (colon < 0) {
            return value.isEmpty() ? null : new ProxySpec(type, value, defaultPort(type));
        }
        if (colon == 0 || colon == value.length() - 1) {
            return null;
        }
        String host = value.substring(0, colon);
        int port;
        try {
            port = Integer.parseInt(value.substring(colon + 1));
        } catch (NumberFormatException ex) {
            return null;
        }
        if (port < 1 || port > 65535) {
            return null;
        }
        return new ProxySpec(type, host, port);
    }

    private static int defaultPort(Type type) {
        return type == Type.SOCKS5 ? 1080 : 80;
    }

    @Override
    public String toString() {
        return (type == Type.SOCKS5 ? "socks5://" : "http://") + host + ":" + port;
    }
}
