package com.testingbot.tunnel;

import com.testingbot.tunnel.proxy.ProxyAuth;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.net.Authenticator;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.cli.*;
import ch.qos.logback.classic.LoggerContext;
import org.slf4j.LoggerFactory;
import ssh.SSHTunnel;
import ssh.TunnelPoller;

public class App {
    /**
     * The release version as written, e.g. {@code 5.0} or {@code 5.10.2}.
     *
     * <p>Was a {@code Float}, which could not represent this project's own version scheme:
     * {@code 5.10} became {@code 5.1f} and sorted below {@code 5.9}, and {@code 5.0.1} did not
     * parse at all and silently became {@code 0.0}. Every use of it here is display, so a
     * string is what was wanted throughout; {@link #RELEASE} does the comparing.
     */
    public static final String VERSION = getVersionFromProperties();

    /** {@link #VERSION} parsed for comparison, or null when the properties could not be read. */
    static final Version RELEASE = Version.parse(VERSION);
    private Api api;
    private String clientKey;
    private String clientSecret;
    private String readyFile;
    private int seleniumPort = 4445;
    private String[] fastFail;
    private String[] connectTo;
    private String localhostPolicy;
    /** How ws:// traverses an upstream proxy; see --ws-proxy-mode. */
    private String wsProxyMode = "connect";
    private InsightServer insightServer;
    private String pacLocal;
    private String pacLocalSha256;
    private com.testingbot.tunnel.pac.PacPolicy pacPolicy;
    private String proxyAuthScheme;
    private String proxySpn;
    private String krb5KeyTab;
    private String krb5Principal;
    private String logHttp;
    private String logFormat = "text";
    private com.testingbot.tunnel.proxy.LogHttpPolicy logHttpPolicy =
            com.testingbot.tunnel.proxy.LogHttpPolicy.defaults();
    private String requestIdHeader;
    private String[] headerRules;
    private String[] responseHeaderRules;
    private SSHTunnel tunnel;
    private String tunnelIdentifier;
    private String serverIP;
    private volatile String sshUser;
    private final Map<String, String> customHeaders = new HashMap<>();
    private int hubPort = 80;
    private int tunnelID = 0;
    private int jettyPort = 0;
    private boolean noProxy = false;
    private boolean bypassSquid = false;
    private boolean noBump = false;
    private com.testingbot.tunnel.proxy.BumpPolicy bumpPolicy =
            com.testingbot.tunnel.proxy.BumpPolicy.parse(false, null);
    private boolean debugMode = false;
    private HttpProxy httpProxy;
    private String proxy;
    private String proxyAuth;
    private String[] basicAuth;
    private String pac = null;
    private com.testingbot.tunnel.proxy.CaCertificates caCertificates = null;
    private com.testingbot.tunnel.proxy.AllowedHosts allowedHosts =
            com.testingbot.tunnel.proxy.AllowedHosts.unrestricted();
    private com.testingbot.tunnel.proxy.NegotiateHosts negotiateHosts =
            com.testingbot.tunnel.proxy.NegotiateHosts.none();
    /** Null means "keep the built-in default", so an absent flag changes nothing. */
    private Integer httpDialTimeoutSeconds = null;
    /** SSH connections to the tunnel server; see {@code --ssh-connections}. */
    private int sshConnections = DEFAULT_SSH_CONNECTIONS;
    static final int DEFAULT_SSH_CONNECTIONS = 4;
    static final int MAX_SSH_CONNECTIONS = 8;
    private Integer httpIdleTimeoutSeconds = null;
    private String controlProxy = null;
    private String controlProxyAuth = null;
    private String dnsServer = null;
    private java.time.Duration dnsTimeout =
            com.testingbot.tunnel.proxy.CustomDnsResolver.DEFAULT_QUERY_TIMEOUT;
    private boolean dnsRoundRobin = false;
    static final int DEFAULT_METRICS_PORT = 8003;
    private int metricsPort = DEFAULT_METRICS_PORT;
    private String metricsAuth;
    /**
     * Loopback, because every listener this program opens is meant for a client on this
     * machine: the Selenium relay and the local proxy are reached by the tests and by the
     * reverse SSH forward, which delivers to 127.0.0.1. Binding the wildcard address instead
     * offered the relay -- which stamps the account key and secret onto every request it
     * forwards -- and the proxy -- which is an open CONNECT relay into this host's network
     * and loopback -- to anyone who could route here.
     */
    static final String DEFAULT_BIND_ADDRESS = "127.0.0.1";
    /** The only accepted alternative; see {@link #setBindAddress}. */
    static final String WILDCARD_BIND_ADDRESS = "0.0.0.0";
    private String bindAddress = DEFAULT_BIND_ADDRESS;
    /**
     * Host keys the tunnel server may present. Empty means the server is not verified, which is
     * the pre-existing behaviour and still the default, because the keys are not published yet.
     */
    private ssh.HostKeyPins sshHostKeyPins = ssh.HostKeyPins.none();
    /**
     * Whether {@link #sshHostKeyPins} came from the API rather than from a caller.
     *
     * <p>A rebuilt tunnel is a *different* server with a different host key: rebuildTunnel() is
     * stop() then boot(), and boot() calls createTunnel() again. Without this flag the pin from
     * the first server survived and the second was refused as "HostKey has been changed" --
     * permanently, since every later rebuild hit the same stale pin. So an API-supplied pin may
     * be replaced by a later API-supplied one, while a pin a caller set is never overwritten.
     */
    private boolean sshHostKeyPinsFromApi;
    /**
     * What to do when nothing can verify the tunnel server: "warn" (default) or "require".
     *
     * <p>Not "require" by default because the service does not publish fingerprints for every
     * tunnel server yet, and defaulting to it would refuse connections that work today. It is
     * the setting to use on a network where an intermediary could answer for the tunnel server.
     */
    private String sshHostKeyPolicy = HOST_KEY_POLICY_WARN;
    static final String HOST_KEY_POLICY_WARN = "warn";
    static final String HOST_KEY_POLICY_REQUIRE = "require";
    private int sshPort = 0;
    private boolean shared = false;

