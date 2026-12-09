package uk.gov.hmcts.cp.bulkresulting.support;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.InetAddress;

/**
 * WireMock on a free port of the loopback address, called at that address.
 *
 * <p>WireMock binds every address by default and names itself {@code localhost}. The operating
 * system lets that bind share a port number with a process listening on the loopback address
 * alone, such as an IDE's built-in web server, and {@code localhost} then reaches that process
 * instead of the stub. Binding the loopback address makes the operating system pick a port that
 * is free there, and calling that address reaches the stub.</p>
 */
public final class LoopbackWireMock {

    /** The address the stubs listen and are called on. */
    public static final String LOOPBACK = InetAddress.getLoopbackAddress().getHostAddress();

    private LoopbackWireMock() {
    }

    /**
     * Options for a WireMock server on a free loopback port.
     *
     * @return the options, open to further settings
     */
    public static WireMockConfiguration loopbackOptions() {
        return options().bindAddress(LOOPBACK).dynamicPort();
    }

    /**
     * The base URL of a started server, at the loopback address.
     *
     * @param server the server
     * @return {@code http://<loopback address>:<port>}
     */
    public static String baseUrl(final WireMockServer server) {
        final String host = LOOPBACK.indexOf(':') >= 0 ? "[" + LOOPBACK + "]" : LOOPBACK;
        return "http://" + host + ":" + server.port();
    }
}
