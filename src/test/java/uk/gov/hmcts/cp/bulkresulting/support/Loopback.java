package uk.gov.hmcts.cp.bulkresulting.support;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.InetAddress;

/**
 * Test servers on a free port of the loopback address, called at that address: the WireMock
 * stubs and the service under test.
 *
 * <p>A server bound to every address and called as {@code localhost} can share its port number
 * with a process listening on the loopback address alone, such as an IDE's built-in web server,
 * because the operating system allows both binds; {@code localhost} then reaches that process
 * instead of the server under test. Binding the loopback address makes the operating system pick
 * a port that is free there, and calling that address reaches the server.</p>
 */
public final class Loopback {

    /** The address the test servers listen and are called on. */
    public static final String ADDRESS = InetAddress.getLoopbackAddress().getHostAddress();

    /** The Spring Boot property that binds the service under test to {@link #ADDRESS}. */
    public static final String SERVER_ADDRESS_PROPERTY = "server.address";

    private static final String HOST = ADDRESS.indexOf(':') >= 0 ? "[" + ADDRESS + "]" : ADDRESS;

    private Loopback() {
    }

    /**
     * Options for a WireMock server on a free loopback port.
     *
     * @return the options, open to further settings
     */
    public static WireMockConfiguration wireMockOptions() {
        return options().bindAddress(ADDRESS).dynamicPort();
    }

    /**
     * The base URL of a started WireMock server.
     *
     * @param server the server
     * @return {@code http://<loopback address>:<port>}
     */
    public static String baseUrl(final WireMockServer server) {
        return baseUrl(server.port());
    }

    /**
     * The base URL of a server on a loopback port.
     *
     * @param port the port
     * @return {@code http://<loopback address>:<port>}
     */
    public static String baseUrl(final int port) {
        return "http://" + HOST + ":" + port;
    }
}