    private static String getVersionFromProperties() {
        try (InputStream input = App.class.getClassLoader().getResourceAsStream("version.properties")) {
            if (input == null) {
                return "unknown";
            }
            Properties prop = new Properties();
            prop.load(input);
            String version = prop.getProperty("version");
            if (version != null && !version.isBlank()) {
                // Returned as written. The stripping that used to happen here -- removing
                // -SNAPSHOT and then every non-digit -- existed only to make Float.parseFloat
                // accept the result, and it is what turned 5.0.1 into an unparseable "5.0.1"
                // and then, via the catch below, into 0.0.
                return version.trim();
            }
        } catch (IOException ex) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING, "Could not read version from properties, using fallback", ex);
        }
        // Not "0.0": that is not "unknown", it is "older than every release", which is what made
        // the upgrade notice fire on every startup once the version stopped parsing.
        return "unknown";
    }

    /** Matches maven.compiler.release; the jar's class files cannot load below this. */
    /** Package-visible so LauncherTest can check the launcher’s copy has not drifted. */
    static final int MINIMUM_JAVA_VERSION = 17;

    static boolean checkJavaVersion() {
        int major = getMajorJavaVersion();
        if (major < MINIMUM_JAVA_VERSION) {
            System.err.println("Error: TestingBot Tunnel requires Java " + MINIMUM_JAVA_VERSION + " or higher.");
            System.err.println("Current version: " + Runtime.version());
            System.err.println("Please upgrade your Java installation and try again.");
            return false;
        }
        return true;
    }

    static int getMajorJavaVersion() {
        return Runtime.version().feature();
    }

    // RFC 7230 token: 1*tchar
    private static final java.util.regex.Pattern HEADER_NAME = java.util.regex.Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    static void validateHeaderRules(String flag, String[] rules) throws ParseException {
        try {
            com.testingbot.tunnel.proxy.HeaderRules.parse(rules);
        } catch (IllegalArgumentException invalid) {
            throw new ParseException(flag + ": " + invalid.getMessage());
        }
    }

    static void validateHeader(String name, String value) throws ParseException {
        if (name == null || name.isEmpty() || !HEADER_NAME.matcher(name).matches()) {
            throw new ParseException("Invalid header name: '" + name + "' (must be an RFC 7230 token)");
        }
        if (value == null) {
            throw new ParseException("Header value for '" + name + "' is null");
        }
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new ParseException("Header value for '" + name + "' must not contain CR or LF");
        }
    }

    /**
     * The full option set.
     *
     * <p>Extracted from main so the options and their validation can be exercised without
     * starting a tunnel; previously the only way to reach any of this was to run the
     * process.
     */
    static Options buildOptions() {
        final Options options = new Options();


        options.addOption("h", "help", false, "Displays help text");
        options.addOption("d", "debug", false, "Enables debug messages (alias for --log-level debug)");

        Option logLevel = new Option(null, "log-level", true, "Set log verbosity. One of: error, warn, info (default), debug, trace. Overrides --debug if both are given.");
        logLevel.setArgName("LEVEL");
        options.addOption(logLevel);

        Option readyfile = new Option("f", "readyfile", true, "This file will be touched when the tunnel is ready for usage");
        readyfile.setArgName("FILE");
        options.addOption(readyfile);

        Option seleniumPort = new Option("P", "se-port", true, "The local port your Selenium test should connect to.");
        seleniumPort.setArgName("PORT");
        options.addOption(seleniumPort);

        // Distinct from --pac, which forwards a PAC URL to the cloud browser. This one is
        // evaluated here, by this process, to pick the tunnel's own egress.
        Option pacLocal = new Option(null, "pac-local", true,
            "Choose this tunnel's egress per destination from a proxy auto-config file. Accepts "
            + "a path or an https URL; a plain http:// URL is refused unless pinned with "
            + "--pac-local-sha256, because the file decides where traffic and upstream proxy "
            + "credentials go. Evaluated locally by a restricted interpreter -- no "
            + "JavaScript engine is embedded -- so unsupported syntax is reported rather than "
            + "guessed at. Overrides --proxy for hosts the file routes. Unrelated to --pac, "
            + "which tells the remote browser which PAC to use.");
        pacLocal.setArgName("FILE|URL");
        options.addOption(pacLocal);

        Option pacLocalSha256 = new Option(null, "pac-local-sha256", true,
            "The SHA-256 the --pac-local document must have, as 64 hex characters. Required to "
            + "use a plain http:// PAC URL, and usable with any source. The tunnel refuses to "
            + "start if the document does not match. Env: TESTINGBOT_PAC_LOCAL_SHA256.");
        pacLocalSha256.setArgName("HEX");
        options.addOption(pacLocalSha256);

        Option pacTest = new Option(null, "pac-test", true,
            "Evaluate --pac-local against a URL and print the result, then exit. "
            + "For checking a file before deploying it.");
        pacTest.setArgName("URL");
        options.addOption(pacTest);

        Option proxyAuthScheme = new Option(null, "proxy-auth-scheme", true,
            "Authentication scheme for the upstream --proxy: basic (default) or negotiate "
            + "(SPNEGO/Kerberos, for enterprise proxies). Applies to the upstream proxy only, "
            + "not to --auth. Use --doctor to check a Negotiate setup.");
        proxyAuthScheme.setArgName("basic|negotiate");
        options.addOption(proxyAuthScheme);

        Option proxySpn = new Option(null, "proxy-spn", true,
            "Service principal for --proxy-auth-scheme negotiate. Defaults to HTTP/<proxy-host>. "
            + "Accepts HTTP/host or HTTP@host.");
        proxySpn.setArgName("SPN");
        options.addOption(proxySpn);

        Option krbKeytab = new Option(null, "krb5-keytab", true,
            "Keytab to obtain Kerberos credentials from, for unattended use where nobody has run "
            + "kinit. Requires --krb5-principal. Without it the ambient ticket cache is used.");
        krbKeytab.setArgName("FILE");
        options.addOption(krbKeytab);

        Option krbPrincipal = new Option(null, "krb5-principal", true,
            "Principal to log in as with --krb5-keytab, e.g. user@REALM.");
        krbPrincipal.setArgName("PRINCIPAL");
        options.addOption(krbPrincipal);

        Option logFormat = new Option(null, "log-format", true,
            "How log lines are written: text (default) or json. JSON emits one object per "
            + "record, for a collector that would otherwise have to guess where a multi-line "
            + "message or a stack trace ends.");
        logFormat.setArgName("text|json");
        options.addOption(logFormat);

        Option logHttp = new Option(null, "log-http", true,
            "How much HTTP traffic detail to log: none, url, headers, or errors (default). "
            + "'errors' logs the request line and headers only for failed or 5xx responses: "
            + "quiet in normal use, self-diagnosing when tests fail. Header values that carry "
            + "credentials are redacted. Can be set per module as 'proxy:LEVEL' or "
            + "'forwarder:LEVEL', comma separated, so browser traffic and the Selenium relay "
            + "can be turned up independently: --log-http proxy:none,forwarder:headers.");
        logHttp.setArgName("MODE|MODULE:MODE");
        options.addOption(logHttp);

        Option requestIdHeader = new Option(null, "request-id-header", true,
            "Header carrying the correlation id used in HTTP logs and passed to the target. "
            + "Reused when the incoming request already has one. Default X-Request-Id.");
        requestIdHeader.setArgName("NAME");
        options.addOption(requestIdHeader);

        // Single-arg and repeatable rather than UNLIMITED_VALUES: a removal rule starts with
        // "-", and a greedy option would be at risk of reading the next flag as a rule.
        Option header = new Option(null, "header", true,
            "Edit a request header sent to the target. Repeatable. "
            + "'name: value' sets, 'name;' sets empty, '-name' removes, '-name*' removes by prefix. "
            + "Plain HTTP only; HTTPS is tunnelled via CONNECT and opaque here.");
        header.setArgName("RULE");
        options.addOption(header);

        Option responseHeader = new Option(null, "response-header", true,
            "Edit a response header returned to the browser, same grammar as --header. "
            + "Useful for dropping a Content-Security-Policy or HSTS that blocks a test page.");
        responseHeader.setArgName("RULE");
        options.addOption(responseHeader);

        Option localhostPolicy = new Option(null, "localhost-policy", true,
            "Whether requests coming through the tunnel may reach this machine's loopback "
            + "interface: allow (default) or deny. Denying is for tunnels meant to reach a "
            + "staging network and nothing running locally. Does not affect the Selenium relay.");
        localhostPolicy.setArgName("allow|deny");
        options.addOption(localhostPolicy);

        Option wsProxyMode = new Option(null, "ws-proxy-mode", true,
            "How a ws:// upgrade traverses --proxy: connect (default) asks the proxy to open a "
            + "tunnel with CONNECT and upgrades inside it, which is what RFC 6455 specifies and "
            + "what browsers do; get sends the upgrade to the proxy as an ordinary absolute-URI "
            + "request, for proxies that forward Upgrade but only allow CONNECT to 443. "
            + "Does not affect wss://, which is always a CONNECT.");
        wsProxyMode.setArgName("connect|get");
        options.addOption(wsProxyMode);

        Option connectTo = new Option(null, "connect-to", true,
            "Dial a different host/port than the request asks for, without changing the URL, "
            + "Host header or TLS SNI. Format HOST1:PORT1:HOST2:PORT2, comma separated. "
            + "Empty fields match anything / leave that half unchanged.");
        connectTo.setArgName("HOST1:PORT1:HOST2:PORT2");
        options.addOption(connectTo);

        Option allowHosts = new Option(null, "allow-hosts", true,
            "Only allow the tunnel to reach these hosts, comma separated. An entry is an exact "
            + "host or *.suffix for subdomains. Everything else is refused with 403. The "
            + "opposite of --fast-fail-regexps, which denies a named few and permits the rest; "
            + "this permits a named few and denies the rest. Omit it to permit any host.");
        allowHosts.setArgName("HOST,*.HOST");
        options.addOption(allowHosts);

        Option fastFail = new Option("F", "fast-fail-regexps", true,
            "Specify domains you don't want to proxy, comma separated. "
            + "Prefix an entry with ! to make it an exception, so '.*,!ok\\.com' blocks "
            + "everything except ok.com and its subdomains. An exception must cover a whole "
            + "host or subdomain, so it cannot be satisfied by a name that merely ends with "
            + "something else -- ok.com.attacker.net is not excepted by !ok\\.com.");
        fastFail.setArgName("OPTIONS");
        options.addOption(fastFail);

        Option metrics = Option.builder().longOpt("metrics-port").hasArg().valueSeparator().desc("Use the specified port to access metrics. Default port 8003").build();
        options.addOption(metrics);

        Option bindAddressOpt = Option.builder().longOpt("bind-address").hasArg().argName("ADDRESS")
                .desc("Interface for every local listener -- the Selenium relay (--se-port), the "
                    + "local proxy (--localproxy), the insight endpoints (--metrics-port) and "
                    + "--web. Either 127.0.0.1 (default) or 0.0.0.0; nothing else, because this "
                    + "process reaches its own listeners over IPv4 loopback. 0.0.0.0 accepts "
                    + "connections from other hosts, which exposes the relay's TestingBot "
                    + "credentials and an open forward proxy to everyone who can reach this "
                    + "machine. "
                    + "Env: TESTINGBOT_BIND_ADDRESS.").build();
        options.addOption(bindAddressOpt);

        options.addOption(null, "ready", false,
            "Ask a running tunnel whether it is ready, then exit 0 (ready) or 1 (not ready). "
            + "Queries /readyz on --metrics-port; intended for Docker HEALTHCHECK and k8s probes.");

        Option metricsAuthOpt = Option.builder().longOpt("metrics-auth").hasArg().argName("user:password")
                .desc("Require HTTP Basic auth on the /metrics (Prometheus) endpoint. Format: user:password. Off by default. Env: TESTINGBOT_METRICS_AUTH.").build();
        options.addOption(metricsAuthOpt);

        Option proxy = new Option("Y", "proxy", true,
            "Specify an upstream proxy. Accepts host:port (HTTP), http://host:port or socks5://host:port.");
        proxy.setArgName("[SCHEME://]PROXYHOST:PROXYPORT");
        options.addOption(proxy);

        Option basicAuth = new Option("a", "auth", true, "Performs Basic Authentication for specific hosts. Env: TESTINGBOT_AUTH (comma-separated for multiple entries).");
        basicAuth.setArgs(Option.UNLIMITED_VALUES);
        basicAuth.setArgName("host:port:user:passwd");
        options.addOption(basicAuth);

        Option pacOption = Option.builder().longOpt("pac").hasArg().desc("Proxy autoconfiguration. Should be a http(s) URL").build();
        options.addOption(pacOption);

        Option proxyAuth = new Option("z", "proxy-userpwd", true, "Username and password required to access the proxy configured with --proxy. Env: TESTINGBOT_PROXY_USERPWD.");
        proxyAuth.setArgName("user:pwd");
        options.addOption(proxyAuth);

        Option logfile = new Option("l", "logfile", true, "Write logging to a file.");
        logfile.setArgName("FILE");
        options.addOption(logfile);

        Option identifier = new Option("i", "tunnel-identifier", true, "Add an identifier to this tunnel connection.\n In case of multiple tunnels, specify this identifier in your desired capabilities to use this specific tunnel connection.");
        identifier.setArgName("id");
        options.addOption(identifier);

        Option hubPort = new Option("p", "hubport", true, "The port to connect to on our hub: 80 (default) or 4444");
        hubPort.setArgName("HUBPORT");
        options.addOption(hubPort);

        Option extraHeaders = new Option(null, "extra-headers", true, "Inject extra headers in the requests the tunnel makes.");
        extraHeaders.setArgName("JSON Map with Header Key and Value");
        options.addOption(extraHeaders);

        Option krb5Hosts = new Option(null, "krb5-hosts", true,
            "Send SPNEGO/Negotiate credentials to these hosts, comma separated, as well as to "
            + "the upstream proxy. For intranet sites that authenticate with Kerberos. Empty by "
            + "default and never wildcarded: a service ticket names the user, so every host that "
            + "may receive one has to be written down. Plain HTTP only -- HTTPS reaches the "
            + "target as an opaque CONNECT tunnel.");
        krb5Hosts.setArgName("HOST,HOST");
        options.addOption(krb5Hosts);

        Option sshConnections = new Option(null, "ssh-connections", true,
            "How many SSH connections to open to the tunnel server, 1-" + MAX_SSH_CONNECTIONS
            + " (default " + DEFAULT_SSH_CONNECTIONS + "). Browser connections are spread over "
            + "them, so on a lossy or distant link one lost packet no longer stalls every request "
            + "and the tunnel is not held to one TCP connection's share of the link; when one "
            + "connection drops the others keep carrying traffic. Tunnel servers that do not "
            + "support this get a single connection, as do tunnels with 1.");
        sshConnections.setArgName("n");
        options.addOption(sshConnections);

        Option dialTimeout = new Option(null, "http-dial-timeout", true,
            "Seconds to wait for a TCP connection to a target or upstream proxy before giving "
            + "up (default 5 for the API, 15 for tunnelled connections). Lower it on a network "
            + "where unreachable hosts should fail fast.");
        dialTimeout.setArgName("seconds");
        options.addOption(dialTimeout);

        Option idleTimeout = new Option(null, "http-idle-timeout", true,
            "Seconds a connection may sit with no traffic before it is closed (default 120 for "
            + "proxied HTTP, 300 for CONNECT tunnels). Raise it for long-lived idle "
            + "connections; this is what bounds a response that trickles forever.");
        idleTimeout.setArgName("seconds");
        options.addOption(idleTimeout);

        Option caCert = new Option(null, "cacert-file", true,
            "Trust an additional certificate authority, as a PEM file. Repeatable. For networks "
            + "where a proxy intercepts TLS and re-signs it with an internal CA, which the JVM "
            + "would otherwise reject. Added to the platform's trust store, not replacing it.");
        caCert.setArgName("FILE");
        // Not UNLIMITED_VALUES: that made "--cacert-file ca.pem KEY SECRET" swallow the
        // positional credentials as extra file names, and the error then quoted the
        // customer's API key back at them -- the line that gets pasted into a support
        // ticket. Repeating the option already yields every occurrence.
        options.addOption(caCert);

        Option sshHostKey = new Option(null, "ssh-host-key", true,
            "SHA-256 fingerprint the tunnel server's SSH host key must have, as printed by "
            + "ssh-keygen -lf <key> -E sha256. Repeatable, and a single value may list several "
            + "separated by commas. The account secret is the SSH password, so without a "
            + "fingerprint -- from here or from the API -- whatever answers on the tunnel port "
            + "receives it. A pin given here outranks the one the API supplies.");
        sshHostKey.setArgName("SHA256:...");
        options.addOption(sshHostKey);

        Option sshHostKeyPolicy = new Option(null, "ssh-host-key-policy", true,
            "What to do when no host key fingerprint is available: warn (default) connects "
            + "anyway and says so, require refuses to connect. Requiring one is the safe "
            + "setting and will become the default once the service publishes fingerprints for "
            + "every tunnel server; until then it is opt-in so existing tunnels keep working.");
        sshHostKeyPolicy.setArgName("warn|require");
        options.addOption(sshHostKeyPolicy);

        Option controlProxy = new Option(null, "proxy-testingbot", true,
            "Upstream proxy for reaching TestingBot itself -- the API and the SSH control "
            + "connection -- when it differs from the one test traffic uses. Same forms as "
            + "--proxy. Defaults to --proxy when not given.");
        controlProxy.setArgName("host:port");
        options.addOption(controlProxy);

        Option controlProxyAuth = new Option(null, "proxy-testingbot-userpwd", true,
            "Credentials for --proxy-testingbot. Not inherited from --proxy-userpwd: those "
            + "belong to a different proxy and must not be sent to this one.");
        controlProxyAuth.setArgName("user:pwd");
        options.addOption(controlProxyAuth);

        Option dns = new Option("dns", "dns", true,
            "Resolve hostnames with specific DNS servers instead of the system resolver."
            + " Accepts host or host:port, comma separated, e.g. 8.8.8.8 or"
            + " 10.0.0.53:5353,10.0.0.54. The first is primary and the rest are tried in order"
            + " when it does not answer. Falls back to the system resolver if none can.");
        dns.setArgName("server[,server]");
        options.addOption(dns);

        Option dnsTimeout = new Option(null, "dns-timeout", true,
            "How long to wait for each DNS server, in seconds (default 5). Only applies to"
            + " servers given with --dns.");
        dnsTimeout.setArgName("seconds");
        options.addOption(dnsTimeout);

        options.addOption(null, "dns-round-robin", false,
            "Spread queries across the --dns servers instead of treating the first as primary."
            + " For a pool whose members are equal, so one being slow does not slow everything.");

        Option localweb = new Option("w", "web", true, "Point to a directory for testing. Creates a local webserver.");
        localweb.setArgName("directory");
        options.addOption(localweb);

        options.addOption("x", "noproxy", false, "Do not start a local proxy (requires user provided proxy server on port 8087, or on the --localproxy port)");
        options.addOption("q", "nocache", false, "Bypass our Caching Proxy running on our tunnel VM.");
        options.addOption("b", "nobump", false, "Do not perform SSL bumping.");

        Option noBumpDomains = new Option(null, "nobump-domains", true,
            "Do not perform SSL bumping for these hosts, comma separated. Use when one "
            + "environment behind the tunnel presents a certificate that cannot be re-signed, "
            + "without turning bumping off everywhere. Ignored when --nobump is given, which "
            + "already covers every host.");
        noBumpDomains.setArgName("HOST,HOST");
        options.addOption(noBumpDomains);
        options.addOption("j", "localproxy", true, "The port to launch the local proxy on (default: a free port, or 8087 with --noproxy)");

        options.addOption("s", "shared", false, "Share this tunnel among team members.");
        options.addOption(null, "doctor", false, "Perform checks to detect possible misconfiguration or problems.");
        options.addOption("v", "version", false, "Displays the current version of this program");
        Option configOption = new Option(null, "config", true,
            "Read settings from a properties file. Keys are long option names without dashes"
            + " (for example: se-port = 4445). Explicit command-line flags override the file.");
        configOption.setArgName("FILE");
        options.addOption(configOption);

        return options;
    }

    /**
     * Applies every option that configures the tunnel, and validates as it goes.
     *
     * <p>Extracted from main so the validation can be exercised without starting a tunnel.
     * These are the messages a user meets when a flag is slightly wrong, and previously the
     * only way to reach any of them was to run the process and read stderr.
     */
    /**
     * Resolves the API credentials from the positional arguments, falling back to the dotfile.
     *
     * <p>Separated because the three failure messages here are the first thing a new user sees
     * when they get it wrong, and they were previously unreachable without launching the process.
     */
    static void applyCredentials(App app, CommandLine commandLine) throws ParseException {
        String clientKey = null;
        String clientSecret = null;

        if (commandLine.getArgs().length < 2) {
            String[] userdata = app.getUserData();
            if (userdata.length == 2) {
                clientKey = userdata[0];
                clientSecret = userdata[1];
            }
        }

        if ((commandLine.getArgs().length == 0) && (clientKey == null)) {
            throw new ParseException("Missing required arguments API_KEY API_SECRET\nYou can get these two values from https://testingbot.com/members/user/edit");
        }

        if ((commandLine.getArgs().length == 1) && (clientKey == null)) {
            throw new ParseException("Missing required argument API_SECRET\nYou can get this from https://testingbot.com/members/user/edit");
        }

        if ((clientKey != null) && (clientSecret != null)) {
            app.clientKey = clientKey;
            app.clientSecret = clientSecret;
        } else {
            app.clientKey = commandLine.getArgs()[0].trim();
            app.clientSecret = commandLine.getArgs()[1].trim();
        }
    }

    /**
     * Sets logback's levels for {@code --log-level}, keeping the loggers that would write
     * credentials below the level where they do.
     */
    static void applyLogbackLevels(LoggerContext loggerContext, LogLevels levels) {
        ch.qos.logback.classic.Level logbackLevel = levels.logback();
        loggerContext.getLogger("ROOT").setLevel(logbackLevel);
        loggerContext.getLogger("org.apache.hc").setLevel(logbackLevel);
        // Never enable HttpClient wire/header logging: it dumps request bodies
        // (client_key/client_secret form fields) and Authorization headers in cleartext.
        loggerContext.getLogger("org.apache.hc.client5.http.wire").setLevel(ch.qos.logback.classic.Level.ERROR);
        loggerContext.getLogger("org.apache.hc.client5.http.headers").setLevel(ch.qos.logback.classic.Level.ERROR);
        if (levels.isDebugLike()) {
            loggerContext.getLogger("org.eclipse.jetty").setLevel(logbackLevel);
            loggerContext.getLogger("com.testingbot.tunnel.proxy").setLevel(logbackLevel);
            // Except where Jetty writes headers. At DEBUG these print every request this
            // process sends or relays, unredacted: the relay's TB-Credentials (the account key
            // and secret), the pre-emptive Proxy-Authorization for --proxy-userpwd, and the
            // customer's own Authorization and Cookie headers. Measured: HttpSender,
            // HttpGenerator and ProxyHandler. --debug is what people turn on to produce a log for
            // support, so it is the log most likely to be handed to someone else. Our own
            // --log-http headers mode shows the same headers, redacted.
            for (String carriesContent : SENSITIVE_JETTY_LOGGERS) {
                loggerContext.getLogger(carriesContent).setLevel(ch.qos.logback.classic.Level.INFO);
            }
        }
    }

    /** Jetty loggers that print request or response headers at DEBUG. */
    static final java.util.List<String> SENSITIVE_JETTY_LOGGERS = java.util.List.of(
            "org.eclipse.jetty.client",
            "org.eclipse.jetty.proxy",
            "org.eclipse.jetty.http");

    /** The three logging levels a --log-level value maps to. */
    record LogLevels(Level jul, ch.qos.logback.classic.Level logback, String jetty) {
        boolean isDebugLike() {
            return logback.toInt() <= ch.qos.logback.classic.Level.DEBUG.toInt();
        }
    }

    /**
     * Maps {@code --log-level} (or {@code --debug}) onto the three logging systems in play.
     *
     * <p>Pure, so the mapping and its rejection message can be tested without reconfiguring the
     * JVM's loggers, which a test cannot undo.
     */
    static LogLevels resolveLogLevels(String levelArg) throws ParseException {
        switch (levelArg.toLowerCase(java.util.Locale.ROOT)) {
            case "error":
                return new LogLevels(Level.SEVERE, ch.qos.logback.classic.Level.ERROR, "ERROR");
            case "warn":
            case "warning":
                return new LogLevels(Level.WARNING, ch.qos.logback.classic.Level.WARN, "WARN");
            case "info":
                return new LogLevels(Level.INFO, ch.qos.logback.classic.Level.INFO, "INFO");
            case "debug":
                return new LogLevels(Level.ALL, ch.qos.logback.classic.Level.DEBUG, "DEBUG");
            case "trace":
                return new LogLevels(Level.ALL, ch.qos.logback.classic.Level.TRACE, "TRACE");
            default:
                throw new ParseException("Invalid --log-level '" + levelArg
                        + "'. Use one of: error, warn, info, debug, trace.");
        }
    }

    /** The effective level: --log-level, else --debug, else info. */
    /**
     * {@code --log-format} straight off the command line, for use before an App exists.
     *
     * <p>Validated here as well as in applyOptions, because --doctor never reaches applyOptions
     * and a typo would otherwise fall back to text without a word.
     */
    static String requestedLogFormat(CommandLine commandLine) throws ParseException {
        String value = commandLine.getOptionValue("log-format");
        if (value == null) {
            return "text";
        }
        String normalised = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalised.equals("text") && !normalised.equals("json")) {
            throw new ParseException("Invalid --log-format '" + normalised
                    + "'. Expected text or json.");
        }
        return normalised;
    }

    static String requestedLogLevel(CommandLine commandLine) {
        String levelArg = commandLine.getOptionValue("log-level");
        if (levelArg == null && commandLine.hasOption("debug")) {
            levelArg = "debug";
        }
        return levelArg == null ? "info" : levelArg;
    }

    static void applyOptions(App app, CommandLine commandLine) throws Exception {
        // Parsed here purely to validate: a typo should be a startup error with the usual
        // CLI wording, not an IllegalArgumentException from inside proxy construction.
        if (commandLine.hasOption("log-format")) {
            String value = commandLine.getOptionValue("log-format").trim().toLowerCase(java.util.Locale.ROOT);
            if (!value.equals("text") && !value.equals("json")) {
                throw new ParseException("Invalid --log-format '" + value
                        + "'. Expected text or json.");
            }
            app.setLogFormat(value);
        }

        if (commandLine.hasOption("log-http")) {
            String value = commandLine.getOptionValue("log-http").trim();
            try {
                com.testingbot.tunnel.proxy.LogHttpPolicy.parse(value);
            } catch (IllegalArgumentException unknown) {
                throw new ParseException(unknown.getMessage());
            }
            app.setLogHttp(value);
        }
        if (commandLine.hasOption("request-id-header")) {
            String value = commandLine.getOptionValue("request-id-header").trim();
            validateHeader(value, "");
            app.setRequestIdHeader(value);
        }

        if (commandLine.hasOption("header")) {
            String[] rules = commandLine.getOptionValues("header");
            validateHeaderRules("--header", rules);
            app.setHeaderRules(rules);
        }
        if (commandLine.hasOption("response-header")) {
            String[] rules = commandLine.getOptionValues("response-header");
            validateHeaderRules("--response-header", rules);
            app.setResponseHeaderRules(rules);
        }

        if (commandLine.hasOption("localhost-policy")) {
            String value = commandLine.getOptionValue("localhost-policy").trim();
            if (!value.equalsIgnoreCase("allow") && !value.equalsIgnoreCase("deny")) {
                throw new ParseException("Invalid --localhost-policy value: " + value
                        + ". Expected allow or deny.");
            }
            app.setLocalhostPolicy(value);
        }

        if (commandLine.hasOption("ws-proxy-mode")) {
            String value = commandLine.getOptionValue("ws-proxy-mode").trim();
            if (!value.equalsIgnoreCase("connect") && !value.equalsIgnoreCase("get")) {
                throw new ParseException("Invalid --ws-proxy-mode value: " + value
                        + ". Expected connect or get.");
            }
            app.setWsProxyMode(value.toLowerCase(java.util.Locale.ROOT));
        }

        if (commandLine.hasOption("connect-to")) {
            app.setConnectTo(commandLine.getOptionValue("connect-to").split(","));
        }

        if (commandLine.hasOption("allow-hosts")) {
            try {
                app.allowedHosts = com.testingbot.tunnel.proxy.AllowedHosts.parse(
                        commandLine.getOptionValue("allow-hosts"));
            } catch (IllegalArgumentException invalid) {
                throw new ParseException(invalid.getMessage());
            }
            Logger.getLogger(App.class.getName()).log(Level.INFO,
                    "Tunnel may only reach: {0}", app.allowedHosts);
        }

        if (commandLine.hasOption("fast-fail-regexps")) {
            String line = commandLine.getOptionValue("fast-fail-regexps");
            app.fastFail = line.split(",");
            Logger.getLogger(App.class.getName()).log(Level.INFO, "Fast-fail mode set for {0}", line);
        }

        applyUpstreamProxyOptions(app, commandLine);

        if (commandLine.hasOption("extra-headers")) {
            String extraHeadersValue = commandLine.getOptionValue("extra-headers");
            ObjectMapper mapper = new ObjectMapper();
            JsonNode obj;
            try {
                obj = mapper.readTree(extraHeadersValue);
            } catch (com.fasterxml.jackson.core.JacksonException malformed) {
                throw new ParseException("Invalid --extra-headers: expected a JSON object such as"
                        + " '{\"X-Header\":\"value\"}'. " + malformed.getOriginalMessage());
            }
            if (obj == null || !obj.isObject()) {
                throw new ParseException("Invalid --extra-headers: expected a JSON object such as"
                        + " '{\"X-Header\":\"value\"}'.");
            }

            Iterator<String> keyIterator = obj.fieldNames();
            while (keyIterator.hasNext()) {
                String key = keyIterator.next();
                String value = obj.get(key).asText();
                validateHeader(key, value);
                app.addCustomHeader(key, value);
            }
        }

        if (commandLine.hasOption("metrics-port")) {
            app.setMetricsPort(port(commandLine, "metrics-port"));
        }

        if (commandLine.hasOption("bind-address")) {
            try {
                app.setBindAddress(commandLine.getOptionValue("bind-address"));
            } catch (IllegalArgumentException ex) {
                throw new ParseException(ex.getMessage());
            }
        }

        String metricsAuthValue = commandLine.hasOption("metrics-auth")
                ? commandLine.getOptionValue("metrics-auth")
                : System.getenv("TESTINGBOT_METRICS_AUTH");
        if (metricsAuthValue != null && !metricsAuthValue.isEmpty()) {
            if (!metricsAuthValue.contains(":") || metricsAuthValue.startsWith(":")) {
                throw new ParseException("--metrics-auth / TESTINGBOT_METRICS_AUTH must be in the form user:password");
            }
            app.setMetricsAuth(metricsAuthValue);
        }

        if (commandLine.hasOption("tunnel-identifier")) {
            String identifierValue = commandLine.getOptionValue("tunnel-identifier");
            app.setTunnelIdentifier(identifierValue.substring(0, Math.min(identifierValue.length(), 50)));
        }

        String[] authValues = null;
        if (commandLine.hasOption("auth")) {
            authValues = commandLine.getOptionValues("auth");
        } else {
            String envAuth = System.getenv("TESTINGBOT_AUTH");
            if (envAuth != null && !envAuth.isEmpty()) {
                authValues = envAuth.split(",");
            }
        }
        if (authValues != null) {
            for (String optionValue : authValues) {
                if (optionValue.split(":").length < 4) {
                    // Only the host is repeated: the rest of a malformed entry is most likely
                    // the user name and password.
                    throw new ParseException("ERROR: Auth value must contain host:port:user:password"
                            + " (the entry for host '" + optionValue.split(":", 2)[0] + "' does not)");
                }
            }
            app.setBasicAuth(authValues);
        }

        String proxyAuthValue = commandLine.hasOption("proxy-userpwd")
                ? commandLine.getOptionValue("proxy-userpwd")
                : System.getenv("TESTINGBOT_PROXY_USERPWD");
        if (proxyAuthValue != null && !proxyAuthValue.isEmpty()) {
            try {
                app.setProxyAuth(proxyAuthValue);
            } catch (IllegalArgumentException invalid) {
                // IllegalArgumentException is not caught by main, so a mistyped
                // value produced a stack trace where every other option manages a
                // one-line message.
                throw new ParseException(invalid.getMessage());
            }
        }

        if (commandLine.hasOption("noproxy")) {
            app.noProxy = true;
        }

        if (commandLine.hasOption("pac")) {
            app.pac = commandLine.getOptionValue("pac");
        }

        if (commandLine.hasOption("readyfile")) {
            app.readyFile = commandLine.getOptionValue("readyfile").trim();
        }

        if (commandLine.hasOption("nocache")) {
            Logger.getLogger(App.class.getName()).log(Level.INFO, "Disable Caching. All requests will go through the tunnel.");
            app.bypassSquid = true;
        }

        if (commandLine.hasOption("nobump")) {
            Logger.getLogger(App.class.getName()).log(Level.INFO, "Disable SSL bumping. SSL certificates will not be rewritten.");
            app.noBump = true;
        }

        // Parsed together so the two options cannot disagree about what was asked for.
        try {
            app.bumpPolicy = com.testingbot.tunnel.proxy.BumpPolicy.parse(
                    app.noBump, commandLine.getOptionValue("nobump-domains"));
        } catch (IllegalArgumentException invalid) {
            // The convention here is a readable message, not a stack trace out of a
            // constructor: this is a path users reach by mistyping a flag.
            throw new ParseException(invalid.getMessage());
        }
        if (app.noBump && commandLine.hasOption("nobump-domains")) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING,
                    "--nobump-domains is ignored because --nobump already disables SSL bumping "
                    + "for every host.");
        } else if (!app.bumpPolicy.domains().isEmpty()) {
            Logger.getLogger(App.class.getName()).log(Level.INFO,
                    "SSL bumping disabled for: {0}", app.bumpPolicy.toString());
        }

        if (commandLine.hasOption("shared")) {
            Logger.getLogger(App.class.getName()).log(Level.INFO, "Tunnel will be shared among team members.");
            app.shared = true;
        }

        if (commandLine.hasOption("hubport")) {
            app.hubPort = port(commandLine, "hubport");
            if ((app.hubPort != 80) && (app.hubPort != 4444)) {
                throw new ParseException("The hub port must either be 80 or 4444");
            }
        }

        app.httpDialTimeoutSeconds = positiveSeconds(commandLine, "http-dial-timeout");
        if (commandLine.hasOption("ssh-connections")) {
            String value = commandLine.getOptionValue("ssh-connections").trim();
            try {
                int n = Integer.parseInt(value);
                if (n < 1 || n > MAX_SSH_CONNECTIONS) {
                    throw new NumberFormatException(value);
                }
                app.sshConnections = n;
            } catch (NumberFormatException invalid) {
                throw new ParseException("Invalid --ssh-connections '" + value
                        + "': expected a whole number from 1 to " + MAX_SSH_CONNECTIONS);
            }
        }
        app.httpIdleTimeoutSeconds = positiveSeconds(commandLine, "http-idle-timeout");

        if (commandLine.hasOption("dns")) {
            // Note: this used to set sun.net.spi.nameservice.*, the JDK 8 pluggable
            // nameservice SPI. That SPI was removed in JDK 9, so the option silently did
            // nothing for years. Resolution now goes through CustomDnsResolver, which the
            // proxy and CONNECT paths consult when dialling.
            app.setDnsServer(commandLine.getOptionValue("dns"));
        }

        if (commandLine.hasOption("dns-timeout")) {
            String value = commandLine.getOptionValue("dns-timeout").trim();
            try {
                long seconds = Long.parseLong(value);
                if (seconds <= 0) {
                    throw new NumberFormatException(value);
                }
                app.setDnsTimeout(java.time.Duration.ofSeconds(seconds));
            } catch (NumberFormatException invalid) {
                throw new ParseException("Invalid --dns-timeout '" + value
                        + "': give a whole number of seconds greater than zero.");
            }
        }
        app.setDnsRoundRobin(commandLine.hasOption("dns-round-robin"));
        if (app.isDnsRoundRobin() && app.getDnsServer() == null) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING,
                    "--dns-round-robin has no effect without --dns.");
        }

    }

    public static void main(String... args) throws Exception {
        if (!checkJavaVersion()) {
            System.exit(1);
        }

        final CommandLineParser cmdLinePosixParser = new PosixParser();
        final Options options = buildOptions();

        Statistics.setStartTime(System.currentTimeMillis());

        CommandLine commandLine;
        try {
            // Config entries are expanded into the argument list, so everything below sees
            // them exactly as if they had been typed on the command line.
            // Config entries first, then the environment for anything still unset, so the
            // parser below sees all three sources as if they had been typed on the command line.
            commandLine = cmdLinePosixParser.parse(options,
                    EnvOptions.expand(ConfigFile.expandWithSources(args, options), options));
            if (commandLine.hasOption("help")) {
                HelpFormatter help = new HelpFormatter();
                help.setWidth(180);
                help.printHelp("java -jar testingbot-tunnel.jar API_KEY API_SECRET [OPTIONS]", options);
                System.exit(0);
            } else if (commandLine.hasOption("version")) {
                System.out.println("Version: testingbot-tunnel.jar " + App.VERSION);
                System.exit(0);
            } else if (commandLine.hasOption("pac-test")) {
                if (!commandLine.hasOption("pac-local")) {
                    throw new ParseException("--pac-test also needs --pac-local.");
                }
                System.exit(pacTest(commandLine.getOptionValue("pac-local").trim(),
                        commandLine.hasOption("pac-local-sha256")
                                ? commandLine.getOptionValue("pac-local-sha256").trim()
                                : null,
                        commandLine.getOptionValue("pac-test").trim()));
            } else if (commandLine.hasOption("ready")) {
                // Queries a tunnel running in another process, so it needs no credentials and
                // must not perform any of the local setup below -- binding a proxy port here
                // would be a side effect on a machine whose tunnel is already running.
                System.exit(ReadinessProbe.probe("127.0.0.1", readinessPort(commandLine),
                        ReadinessProbe.DEFAULT_TIMEOUT_MS));
            }


            Logger logger = Logger.getLogger(App.class.getName());
            logger.setUseParentHandlers(false);
            ConsoleHandler handler = new ConsoleHandler();
            // Read from the command line rather than the App, which does not exist yet: the
            // console handler is installed before anything is parsed into an App.
            activeLogFormat = requestedLogFormat(commandLine);
            handler.setFormatter(logFormatterFor(activeLogFormat));
            logger.addHandler(handler);
            if ("json".equalsIgnoreCase(requestedLogFormat(commandLine))) {
                // Sibling JUL loggers (HttpProxy, Doctor, SSHTunnel, the handlers) publish
                // through the root handlers. Reformatting only App's left stdout interleaving
                // JSON objects with SimpleFormatter's two-line text, which a one-object-per-line
                // collector mis-parses for the majority of records.
                for (java.util.logging.Handler rootHandler
                        : Logger.getLogger("").getHandlers()) {
                    rootHandler.setFormatter(new JsonLogFormatter());
                }
                // And the other logging stack. This process logs through both: JUL for its own
                // classes and SLF4J/logback for Jetty, Apache HC and the proxy handlers, and
                // logback.xml pins its console appender to a text pattern. So --log-format json
                // produced a stream that was JSON for some records and text for others -- which
                // is not a format at all, and worse than plain text for the collector this
                // option exists to serve. The file appender below already did this; the console
                // is where almost every record actually goes.
                jsonifyLogbackConsole((LoggerContext) LoggerFactory.getILoggerFactory());
            }

            App app = new App();

            LogLevels levels = resolveLogLevels(requestedLogLevel(commandLine));
            Level julLevel = levels.jul();
            ch.qos.logback.classic.Level logbackLevel = levels.logback();
            String jettyLevel = levels.jetty();

            logger.setLevel(julLevel);
            System.setProperty("org.eclipse.jetty.LEVEL", jettyLevel);

            LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
            applyLogbackLevels(loggerContext, levels);

            boolean debugLike = levels.isDebugLike();
            if (debugLike) {
                logger.log(Level.INFO, "Running in debug-mode");
                app.setDebugMode(true);
            }

            if (commandLine.hasOption("logfile")) {
                String logfilePath = commandLine.getOptionValue("logfile");
                try {
                    FileHandler handlerFile = new FileHandler(logfilePath, true);
                    handlerFile.setFormatter(logFormatterFor(requestedLogFormat(commandLine)));
                    handlerFile.setLevel(Level.ALL);
                    // Attach to App's logger (useParentHandlers=false above) AND to the JUL root
                    // so messages from sibling loggers (HttpProxy, SSHTunnel, Doctor, ...) land in the file too.
                    logger.addHandler(handlerFile);
                    Logger.getLogger("").addHandler(handlerFile);

                    // The same file receives records from both logging stacks, so a json run
                    // must not leave logback emitting text into it. A real encoder rather than
                    // a pattern: escaping quotes with %replace silently did not work.
                    ch.qos.logback.core.encoder.Encoder<ch.qos.logback.classic.spi.ILoggingEvent>
                            encoder;
                    if ("json".equalsIgnoreCase(requestedLogFormat(commandLine))) {
                        JsonLogbackEncoder json = new JsonLogbackEncoder();
                        json.setContext(loggerContext);
                        encoder = json;
                    } else {
                        ch.qos.logback.classic.encoder.PatternLayoutEncoder pattern =
                                new ch.qos.logback.classic.encoder.PatternLayoutEncoder();
                        pattern.setContext(loggerContext);
                        pattern.setPattern("%d{ISO8601} [%thread] %-5level %logger{36} - %msg%n");
                        encoder = pattern;
                    }
                    encoder.start();
                    ch.qos.logback.core.FileAppender<ch.qos.logback.classic.spi.ILoggingEvent> fileAppender = new ch.qos.logback.core.FileAppender<>();
                    fileAppender.setContext(loggerContext);
                    fileAppender.setName("FILE");
                    fileAppender.setFile(logfilePath);
                    fileAppender.setAppend(true);
                    fileAppender.setEncoder(encoder);
                    fileAppender.start();
                    loggerContext.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME).addAppender(fileAppender);

                    logger.log(Level.INFO, "Logging to file {0}", logfilePath);
                } catch (IOException | SecurityException e) {
                    System.err.println("Cannot write logfile to " + logfilePath + ".\nMake sure the directory exists and we have permission to write there.");
                }
            }

            if (commandLine.hasOption("se-port")) {
                app.seleniumPort = port(commandLine, "se-port");
            }

            applyLocalProxyPort(app, commandLine);

            if (commandLine.hasOption("doctor")) {
                applyUpstreamProxyOptions(app, commandLine);
                app.doctor();
                return;
            }

            // Suppressed under --log-format json: four lines of ASCII art on stdout is four
            // parse failures for a collector reading one object per line, and it is the very
            // first thing it would meet.
            if (!"json".equalsIgnoreCase(requestedLogFormat(commandLine))) {
                System.out.println("----------------------------------------------------------------");
                System.out.println("  TestingBot Tunnel v" + App.VERSION + "                        ");
                System.out.println("  Questions or suggestions, please visit https://testingbot.com ");
                System.out.println("----------------------------------------------------------------");
            } else {
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                        "TestingBot Tunnel {0}", App.VERSION);
            }

            // Here rather than where the file is read: that happens before logging is set up,
            // so the warning would ignore --log-format and --logfile.
            String configPath = ConfigFile.findValue(args, "config");
            if (configPath != null) {
                ConfigFile.warnIfCredentialsExposed(Path.of(configPath));
            }

            applyCredentials(app, commandLine);

            applyOptions(app, commandLine);

            if (commandLine.hasOption("web")) {
                // Kept on the App so stop() can shut it down. It used to be constructed and
                // dropped, which left it serving the directory for the life of the JVM.
                app.localWebServer = new LocalWebServer(
                        commandLine.getOptionValue("web"), app.getBindAddress());
            }

            app.init();
            app.commandLineClient = true;
            app.boot();
            // The pid file lets an external supervisor stop this process; it is
            // only meaningful when running as a command line client.
            app.trackPid();
        } catch (org.apache.commons.cli.MissingArgumentException missingArgument) {
            // Commons CLI names the *short* option here, so "--proxy" with no value reported
            // "Missing argument for option: Y" -- a letter the user never typed.
            org.apache.commons.cli.Option option = missingArgument.getOption();
            String named = option != null && option.getLongOpt() != null
                    ? "--" + option.getLongOpt()
                    : (option != null ? "-" + option.getOpt() : "that option");
            System.err.println(named + " needs a value"
                    + (option != null && option.getArgName() != null
                        ? " (" + option.getArgName() + ")" : "") + ".");
            System.exit(2);
        } catch (ParseException parseException) {
            System.err.println(parseException.getMessage());
            System.exit(2);
        } catch (TunnelFailedException tunnelFailedException) {
            // Under json this goes through the logger instead: JUL's console handler writes to
            // stderr, so printing here would put a bare multi-line message in the middle of the
            // JSON stream -- and this is a multi-line message, so it is several parse failures.
            if ("json".equalsIgnoreCase(activeLogFormat)) {
                Logger.getLogger(App.class.getName()).log(Level.SEVERE,
                        tunnelFailedException.getMessage());
            } else {
                System.err.println(tunnelFailedException.getMessage());
            }
            System.exit(tunnelFailedException.getExitCode());
        }
    }
    /**
     * True only for the {@code main()} client. An embedder's JVM is not ours to exit, so a
     * terminal setup failure stops the tunnel and reports itself for them to observe, while the
     * command line client exits with a status a supervisor can act on.
     */
    private volatile boolean commandLineClient;
    /**
     * The format the console log stream is using, for code outside the parse block.
     *
     * <p>Static because the fatal-error path in main() runs from a catch that encloses argument
     * parsing, so the CommandLine may not exist by then -- but the formatter has already been
     * installed and the stream already has a shape that must be respected.
     */
    private static volatile String activeLogFormat = "text";
    /** The --web directory server, or null when --web was not given. */
    private LocalWebServer localWebServer;
    /**
     * Whether *this* tunnel is forwarding.
     *
     * <p>Per App, not static. `/readyz` used to answer from the process-wide gauge, so a host
     * application running two tunnels -- or one per job, overlapping -- had both endpoints
     * answering for whichever App wrote last, and stopping one reported the other as not ready.
     * The gauge is still kept in step for the single-tunnel case, which is every command line
     * run; it is process-wide by nature, since the Prometheus registry is.
     */
    private volatile boolean ready;

    /** Why a tunnel that will not come up gave up, or null while it may still succeed. */
    private volatile String setupFailure;

    /** Our JVM-wide proxy authenticator and what it replaced, so {@link #stop} can undo it. */
    private Authenticator installedProxyAuthenticator;
    private Authenticator previousDefaultAuthenticator;

    private PidPoller pidPoller;
    private TunnelPoller poller;
    private HttpForwarder httpForwarder;
    private Thread cleanupThread;

    /** Package-private so a test can stand in for the ~/.testingbot dotfile. */
    String[] getUserData() {
        if (System.getenv("TESTINGBOT_KEY") != null && System.getenv("TESTINGBOT_SECRET") != null) {
          return new String[] { System.getenv("TESTINGBOT_KEY"), System.getenv("TESTINGBOT_SECRET") };
        }
        Path dataFile = Path.of(System.getProperty("user.home"), ".testingbot");
        if (Files.exists(dataFile)) {
            CredentialFiles.warnIfReadableByOthers(dataFile, "your TestingBot key and secret");
            try (BufferedReader br = Files.newBufferedReader(dataFile)) {
                String strLine = br.readLine();
                if (strLine != null) {
                    return strLine.split(":", 2);
                }
            } catch (IOException e) {
                Logger.getLogger(App.class.getName()).log(Level.WARNING, "Could not read credentials from .testingbot file", e);
            }
        }

        return new String[]{""};
    }

    public void init() {
        cleanupThread = new Thread() {
            @Override
            public void run() {
                if (readyFile != null) {
                    File f = new File(readyFile);
                    if (f.exists() && !f.delete()) {
                        Logger.getLogger(App.class.getName()).log(Level.WARNING, "Could not delete ready file: " + readyFile);
                    }
                }

                if (tunnel != null) {
                    tunnel.stop();
                }
                setReady(false);
                try {
                    Logger.getLogger(App.class.getName()).log(Level.INFO,
                            "Shutting down your personal Tunnel Server.");
                    api.destroyTunnel();
                } catch (Exception ex) {
                    Logger.getLogger(App.class.getName()).log(Level.SEVERE, null, ex);
                }
            }
        };

        Runtime.getRuntime().addShutdownHook(cleanupThread);
    }

    Api createApi() {
        return new Api(this);
    }

    /**
     * Package-private for the same reason as {@link #createApi}: the tunnel server's port and the
     * hub host are fixed in production, so without a seam nothing that boots a whole App can run
     * anywhere but against the live service.
     */
    ssh.SSHTunnel createTunnel(String serverIp) throws Exception {
        return new ssh.SSHTunnel(this, serverIp);
    }

    public void boot() throws Exception {
        // Set here, not only in main(): an embedder constructs App directly, leaving startTime at
        // zero, so uptime was reported as seconds since the epoch -- a number that keeps climbing
        // and so never looks obviously wrong. main() sets it earlier to cover startup too.
        if (Statistics.getStartTime() == 0) {
            Statistics.setStartTime(System.currentTimeMillis());
        }

        setupFailure = null;

        // Loaded before the create call rather than when the local proxy starts. By then a
        // tunnel server had been provisioned for a PAC file that was never going to load -- a
        // plain-http URL without --pac-local-sha256, a digest mismatch, a syntax error -- and
        // the failure arrived after the wait for it. Cached, so the proxy reuses this load.
        // Not under --noproxy: there is no local proxy to route, and the file was never read.
        if (!noProxy) {
            try {
                getPacPolicy();
            } catch (com.testingbot.tunnel.pac.PacException unusable) {
                throw new TunnelFailedException(unusable.getMessage(), 1, unusable);
            }
        }

        api = createApi();
        JsonNode tunnelData = null;

        try {
            tunnelData = api.createTunnel();
        } catch (Exception e) {
            throw new TunnelFailedException("Creating a new tunnel failed, please make sure you're supplying correct credentials and that you can connect to the TestingBot network.\nUse --doctor to verify if everything is set up correctly.\n" + e.getMessage(), 1, e);
        }

        if (tunnelData == null || !tunnelData.isObject()) {
            throw new TunnelFailedException(Api.UNEXPECTED_RESPONSE + "not a JSON object", 1);
        }

        if (tunnelData.has("error")) {
            String error = "An error ocurred: " + tunnelData.get("error").asText();
            if (tunnelData.get("error").asText().contains("401")) {
                error += "\nMissing required arguments API_KEY API_SECRET\nYou can get these two values from https://testingbot.com/members/user/edit";
            }
            throw new TunnelFailedException(error, 1);
        }

        // Validated here rather than dereferenced below: a response without "state", or without
        // a numeric "id", surfaced as a NullPointerException or NumberFormatException stack
        // trace that named neither the API nor what it had left out. The id is kept before the
        // state is checked, so the cleanup on the way out can still delete the tunnel.
        final String state;
        try {
            this.tunnelID = Api.tunnelIdOf(tunnelData);
            api.setTunnelID(tunnelID);
            state = Api.stateOf(tunnelData);
        } catch (IllegalStateException unexpected) {
            throw new TunnelFailedException(unexpected.getMessage(), 1, unexpected);
        }

        startInsightServer();


        TunnelMetrics.setTunnelInfo(App.VERSION, this.tunnelID, this.tunnelIdentifier);

        // Both sides have to parse before anyone is told to upgrade. An unreadable local
        // version used to compare as 0.0 and so nagged on every single startup, and an
        // unexpected value from the API would have thrown out of boot() entirely.
        Version latest = Version.parse(tunnelData.path("version").asText(null));
        if (latest != null && RELEASE != null && RELEASE.isOlderThan(latest)) {
            // Logged, not printed: boot() runs inside whatever process embeds this, and a
            // library writing to the host application's stderr is noise it cannot switch off.
            // The command line client's console handler puts it on the terminal as before.
            Logger.getLogger(App.class.getName()).log(Level.INFO,
                    "A new version ({0}) is available for download at https://testingbot.com. "
                            + "You have version {1}.", new Object[]{latest, App.VERSION});
        }

        Logger.getLogger(App.class.getName()).log(Level.INFO, "Please wait while your personal Tunnel Server is being setup. Shouldn't take more than a minute.\nWhen the tunnel is ready you will see a message \"You may start your tests.\"");

        if (state.equals("READY")) {
            this.tunnelReady(tunnelData);
        } else {
            poller = new TunnelPoller(this, String.valueOf(tunnelID));
        }
    }

    public void startInsightServer() {
        // Replace rather than stack: boot() runs again on a tunnel rebuild, and a second server
        // on the same port simply fails to bind.
        stopInsightServer();
        insightServer = new InsightServer(this);
    }

    private void stopInsightServer() {
        if (insightServer != null) {
            insightServer.stop();
            insightServer = null;
        }
    }

    public void trackPid() {
        pidPoller = new PidPoller(this);
    }

    /**
     * Gives up on a tunnel that cannot be set up, from a thread with nobody to throw to.
     *
     * <p>The poller and {@link #tunnelReady} both run on timer threads, so a failure there used
     * to be logged and dropped: the scheduler stopped, but the metrics server kept answering and
     * the process stayed alive forever, never ready and no longer trying. Neither a supervisor
     * nor a container could tell that from a tunnel still coming up.
     *
     * <p>Everything is released either way. The command line client then exits with a status;
     * an embedder is left a stopped App whose {@code /readyz} says what happened.
     */
    public void setupFailed(String reason, int exitCode) {
        Logger.getLogger(App.class.getName()).log(Level.SEVERE, reason);
        this.setupFailure = reason;
        try {
            stop();
        } catch (Exception cleanupFailed) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING,
                    "Cleanup after a failed setup did not complete", cleanupFailed);
        }
        // After stop(), which sets it false itself -- but stop() is also the ordinary teardown,
        // so being explicit here keeps the reason for the gauge attached to this path.
        setReady(false);
        if (commandLineClient) {
            // Already logged above; printing it again would duplicate it under text and break
            // the stream under json.
            if (!"json".equalsIgnoreCase(activeLogFormat)) {
                System.err.println(reason);
            }
            System.exit(exitCode);
        }
    }

    public void stop() {
        setReady(false);
        cancelSelfTestRetry();

        if (tunnel != null) {
            tunnel.stop(true);
        }

        if (httpForwarder != null) {
            httpForwarder.stop();
        }

        // The local proxy has to go too, and after the tunnel that feeds it. Leaving it running
        // kept its port bound, so the reconnect monitor's last resort -- stop() then boot() after
        // the retry limit -- could not rebind and the tunnel died instead of recovering. It also
        // leaked a Jetty server per App for anything embedding this.
        if (httpProxy != null) {
            httpProxy.stop();
            httpProxy = null;
        }

        stopInsightServer();

        if (localWebServer != null) {
            localWebServer.stop();
            localWebServer = null;
        }

        if (poller != null) {
            poller.cancel();
        }

        if (pidPoller != null) {
            pidPoller.cancel();
            pidPoller = null;
        }

        // The ready file says "this tunnel is forwarding", so it must not outlive the tunnel.
        // The shutdown hook below removes it when the JVM exits, which covers the command line
        // client but not an explicit stop(): an embedder running a tunnel per job left a stale
        // file claiming the previous job's tunnel was ready, and the reconnect monitor's
        // stop()/boot() rebuild left one across the window where nothing was forwarding.
        if (readyFile != null) {
            File f = new File(readyFile);
            if (f.exists() && !f.delete()) {
                Logger.getLogger(App.class.getName()).log(Level.WARNING,
                        "Could not delete ready file: {0}", readyFile);
            }
        }

        restoreDefaultAuthenticator();
        Api.forgetSocksCredentials(
                com.testingbot.tunnel.proxy.ProxySpec.parse(getControlProxy()));

        // Without this, an embedder that starts a tunnel per job leaks one
        // shutdown hook per App instance for the lifetime of the JVM.
        if (cleanupThread != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(cleanupThread);
            } catch (IllegalStateException alreadyShuttingDown) {
                // the JVM is on its way down and will run the hook itself
            }
            cleanupThread = null;
        }

        // api is null when stop() is called after boot() failed, which is the
        // normal path for an embedder cleaning up in a finally block.
        if (api != null) {
            try {
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                        "Shutting down your personal Tunnel Server.");
                api.destroyTunnel();
            } catch (Exception ex) {
                Logger.getLogger(App.class.getName()).log(Level.SEVERE, null, ex);
            }
        }
    }

    public void tunnelReady(JsonNode apiResponse) {
        // server is booted, make the connection
        try {
            String _serverIP = apiResponse.get("ip").asText();
            // Here rather than in boot(): this is reached both directly and from TunnelPoller,
            // and when the create response was not yet READY it is the *polled* response that
            // describes the server about to be dialled. Adopting only in boot() left every
            // polled tunnel unverified.
            adoptApiHostKeyFingerprint(apiResponse);
            adoptApiSshUser(apiResponse);
            tunnel = createTunnel(_serverIP);
            if (tunnel.isAuthenticated()) {
                this.serverIP = _serverIP;
                Logger.getLogger(App.class.getName()).log(Level.INFO, "Successfully authenticated, setting up forwarding.");
                tunnel.createPortForwarding();
                boolean healthy = this.startProxies() && tunnel.isForwardingEstablished();
                // Gated on the self-test, not merely on having got this far. /readyz means "the
                // tunnel is forwarding", and every check startProxies() runs is a check that
                // traffic will actually arrive -- the Selenium relay reaching the hub, the
                // reverse forward reaching the local proxy, the proxy reaching the internet. A
                // tunnel that failed one of those carries nothing, so reporting it ready told
                // container probes and --readyfile integrations to send work to something that
                // could not do any. It stays not-ready until a reconnect succeeds.
                setReady(healthy);
                if (healthy) {
                    writeReadyFile();
                    Logger.getLogger(App.class.getName()).log(Level.INFO, "The Tunnel is ready, ip: {0}\nYou may start your tests.", _serverIP);
                } else {
                    Logger.getLogger(App.class.getName()).log(Level.SEVERE, "The Tunnel is up (ip: {0}) but its self-test failed, so it is not reporting ready; tests will not work until this is resolved.", _serverIP);
                    scheduleSelfTestRetry();
                }
                Logger.getLogger(App.class.getName()).log(Level.INFO, "To stop the tunnel, press CTRL+C");
            }
        } catch (TunnelFailedException tunnelFailedException) {
            // fatal: let it reach the caller of boot() so the command line
            // client can exit and an embedder can handle it
            throw tunnelFailedException;
        } catch (Exception ex) {
            // Not merely logged: this runs on a timer thread when it is reached from the poller,
            // so returning here left a process that was alive, unready and no longer trying.
            Logger.getLogger(App.class.getName()).log(Level.SEVERE, "Something went wrong while setting up the Tunnel.", ex);
            setupFailed("Could not set up the tunnel: " + ex.getMessage(), 1);
        }
    }

    /**
     * Puts back whatever {@code Authenticator.getDefault()} was before {@code --proxy-userpwd}.
     *
     * <p>{@code Authenticator.setDefault} is JVM-wide and there is no other hook for the JDK's
     * proxy authentication, so a tunnel embedded in a host application installs something that
     * outlives it. Left in place, a stopped tunnel's credentials went on being offered for the
     * proxy it named, and a host starting a tunnel per job stacked one delegating authenticator
     * per job for the life of the process.
     *
     * <p>Only when ours is still the default: if something else installed one afterwards, it has
     * ours in its chain and removing it here would break that instead.
     */
    private void restoreDefaultAuthenticator() {
        if (installedProxyAuthenticator == null) {
            return;
        }
        if (Authenticator.getDefault() == installedProxyAuthenticator) {
            Authenticator.setDefault(previousDefaultAuthenticator);
        }
        installedProxyAuthenticator = null;
        previousDefaultAuthenticator = null;
    }

    /**
     * Blocks until this tunnel is forwarding, it gives up, or the timeout expires.
     *
     * <p>For embedders. {@code boot()} returns as soon as the tunnel has been *created*, and when
     * the server was not yet READY the rest happens on the poller's timer thread -- so a caller
     * that started running tests when {@code boot()} returned was racing the tunnel it had just
     * asked for. Polling is enough here: readiness changes once, and a caller that wants to know
     * the instant it does can read {@link #isReady()} itself.
     *
     * @param timeout how long to wait
     * @return true if the tunnel became ready, false on a timeout or a failed setup
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public boolean awaitReady(java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (ready) {
                return true;
            }
            if (setupFailure != null) {
                // Terminal: nothing is still trying, so waiting out the clock would only delay
                // the caller's own error handling.
                return false;
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(50);
        }
    }

    /**
     * @return why the tunnel gave up, or null if it has not -- for an embedder that wants the
     *         reason rather than the log line {@link #setupFailed} writes
     */
    public String getSetupFailure() {
        return setupFailure;
    }

    /**
     * @return true when this tunnel is forwarding, which is what {@code /readyz} answers
     */
    public boolean isReady() {
        return ready;
    }

    /**
     * Records readiness for this App and mirrors it to the process-wide gauge.
     *
     * <p>Public because the reconnect monitor lives in another package and reports through
     * {@link ssh.ReconnectHost}; it is not part of what an embedder is expected to call. The
     * gauge stays in step because a single-tunnel process -- every command line run -- is what
     * {@code tunnel_up} describes. With two tunnels in one JVM the gauge is whichever wrote
     * last, while {@code /readyz} on each metrics port answers for its own App.
     */
    public void setReady(boolean ready) {
        this.ready = ready;
        TunnelMetrics.setTunnelUp(ready);
    }

    /** Package-private so ReadinessGatingTest can drive a failing startup. */
    boolean startProxies() {
        httpForwarder = new HttpForwarder(this);

        if (!this.noProxy) {
            try {
                this.httpProxy = new HttpProxy(this);
            } catch (HttpProxy.HttpProxyStartException ex) {
                throw new TunnelFailedException(ex.getMessage(), 1, ex);
            }
        }

        if (tunnel != null) {
            // Before the self-test: on a server with tunnel-mux, port 2010 is only served once
            // the server has reached this proxy through one of our forwards.
            tunnel.settleForwarding();
        }
        return selfTest();
    }

    /**
     * The startup self-test, separated from building the listeners so it can be repeated.
     *
     * <p>Each check is a check that traffic will actually arrive. They can fail for reasons that
     * pass a moment later -- the hub refusing a connection while the tunnel server finishes
     * booting, say -- and a single such failure used to leave a connected tunnel reporting 503 for
     * as long as SSH stayed up, with nothing retrying it. {@link #scheduleSelfTestRetry} is what
     * resolves that; this method is the part worth repeating.
     */
    boolean selfTest() {
        boolean healthy = true;

        if (!httpForwarder.testForwarding()) {
            Logger.getLogger(App.class.getName()).log(Level.SEVERE, "! Forwarder testing failed, localhost port {0} does not seem to be able to reach our hub (hub.testingbot.com)", Integer.toString(getSeleniumPort()));
            healthy = false;
        }

        if (!this.noProxy && this.httpProxy != null) {
            if (tunnel != null && !tunnel.verifyReverseForwardDelivery()) {
                Logger.getLogger(App.class.getName()).log(Level.SEVERE, "! Reverse port forwarding cannot reach the local proxy on port {0}, traffic through the tunnel will fail", Integer.toString(getJettyPort()));
                healthy = false;
            }
            if (!shouldRunProxyCallbackTest()) {
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                        "Skipping external loopback callback test because destination policy or routing is configured; local forwarding checks still apply.");
            } else if (!this.httpProxy.testProxy()) {
                Logger.getLogger(App.class.getName()).log(Level.SEVERE, "! Tunnel might not work properly, test failed");
                healthy = false;
            }
        }

        return healthy;
    }

    /** How long between self-test retries, and how many are attempted before giving up. */
    static final long SELF_TEST_RETRY_INTERVAL_MS = 30_000L;
    /**
     * The first retry comes quickly. The usual startup failure is a race -- the tunnel server's
     * proxy not yet routing to a forward registered a moment ago -- that is over within a second,
     * and waiting the full 30 seconds held every test back by that much.
     */
    static final long SELF_TEST_FIRST_RETRY_MS = 2_000L;
    static final int SELF_TEST_RETRY_ATTEMPTS = 10;

    private Timer selfTestRetryTimer;
    /** Package-private so a test does not have to wait the production interval. */
    long selfTestRetryIntervalMs = SELF_TEST_RETRY_INTERVAL_MS;

    /** Package-private so a test can drive the retry without a live SSH session. */
    boolean tunnelIsForwarding() {
        return tunnel != null && tunnel.isAnyConnectionForwarding();
    }

    /**
     * Re-runs {@link #selfTest} while SSH stays connected, until it passes or the attempts run
     * out.
     *
     * <p>Readiness is gated on the self-test, so a transient failure at startup -- the hub not
     * yet accepting connections on a tunnel server that has only just booted -- otherwise
     * pinned this process at 503 forever, with a working SSH session and nothing that would
     * ever look again. Reconnects already re-run the whole sequence; this covers the case where
     * the connection never drops.
     */
    synchronized void scheduleSelfTestRetry() {
        if (selfTestRetryTimer != null) {
            return;
        }
        Timer timer = new Timer("SelfTestRetry-" + getJettyPort(), true);
        selfTestRetryTimer = timer;
        timer.schedule(new TimerTask() {
            private int attempts;

            @Override
            public void run() {
                attempts += 1;
                if (!tunnelIsForwarding()) {
                    // Not our failure to retry: the reconnect monitor owns a dropped session and
                    // re-runs startProxies() itself when it comes back.
                    return;
                }
                boolean healthy;
                try {
                    healthy = selfTest();
                } catch (RuntimeException ex) {
                    Logger.getLogger(App.class.getName()).log(Level.WARNING,
                            "Self-test retry failed", ex);
                    healthy = false;
                }
                if (healthy) {
                    setReady(true);
                    writeReadyFile();
                    Logger.getLogger(App.class.getName()).log(Level.INFO,
                            "The Tunnel self-test passed on retry {0}; the tunnel is ready.",
                            attempts);
                    cancelSelfTestRetry();
                } else if (attempts >= SELF_TEST_RETRY_ATTEMPTS) {
                    Logger.getLogger(App.class.getName()).log(Level.SEVERE,
                            "The Tunnel self-test still fails after {0} retries; giving up. "
                                    + "The tunnel stays not ready.", attempts);
                    cancelSelfTestRetry();
                }
            }
        }, Math.min(SELF_TEST_FIRST_RETRY_MS, selfTestRetryIntervalMs), selfTestRetryIntervalMs);
    }

    /**
     * Called by the tunnel when it re-established port 2010 on a session that stayed up. Nothing
     * else re-checks readiness in that case, so the tunnel would otherwise stay not-ready with a
     * working forward.
     */
    public void reverseForwardRestored() {
        if (!isReady()) {
            scheduleSelfTestRetry();
        }
    }

    synchronized void cancelSelfTestRetry() {
        if (selfTestRetryTimer != null) {
            selfTestRetryTimer.cancel();
            selfTestRetryTimer = null;
        }
    }

    /** The external callback targets a temporary loopback server, outside user test targets. */
    boolean shouldRunProxyCallbackTest() {
        return getProxy() == null && getPacLocal() == null
                && !"deny".equalsIgnoreCase(getLocalhostPolicy())
                && getAllowedHosts().isUnrestricted()
                && (getFastFail() == null || getFastFail().length == 0)
                && (getConnectTo() == null || getConnectTo().length == 0);
    }

    /**
     * Touches {@code --readyfile}.
     *
     * <p>Only from the healthy path. It used to be written at the end of startProxies()
     * regardless of what those checks found, so a tunnel whose forwarding test had just failed
     * still announced itself ready to whatever was waiting on the file.
     */
    /** Package-private, for the readiness tests; the CLI assigns the field directly. */
    void setNoProxy(boolean noProxy) {
        this.noProxy = noProxy;
    }

    /** Package-private, for the readiness tests; the CLI assigns the field directly. */
    void setReadyFile(String readyFile) {
        this.readyFile = readyFile;
    }

    void writeReadyFile() {
        if (this.readyFile == null) {
            return;
        }
        File f = new File(this.readyFile);
        if (f.exists()) {
            f.setLastModified(System.currentTimeMillis());
            return;
        }
        try (FileWriter fw = new FileWriter(f.getAbsoluteFile());
             BufferedWriter bw = new BufferedWriter(fw)) {
            bw.write("TestingBot Tunnel Ready");
        } catch (IOException ex) {
            Logger.getLogger(App.class.getName()).log(Level.SEVERE, "Could not create readyfile. Please make sure the directory exists and we have permission write to this directory." , ex);
        }
    }

    /**
     * Evaluates a PAC file against one URL and prints the outcome.
     *
     * <p>A PAC file decides where a customer's traffic goes, and the usual way to discover it is
     * wrong is that some requests quietly take the wrong route. Being able to ask directly turns
     * that into a one-line check.
     */
    static int pacTest(String location, String expectedSha256, String url) {
        try {
            // Loaded exactly as the tunnel will load it, digest and all: a --pac-test that
            // accepted a document the tunnel would refuse is worse than no check at all.
            com.testingbot.tunnel.pac.PacPolicy policy =
                    com.testingbot.tunnel.pac.PacPolicy.load(location, expectedSha256);
            String host = java.net.URI.create(url).getHost();
            if (host == null) {
                System.err.println("Could not read a host from " + url
                        + "; expected something like https://example.com/path");
                return 1;
            }
            String answer = policy.evaluateRaw(url, host);
            com.testingbot.tunnel.pac.PacResult result =
                    com.testingbot.tunnel.pac.PacResult.parseOrNull(answer);
            System.out.println("PAC file : " + location);
            System.out.println("URL      : " + url);
            System.out.println("Host     : " + host);
            if (result == null) {
                // What the tunnel does with it, not what parse() would make of it: reporting
                // "direct" here while traffic went to --proxy is the gap this check exists for.
                System.out.println("Result   : no usable directive in \""
                        + com.testingbot.tunnel.pac.PacResult.redactForLog(answer) + "\"");
                System.out.println("Egress   : the --proxy if one is configured, otherwise direct");
                return 0;
            }
            System.out.println("Result   : " + result);
            System.out.println("Egress   : " + (result.first().isDirect()
                    ? "direct connection"
                    : "via " + result.first().toProxySpec()));
            return 0;
        } catch (RuntimeException failure) {
            System.err.println(failure.getMessage());
            return 1;
        }
    }

    /** The metrics port --ready should query: the flag if given, otherwise the default. */
    /**
     * Applies the upstream-proxy options.
     *
     * <p>Called from the --doctor branch as well as the normal path: the Kerberos diagnostics
     * are useless if doctor runs before --proxy and --proxy-auth-scheme have been read, which is
     * where they sit in the argument handling below.
     */
    static void applyUpstreamProxyOptions(App app, CommandLine commandLine) throws ParseException {
        // Parsed here rather than with the rest of the options because --doctor calls this
        // method directly and nothing else: a diagnostic that could not see the control proxy
        // or the extra authorities would report on a configuration the user is not running.
        if (commandLine.hasOption("krb5-hosts")) {
            try {
                app.negotiateHosts = com.testingbot.tunnel.proxy.NegotiateHosts.parse(
                        commandLine.getOptionValue("krb5-hosts"));
            } catch (IllegalArgumentException invalid) {
                throw new ParseException(invalid.getMessage());
            }
            if (!app.negotiateHosts.isEmpty()) {
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                        "Kerberos credentials will be sent to: {0}", app.negotiateHosts);
                if (app.getKrb5KeyTab() == null) {
                    Logger.getLogger(App.class.getName()).log(Level.INFO,
                            "No --krb5-keytab given, so the ambient ticket cache will be used.");
                }
            }
        }

        if (commandLine.hasOption("ssh-host-key")) {
            try {
                app.setSshHostKeyPins(ssh.HostKeyPins.parse(
                        String.join(",", commandLine.getOptionValues("ssh-host-key"))));
            } catch (IllegalArgumentException invalid) {
                throw new ParseException("Invalid --ssh-host-key value: " + invalid.getMessage());
            }
        }

        if (commandLine.hasOption("ssh-host-key-policy")) {
            String value = commandLine.getOptionValue("ssh-host-key-policy").trim();
            if (!value.equalsIgnoreCase("warn") && !value.equalsIgnoreCase("require")) {
                throw new ParseException("Invalid --ssh-host-key-policy value: " + value
                        + ". Expected warn or require.");
            }
            app.setSshHostKeyPolicy(value.toLowerCase(java.util.Locale.ROOT));
        }

        if (commandLine.hasOption("cacert-file")) {
            try {
                app.setCaCertificates(com.testingbot.tunnel.proxy.CaCertificates.load(
                        commandLine.getOptionValues("cacert-file")));
            } catch (IllegalArgumentException invalid) {
                throw new ParseException(invalid.getMessage());
            }
            if (app.getCaCertificates() != null) {
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                        "Trusting {0} additional certificate authority/authorities",
                        app.getCaCertificates().size());
            }
        }

        if (commandLine.hasOption("proxy-testingbot")) {
            String controlValue = commandLine.getOptionValue("proxy-testingbot").trim();
            if (com.testingbot.tunnel.proxy.ProxySpec.hasUserInfo(controlValue)) {
                throw new ParseException("--proxy-testingbot must not contain credentials "
                        + "(user:password@). Pass them with --proxy-testingbot-userpwd instead.");
            }
            if (com.testingbot.tunnel.proxy.ProxySpec.parse(controlValue) == null) {
                throw new ParseException("Invalid --proxy-testingbot '" + controlValue
                        + "'; expected host:port, http://host:port or socks5://host:port");
            }
            app.setControlProxy(controlValue);
            Logger.getLogger(App.class.getName()).log(Level.INFO,
                    "TestingBot API and SSH will use the upstream proxy {0}", controlValue);
        }
        if (commandLine.hasOption("proxy-testingbot-userpwd")) {
            String controlAuth = commandLine.getOptionValue("proxy-testingbot-userpwd");
            if (controlAuth == null || !controlAuth.contains(":")) {
                throw new ParseException(
                        "--proxy-testingbot-userpwd must be in the form user:password");
            }
            app.setControlProxyAuth(controlAuth);
        }
        if (!commandLine.hasOption("proxy-testingbot")
                && commandLine.hasOption("proxy-testingbot-userpwd")) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING,
                    "--proxy-testingbot-userpwd has no effect without --proxy-testingbot.");
        }

        if (commandLine.hasOption("proxy")) {
                try {
                    app.setProxy(commandLine.getOptionValue("proxy"));
                } catch (IllegalArgumentException invalid) {
                    throw new ParseException(invalid.getMessage());
                }
        }
        if (commandLine.hasOption("pac-local-sha256")) {
            app.setPacLocalSha256(commandLine.getOptionValue("pac-local-sha256").trim());
        }

        if (commandLine.hasOption("pac-local")) {
            app.setPacLocal(commandLine.getOptionValue("pac-local").trim());
        }
            if (commandLine.hasOption("proxy-auth-scheme")) {
                String value = commandLine.getOptionValue("proxy-auth-scheme").trim();
                try {
                    com.testingbot.tunnel.proxy.ProxyAuthenticator.Scheme.parse(value);
                } catch (IllegalArgumentException unknown) {
                    throw new ParseException("Invalid --proxy-auth-scheme value: " + value
                            + ". Expected basic or negotiate.");
                }
                app.setProxyAuthScheme(value);
            }
            if (commandLine.hasOption("proxy-spn")) {
                app.setProxySpn(commandLine.getOptionValue("proxy-spn").trim());
            }
            if (commandLine.hasOption("krb5-keytab")) {
                app.setKrb5KeyTab(commandLine.getOptionValue("krb5-keytab").trim());
            }
            if (commandLine.hasOption("krb5-principal")) {
                app.setKrb5Principal(commandLine.getOptionValue("krb5-principal").trim());
            }
            if (app.getKrb5KeyTab() != null && app.getKrb5Principal() == null) {
                throw new ParseException("--krb5-keytab also needs --krb5-principal.");
            }

    }

    static int readinessPort(CommandLine commandLine) throws ParseException {
        if (commandLine.getOptionValue("metrics-port") == null) {
            return DEFAULT_METRICS_PORT;
        }
        // port(), like every other port option. This checked the syntax but not the range, so
        // --ready --metrics-port 99999 got past it and died in ReadinessProbe with an uncaught
        // IllegalArgumentException and a stack trace -- from the one command whose entire
        // contract is to exit 0 or 1 for a container probe to read.
        return port(commandLine, "metrics-port");
    }

    public void doctor() {
        Doctor doctor = new Doctor(this);
        if (doctor.hasFailures()) {
            throw new TunnelFailedException("Doctor detected one or more problems, see the output above.", 1);
        }
    }

    public HttpProxy getHttpProxy() {
        return httpProxy;
    }

    /**
     * Public because the reconnect adapter's test lives in the ssh package. startProxies() owns
     * this in production; nothing else should be assigning it.
     */
    public void setHttpProxy(HttpProxy httpProxy) {
        this.httpProxy = httpProxy;
    }

    public int getTunnelID() {
        return tunnelID;
    }

    public Api getApi() {
        return api;
    }

    public int getJettyPort() {
        return jettyPort;
    }

    public void setFreeJettyPort() {
        try (ServerSocket serverSocket = _findAvailableSocket()) {
            if (serverSocket == null) {
                Logger.getLogger(App.class.getName()).log(Level.WARNING, "Could not find available port for Jetty, using default 8087");
                setJettyPort(8087);
                return;
            }
            int port = serverSocket.getLocalPort();
            setJettyPort(port);
        } catch (IOException e) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING, "Error finding available port: " + e.getMessage());
            setJettyPort(8087);
        }
    }

    private ServerSocket _findAvailableSocket() {
        try {
            return new ServerSocket(0);
        } catch (IOException ex) {
            return null;
        }
    }

    public int getHubPort() {
        return hubPort;
    }

    /**
     * @return the clientKey
     */
    public String getClientKey() {
        return clientKey;
    }

    /**
     * @return the clientSecret
     */
    public String getClientSecret() {
        return clientSecret;
    }

    public void setClientKey(String key) {
        clientKey = key;
    }

    public void setClientSecret(String secret) {
        clientSecret = secret;
    }

    /**
     * Sets the upstream proxy server address.
     *
     * @param p proxy address in format "host:port" or "host" (defaults to port 80)
     * @throws IllegalArgumentException if proxy format is invalid
     */
    public void setProxy(String p) {
        if (p == null || p.trim().isEmpty()) {
            proxy = p;
            return;
        }
        String trimmed = p.trim();
        // Validation lives in ProxySpec so the CLI accepts exactly the forms the proxy layer
        // understands. Parsing it here separately is what let "--proxy socks5://host:port" --
        // a form this option advertises -- die with NumberFormatException before the tunnel
        // even started.
        if (com.testingbot.tunnel.proxy.ProxySpec.hasUserInfo(trimmed)) {
            // The value is not repeated: the part that makes it invalid is the password.
            throw new IllegalArgumentException(
                "--proxy must not contain credentials (user:password@). Pass them with "
                + "--proxy-userpwd instead.");
        }
        if (com.testingbot.tunnel.proxy.ProxySpec.parse(trimmed) == null) {
            throw new IllegalArgumentException(
                "Invalid --proxy value: " + p
                + ". Expected host:port, http://host:port or socks5://host:port.");
        }
        proxy = trimmed;
    }

    public String getProxy() {
        return proxy;
    }

    /**
     * @return the fastFail
     */
    public String getPacLocal() {
        return pacLocal;
    }

    public void setPacLocal(String pacLocal) {
        this.pacLocal = pacLocal;
        this.pacPolicy = null;
    }

    /** @return the digest --pac-local must have, or null when none was configured */
    public String getPacLocalSha256() {
        return pacLocalSha256;
    }

    public void setPacLocalSha256(String pacLocalSha256) {
        this.pacLocalSha256 = pacLocalSha256;
        this.pacPolicy = null;
    }

    /** Loaded once and shared; null when --pac-local was not given. */
    public synchronized com.testingbot.tunnel.pac.PacPolicy getPacPolicy() {
        if (pacPolicy == null && pacLocal != null) {
            pacPolicy = com.testingbot.tunnel.pac.PacPolicy.load(
                    pacLocal, pacLocalSha256, pacFetchOptions());
        }
        return pacPolicy;
    }

    /**
     * How to reach a remote {@code --pac-local} document.
     *
     * <p>The fetch used to ignore both {@code --proxy} and {@code --cacert-file}, so on a
     * proxy-only network the URL was unreachable and on a TLS-intercepting network the
     * handshake failed against a CA the JVM has never seen -- the exact network
     * {@code --cacert-file} exists for. Either way the tunnel refused to start over a document
     * it had been told how to reach.
     */
    com.testingbot.tunnel.pac.PacPolicy.FetchOptions pacFetchOptions() {
        java.net.Proxy proxy = null;
        com.testingbot.tunnel.proxy.ProxySpec spec =
                com.testingbot.tunnel.proxy.ProxySpec.parse(getProxy());
        if (spec != null) {
            proxy = new java.net.Proxy(
                    spec.isSocks5() ? java.net.Proxy.Type.SOCKS : java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress(spec.getHost(), spec.getPort()));
        }
        javax.net.ssl.SSLSocketFactory sslSocketFactory = null;
        if (caCertificates != null) {
            try {
                sslSocketFactory = caCertificates.sslContext().getSocketFactory();
            } catch (java.security.GeneralSecurityException ex) {
                // Not fatal here: the fetch still runs against the platform trust store, and if
                // that is not enough it fails with a certificate error naming the real problem.
                Logger.getLogger(App.class.getName()).log(Level.WARNING,
                        "Could not apply --cacert-file to the PAC fetch", ex);
            }
        }
        return proxy == null && sslSocketFactory == null
                ? null
                : new com.testingbot.tunnel.pac.PacPolicy.FetchOptions(proxy, sslSocketFactory);
    }

    public String getProxyAuthScheme() {
        return proxyAuthScheme;
    }

    public void setProxyAuthScheme(String proxyAuthScheme) {
        this.proxyAuthScheme = proxyAuthScheme;
    }

    public String getProxySpn() {
        return proxySpn;
    }

    public void setProxySpn(String proxySpn) {
        this.proxySpn = proxySpn;
    }

    public String getKrb5KeyTab() {
        return krb5KeyTab;
    }

    public void setKrb5KeyTab(String krb5KeyTab) {
        this.krb5KeyTab = krb5KeyTab;
    }

    public String getKrb5Principal() {
        return krb5Principal;
    }

    public void setKrb5Principal(String krb5Principal) {
        this.krb5Principal = krb5Principal;
    }

    /** The authenticator every egress path uses for the upstream proxy. */
    public com.testingbot.tunnel.proxy.ProxyAuthenticator proxyAuthenticator() {
        return com.testingbot.tunnel.proxy.ProxyAuthenticator.create(
                com.testingbot.tunnel.proxy.ProxyAuthenticator.Scheme.parse(proxyAuthScheme),
                getProxyAuth(), proxySpn,
                krb5KeyTab == null ? null : java.nio.file.Path.of(krb5KeyTab),
                krb5Principal,
                // Bound to the proxy the credentials were given for. --pac-local can name a
                // different one per destination, and that proxy is not this one.
                proxyHostOf(getProxy()));
    }

    /** @return the host part of a {@code host:port} proxy value, or null when unset */
    static String proxyHostOf(String proxy) {
        com.testingbot.tunnel.proxy.ProxySpec spec =
                com.testingbot.tunnel.proxy.ProxySpec.parse(proxy);
        return spec == null ? null : spec.getHost();
    }

    public String getLogHttp() {
        return logHttp;
    }

    /** {@code text} or {@code json}; see {@link JsonLogFormatter}. */
    public String getLogFormat() {
        return logFormat;
    }

    public void setLogFormat(String logFormat) {
        this.logFormat = logFormat == null ? "text" : logFormat;
    }

    /**
     * Replaces the encoder on logback's console appender with the JSON one.
     *
     * <p>Reaches into the configured appenders rather than adding another: logback.xml's STDOUT
     * appender is what Jetty, Apache HC and the SLF4J-using proxy handlers write through, and
     * adding a second would duplicate every record rather than reformat it.
     */
    static void jsonifyLogbackConsole(LoggerContext loggerContext) {
        ch.qos.logback.classic.Logger root =
                loggerContext.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME);
        for (java.util.Iterator<ch.qos.logback.core.Appender<ch.qos.logback.classic.spi.ILoggingEvent>>
                     it = root.iteratorForAppenders(); it.hasNext(); ) {
            ch.qos.logback.core.Appender<ch.qos.logback.classic.spi.ILoggingEvent> appender = it.next();
            if (appender instanceof ch.qos.logback.core.ConsoleAppender<?> console) {
                JsonLogbackEncoder json = new JsonLogbackEncoder();
                json.setContext(loggerContext);
                json.start();
                @SuppressWarnings("unchecked")
                ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent> typed =
                        (ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent>) console;
                typed.stop();
                typed.setEncoder(json);
                typed.start();
            }
        }
    }

    /** The formatter for {@code --log-format}, shared by the console and the log file. */
    static java.util.logging.Formatter logFormatterFor(String logFormat) {
        return "json".equalsIgnoreCase(logFormat) ? new JsonLogFormatter() : new LogFormatter();
    }

    public void setLogHttp(String logHttp) {
        this.logHttp = logHttp;
        this.logHttpPolicy = com.testingbot.tunnel.proxy.LogHttpPolicy.parse(logHttp);
    }

    /**
     * {@code --log-http} resolved per module.
     *
     * <p>Held rather than reparsed per request: this is consulted on the request path, and the
     * value cannot change once the process is running.
     */
    public com.testingbot.tunnel.proxy.LogHttpPolicy getLogHttpPolicy() {
        return logHttpPolicy;
    }

    public String getRequestIdHeader() {
        return requestIdHeader;
    }

    public void setRequestIdHeader(String requestIdHeader) {
        this.requestIdHeader = requestIdHeader;
    }

    public String[] getHeaderRules() {
        return headerRules;
    }

    public void setHeaderRules(String[] headerRules) {
        this.headerRules = headerRules;
    }

    public String[] getResponseHeaderRules() {
        return responseHeaderRules;
    }

    public void setResponseHeaderRules(String[] responseHeaderRules) {
        this.responseHeaderRules = responseHeaderRules;
    }

    public String getWsProxyMode() {
        return wsProxyMode;
    }

    public void setWsProxyMode(String wsProxyMode) {
        this.wsProxyMode = wsProxyMode == null || wsProxyMode.isBlank() ? "connect" : wsProxyMode;
    }

    public String getLocalhostPolicy() {
        return localhostPolicy;
    }

    public void setLocalhostPolicy(String localhostPolicy) {
        this.localhostPolicy = localhostPolicy;
    }

    public String[] getConnectTo() {
        return connectTo;
    }

    public void setConnectTo(String[] connectTo) {
        this.connectTo = connectTo;
    }

    public void setFastFail(String[] fastFail) {
        this.fastFail = fastFail;
    }

    public String[] getFastFail() {
        return fastFail;
    }

    public Map<String, String> getCustomHeaders() {
        return customHeaders;
    }

    public void addCustomHeader(String key, String value) {
        customHeaders.put(key, value);
    }

    /**
     * @return the seleniumPort
     */
    public int getSeleniumPort() {
        return seleniumPort;
    }

    public String getServerIP() {
        return serverIP;
    }

    /**
     * The name this tunnel logs in to its tunnel server with: the one the API named for this
     * tunnel, or the client key when it named none.
     */
    public String getSshUser() {
        String named = sshUser;
        return named != null ? named : clientKey;
    }

    /**
     * Takes the SSH login for this tunnel from the API response, when it sends one.
     *
     * <p>Tunnel servers used to have a public address each, and the client key was the login on
     * all of them. Behind TestingBot's shared SSH front several tunnels answer on one address,
     * and SSH has nothing like a Host header: the login name is all the front can route on. So
     * the API names one per tunnel ({@code ssh_user}); the password is the client secret as
     * before. No field means the client key, which is every tunnel with an address of its own.
     *
     * <p>Assigned on every response, so a tunnel that is rebuilt as a new one (a new id, maybe
     * a server of its own) never logs in with the previous tunnel's name.
     */
    public void adoptApiSshUser(com.fasterxml.jackson.databind.JsonNode tunnelData) {
        String named = null;
        if (tunnelData != null && tunnelData.hasNonNull("ssh_user")) {
            String value = tunnelData.get("ssh_user").asText();
            if (value.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}")) {
                named = value;
            } else if (!value.isEmpty()) {
                Logger.getLogger(App.class.getName()).log(Level.WARNING,
                        "Ignoring the SSH login the API sent for this tunnel: not a usable name");
            }
        }
        this.sshUser = named;
    }

    public boolean isBypassingSquid() {
        return bypassSquid;
    }

    public boolean isNoBump() {
        return noBump;
    }

    /** Which hosts should not be bumped; see {@link com.testingbot.tunnel.proxy.BumpPolicy}. */
    public com.testingbot.tunnel.proxy.BumpPolicy getBumpPolicy() {
        return bumpPolicy;
    }

    /** For embedding and tests: set the policy without going through the command line. */
    public void setBumpPolicy(com.testingbot.tunnel.proxy.BumpPolicy bumpPolicy) {
        this.bumpPolicy = bumpPolicy == null
                ? com.testingbot.tunnel.proxy.BumpPolicy.parse(false, null) : bumpPolicy;
        this.noBump = this.bumpPolicy.isAllDomains();
    }

    /**
     * @return the debugMode
     */
    public boolean isDebugMode() {
        return debugMode;
    }

    /**
     * @param debugMode the debugMode to set
     */
    public void setDebugMode(boolean debugMode) {
        this.debugMode = debugMode;
    }

    public String getProxyAuth() {
        return proxyAuth;
    }

    /**
     * Sets the proxy authentication credentials.
     *
     * @param proxyAuth credentials in format "username:password"
     * @throws IllegalArgumentException if format is invalid
     */
    public void setProxyAuth(String proxyAuth) {
        if (proxyAuth != null && !proxyAuth.trim().isEmpty()) {
            String trimmed = proxyAuth.trim();
            if (!trimmed.contains(":")) {
                // Not echoed: a value without a colon is most likely the password alone.
                throw new IllegalArgumentException(
                        "Invalid proxy auth format. Expected 'username:password'.");
            }
            String[] splitted = trimmed.split(":", 2);
            if (splitted.length != 2 || splitted[0].isEmpty()) {
                throw new IllegalArgumentException("Invalid proxy auth format. Username cannot be empty");
            }
            this.proxyAuth = trimmed;
            // Scoped to the proxy when it is known. Before this the authenticator answered
            // every request in the JVM with these credentials, whoever was asking.
            com.testingbot.tunnel.proxy.ProxySpec spec =
                    com.testingbot.tunnel.proxy.ProxySpec.parse(this.proxy);
            // Setting it twice on one App -- reconfiguring before boot, or an embedder reusing
            // the object -- would otherwise wrap our own authenticator in another of ours.
            restoreDefaultAuthenticator();
            Authenticator previousDefault = Authenticator.getDefault();
            Authenticator installed = spec == null
                    ? new ProxyAuth(splitted[0], splitted[1], null, -1, previousDefault)
                    : new ProxyAuth(splitted[0], splitted[1], spec.getHost(), spec.getPort(),
                                    previousDefault);
            this.previousDefaultAuthenticator = previousDefault;
            this.installedProxyAuthenticator = installed;
            Authenticator.setDefault(installed);
        } else {
            this.proxyAuth = proxyAuth;
        }
    }

    /**
     * @return the tunnelIdentifier
     */
    public String getTunnelIdentifier() {
        return tunnelIdentifier;
    }

    /**
     * @param tunnelIdentifier the tunnelIdentifier to set
     */
    public void setTunnelIdentifier(String tunnelIdentifier) {
        this.tunnelIdentifier = tunnelIdentifier;
    }

    /**
     * @return the pac
     */
    /** DNS server for the "dns" option, or null to use the platform resolver. */
    public String getDnsServer() {
        return dnsServer;
    }

    public void setDnsServer(String dnsServer) {
        this.dnsServer = dnsServer;
    }

    /** The port --noproxy documents for the user's own proxy when --localproxy names none. */
    static final int NOPROXY_DEFAULT_PORT = 8087;

    /**
     * The local proxy port: --localproxy when given, otherwise a free one.
     *
     * <p>Under --noproxy the tunnel starts no proxy of its own and the reverse forward targets
     * this port, where the help text promises the user's proxy on 8087. Picking a free port
     * there sent every request through the tunnel to a port nothing listened on.
     */
    static void applyLocalProxyPort(App app, CommandLine commandLine) throws ParseException {
        if (commandLine.hasOption("localproxy")) {
            app.setJettyPort(port(commandLine, "localproxy"));
        } else if (commandLine.hasOption("noproxy")) {
            app.setJettyPort(NOPROXY_DEFAULT_PORT);
        } else {
            app.setFreeJettyPort();
        }
    }

    /**
     * A TCP port for {@code option}, validated.
     *
     * <p>These used to be a bare {@code Integer.parseInt}, so a typo produced a raw
     * NumberFormatException stack trace, and a number outside the port range was accepted and
     * failed much later as a bind error that named nothing the user had typed.
     */
    static int port(CommandLine commandLine, String option) throws ParseException {
        String value = commandLine.getOptionValue(option).trim();
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException notANumber) {
            throw new ParseException("Invalid --" + option + " '" + value
                    + "': expected a port number between 1 and 65535.");
        }
        if (parsed < 1 || parsed > 65535) {
            throw new ParseException("Invalid --" + option + " '" + value
                    + "': a port must be between 1 and 65535.");
        }
        return parsed;
    }

    /** A whole number of seconds greater than zero, or null when the option is absent. */
    static Integer positiveSeconds(CommandLine commandLine, String option) throws ParseException {
        if (!commandLine.hasOption(option)) {
            return null;
        }
        String value = commandLine.getOptionValue(option).trim();
        try {
            int seconds = Integer.parseInt(value);
            if (seconds <= 0) {
                throw new NumberFormatException(value);
            }
            return seconds;
        } catch (NumberFormatException invalid) {
            throw new ParseException("Invalid --" + option + " '" + value
                    + "': give a whole number of seconds greater than zero.");
        }
    }

    /**
     * {@code --http-dial-timeout}, or null to keep each path's own default.
     *
     * <p>Null rather than a value: the defaults differ by path on purpose -- the API should give
     * up quickly, a tunnelled connection should not -- and one number for both would be worse
     * than either.
     */
    public int getSshConnections() {
        return sshConnections;
    }

    public void setSshConnections(int sshConnections) {
        this.sshConnections = sshConnections;
    }

    public boolean isNoProxy() {
        return noProxy;
    }

    public Integer getHttpDialTimeoutSeconds() {
        return httpDialTimeoutSeconds;
    }

    public void setHttpDialTimeoutSeconds(Integer seconds) {
        this.httpDialTimeoutSeconds = seconds;
    }

    /** {@code --http-idle-timeout}, or null to keep each path's own default. */
    public Integer getHttpIdleTimeoutSeconds() {
        return httpIdleTimeoutSeconds;
    }

    public void setHttpIdleTimeoutSeconds(Integer seconds) {
        this.httpIdleTimeoutSeconds = seconds;
    }

    /** The hosts this tunnel may reach; unrestricted unless {@code --allow-hosts} was given. */
    public com.testingbot.tunnel.proxy.AllowedHosts getAllowedHosts() {
        return allowedHosts;
    }

    public void setAllowedHosts(com.testingbot.tunnel.proxy.AllowedHosts allowedHosts) {
        this.allowedHosts = allowedHosts == null
                ? com.testingbot.tunnel.proxy.AllowedHosts.unrestricted() : allowedHosts;
    }

    /** Hosts that may receive SPNEGO credentials; empty unless {@code --krb5-hosts} was given. */
    public com.testingbot.tunnel.proxy.NegotiateHosts getNegotiateHosts() {
        return negotiateHosts;
    }

    public void setNegotiateHosts(com.testingbot.tunnel.proxy.NegotiateHosts negotiateHosts) {
        this.negotiateHosts = negotiateHosts == null
                ? com.testingbot.tunnel.proxy.NegotiateHosts.none() : negotiateHosts;
    }

    /** Extra certificate authorities from {@code --cacert-file}, or null when none. */
    public com.testingbot.tunnel.proxy.CaCertificates getCaCertificates() {
        return caCertificates;
    }

    /** For embedding and tests. */
    public void setCaCertificates(com.testingbot.tunnel.proxy.CaCertificates caCertificates) {
        this.caCertificates = caCertificates;
    }

    /**
     * The upstream proxy for reaching TestingBot: the API and the SSH control connection.
     *
     * <p>Falls back to {@code --proxy} so that the common case -- one proxy for everything --
     * needs no extra flag, and so this does not change behaviour for anyone already using it.
     *
     * <p>Splitting the two matters on networks where the proxy that may reach the public
     * internet is not the proxy that reaches internal test targets, which is a normal shape
     * once egress is filtered by destination.
     */
    public String getControlProxy() {
        return controlProxy != null ? controlProxy : proxy;
    }

    public void setControlProxy(String controlProxy) {
        // Checked here as well as on the command line: ProxySpec refuses the value, and an
        // embedder's refused control proxy would otherwise mean reaching TestingBot directly.
        if (com.testingbot.tunnel.proxy.ProxySpec.hasUserInfo(controlProxy)) {
            throw new IllegalArgumentException("The TestingBot proxy must not contain "
                    + "credentials (user:password@); use setControlProxyAuth instead.");
        }
        this.controlProxy = controlProxy;
    }

    /**
     * Credentials for {@link #getControlProxy()}.
     *
     * <p>Deliberately not inherited from {@code --proxy-userpwd} when a separate control proxy
     * is configured: those credentials were issued for a different host, and sending them on
     * would hand one proxy operator the credentials for another.
     */
    public String getControlProxyAuth() {
        return controlProxy != null ? controlProxyAuth : getProxyAuth();
    }

    public void setControlProxyAuth(String controlProxyAuth) {
        this.controlProxyAuth = controlProxyAuth;
    }

    /** True when control traffic and test traffic use different proxies. */
    public boolean hasSeparateControlProxy() {
        return controlProxy != null;
    }

    /** The authenticator for the control proxy, which may differ from the test-traffic one. */
    public com.testingbot.tunnel.proxy.ProxyAuthenticator controlProxyAuthenticator() {
        if (controlProxy == null) {
            return proxyAuthenticator();
        }
        return com.testingbot.tunnel.proxy.ProxyAuthenticator.create(
                com.testingbot.tunnel.proxy.ProxyAuthenticator.Scheme.parse(proxyAuthScheme),
                getControlProxyAuth(), proxySpn,
                krb5KeyTab == null ? null : java.nio.file.Path.of(krb5KeyTab),
                krb5Principal,
                proxyHostOf(controlProxy));
    }

    /** Per-query timeout for the {@code --dns} servers. */
    public java.time.Duration getDnsTimeout() {
        return dnsTimeout;
    }

    public void setDnsTimeout(java.time.Duration dnsTimeout) {
        this.dnsTimeout = dnsTimeout == null
                ? com.testingbot.tunnel.proxy.CustomDnsResolver.DEFAULT_QUERY_TIMEOUT : dnsTimeout;
    }

    /** True when queries should be spread across the {@code --dns} servers. */
    public boolean isDnsRoundRobin() {
        return dnsRoundRobin;
    }

    public void setDnsRoundRobin(boolean dnsRoundRobin) {
        this.dnsRoundRobin = dnsRoundRobin;
    }

    public String getPac() {
        return pac;
    }

    /**
     * @param jettyPort the jettyPort to set
     */
    public void setJettyPort(int jettyPort) {
        Logger.getLogger(App.class.getName()).log(Level.INFO, "Setting up Local Proxy Port {0}", Integer.toString(jettyPort));
        this.jettyPort = jettyPort;
    }

    /**
     * @return the metricsPort
     */
    public int getMetricsPort() {
        return metricsPort;
    }

    /**
     * @return the interface every local listener binds to, never null
     */
    public String getBindAddress() {
        return bindAddress;
    }

    /**
     * Takes the tunnel server's host key fingerprint from the API response, when it sends one.
     *
     * <p>The API call is HTTPS with the platform trust store (plus any {@code --cacert-file}),
     * and it is already authenticated with the account credentials, so a fingerprint arriving
     * on it comes from TestingBot rather than from whoever is on the network path. That makes
     * it a usable channel for the one value the SSH connection cannot otherwise establish.
     *
     * <p>The field is optional and not yet sent, so this is inert until the service publishes
     * it -- at which point every client on this version starts verifying with no flag and no
     * upgrade. A pin already set wins, so a caller that established one out of band -- the
     * only recourse where a TLS-intercepting proxy can rewrite this very response -- is not
     * overridden by the far side.
     */
    void adoptApiHostKeyFingerprint(com.fasterxml.jackson.databind.JsonNode tunnelData) {
        if (tunnelData == null) {
            return;
        }
        if (!sshHostKeyPins.isEmpty() && !sshHostKeyPinsFromApi) {
            // Set by a caller, which outranks the far side of the connection.
            return;
        }
        for (String field : new String[]{"ssh_fingerprint", "ssh_host_key_fingerprint"}) {
            if (!tunnelData.hasNonNull(field)) {
                continue;
            }
            String value = tunnelData.get(field).asText();
            try {
                ssh.HostKeyPins pins = ssh.HostKeyPins.parse(value);
                if (pins.isEmpty()) {
                    // Present but empty. Try the other spelling rather than giving up here.
                    continue;
                }
                this.sshHostKeyPins = pins;
                this.sshHostKeyPinsFromApi = true;
                Logger.getLogger(App.class.getName()).log(Level.INFO,
                    "Tunnel server host key will be verified against the fingerprint "
                        + "supplied by the API: {0}", pins.displayValues());
                return;
            } catch (IllegalArgumentException ex) {
                // Fatal, not warned past. The service sending this field at all means it meant
                // this connection to be verified, so a value that cannot be parsed is either a
                // bug or something on the path having rewritten it -- and continuing would hand
                // the account secret to an unverified server on exactly the occasion where
                // somebody tried to stop that being checked.
                throw new TunnelFailedException("The API supplied a host key fingerprint ("
                    + field + ") that cannot be used: " + ex.getMessage()
                    + ". Refusing to connect unverified.", 1, ex);
            }
        }
    }

    /**
     * @return the host keys the tunnel server may present, never null and possibly empty
     */
    public ssh.HostKeyPins getSshHostKeyPins() {
        return sshHostKeyPins;
    }

    /**
     * @param pins the host keys to accept; null clears them back to "unverified"
     */
    public void setSshHostKeyPins(ssh.HostKeyPins pins) {
        this.sshHostKeyPins = pins == null ? ssh.HostKeyPins.none() : pins;
        this.sshHostKeyPinsFromApi = false;
    }

    /**
     * @return "warn" or "require", never null
     */
    public String getSshHostKeyPolicy() {
        return sshHostKeyPolicy;
    }

    /**
     * @param policy "warn" or "require"; blank restores the default
     */
    public void setSshHostKeyPolicy(String policy) {
        this.sshHostKeyPolicy = policy == null || policy.trim().isEmpty()
                ? HOST_KEY_POLICY_WARN : policy.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** True when the connection must not be made without a fingerprint to verify against. */
    public boolean requiresVerifiedSshHostKey() {
        return HOST_KEY_POLICY_REQUIRE.equals(sshHostKeyPolicy);
    }

    /**
     * @param bindAddress the interface for every local listener; blank restores the default
     */
    public void setBindAddress(String bindAddress) {
        if (bindAddress == null || bindAddress.trim().isEmpty()) {
            this.bindAddress = DEFAULT_BIND_ADDRESS;
            return;
        }
        String value = bindAddress.trim();
        if ("localhost".equalsIgnoreCase(value)) {
            // Normalised rather than passed through: "localhost" resolves to ::1 on some
            // machines, and everything below dials IPv4 loopback.
            value = DEFAULT_BIND_ADDRESS;
        }
        if (!DEFAULT_BIND_ADDRESS.equals(value) && !WILDCARD_BIND_ADDRESS.equals(value)) {
            // Refused, not warned about. Every path this process uses to reach its own
            // listeners is hardcoded to IPv4 loopback -- the reverse SSH forward delivers to
            // 127.0.0.1:<localproxy> (ssh/SSHTunnel REVERSE_FORWARD_HOST), and the forwarding
            // monitor, testForwarding, testProxy and --ready all dial it. Binding anywhere else
            // leaves nothing listening there, so the tunnel comes up and carries no traffic
            // while reporting a broken reverse forward, which points at the hub rather than at
            // this setting. That includes ::1: loopback, but not the loopback they dial.
            throw new IllegalArgumentException(
                "--bind-address must be " + DEFAULT_BIND_ADDRESS + " or "
                    + WILDCARD_BIND_ADDRESS + " (got '" + bindAddress.trim() + "'). This process "
                    + "reaches its own listeners over IPv4 loopback -- the tunnel's reverse "
                    + "forward delivers there -- so a listener bound anywhere else receives "
                    + "nothing. To reach the tunnel from another machine use "
                    + WILDCARD_BIND_ADDRESS + " and restrict the port with a firewall.");
        }
        this.bindAddress = value;
        if (WILDCARD_BIND_ADDRESS.equals(value)) {
            Logger.getLogger(App.class.getName()).log(Level.WARNING,
                "Listeners will bind {0}, so other hosts can reach the Selenium relay and the "
                    + "local proxy. Both are unauthenticated: the relay forwards requests with "
                    + "your TestingBot key and secret attached, and the proxy will connect "
                    + "anywhere this machine can, including its own loopback. Restrict access "
                    + "to this port or bind 127.0.0.1 instead.",
                this.bindAddress);
        }
    }

    /**
     * @param metricsPort the metricsPort to set
     */
    /** Companion to {@link #setJettyPort}; --hubport sets this. */
    public void setHubPort(int hubPort) {
        this.hubPort = hubPort;
    }

    /** Companion to {@link #setJettyPort} and {@link #setMetricsPort}; --se-port sets this. */
    public void setSeleniumPort(int seleniumPort) {
        this.seleniumPort = seleniumPort;
    }

    public void setMetricsPort(int metricsPort) {
        this.metricsPort = metricsPort;
    }

    public String getMetricsAuth() {
        return metricsAuth;
    }

    public void setMetricsAuth(String metricsAuth) {
        this.metricsAuth = metricsAuth;
    }

    /**
     * @return the basicAuth
     */
    public String[] getBasicAuth() {
        return basicAuth;
    }

    /**
     * @param basicAuth the basicAuth to set
     */
    public void setBasicAuth(String[] basicAuth) {
        this.basicAuth = basicAuth;
    }

    public int getSSHPort() {
        if (sshPort == 0) {
            // find available port
            try (ServerSocket serverSocket = _findAvailableSocket()) {
                if (serverSocket == null) {
                    sshPort = 4446;
                    return sshPort;
                }
                sshPort = serverSocket.getLocalPort();
            } catch (IOException e) {
                Logger.getLogger(App.class.getName()).log(Level.WARNING, "Error finding available SSH port: " + e.getMessage());
                sshPort = 4446;
            }
        }
        return sshPort;
    }

    /**
     * @return whether the tunnel is shared among team members
     */
    public boolean isShared() {
        return shared;
    }

    /**
     * @param shared whether the tunnel should be shared among team members
     */
    public void setShared(boolean shared) {
        this.shared = shared;
    }

}
