package uk.gov.hmcts.cp.bulkresulting.cp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallAttempt;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * The write guard (004 plan.md, Write guard; FR-005a, FR-034a) against raw HTTP/1.1 stubs on a
 * loopback port, which record every byte a connection sent: the JDK client asks for the body only
 * once the connection is up, so a send window that passes while the connection is still being made
 * sends no body byte and is not sent; a window still open sends the whole body; a write that stalls
 * after the guard passed is uncertain. Synthetic bodies only.
 */
@DisplayName("Write guard (FR-005a)")
class HearingCommandClientIT {

    private static final String OPERATION = "hearing.update-defendant-attendance-on-hearing-day";
    private static final String TYPE = "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";
    private static final Map<String, String> HEADERS = Map.of("CJSCPPUID", "77777777-7777-4777-8777-777777777777",
            "CPPCLIENTCORRELATIONID", "corr");
    private static final byte[] BODY = "{\"hearingId\":\"a0000000-0000-4000-8000-000000000001\"}"
            .getBytes(StandardCharsets.UTF_8);
    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final CallResult GUARDED = new CallResult.NotSent("failure=send-window");

    private static GuardedCommandClient client(final Duration connect, final Duration read) {
        return new GuardedCommandClient(connect, read, new NoOpCallObserver());
    }

    /** A send window whose answer is not needed for an hour. */
    private static SendWindow window(final long prepared, final Duration length) {
        return new SendWindow(prepared, length, prepared + Duration.ofHours(1).toNanos());
    }

    private static URI uri(final RawServer server) {
        return URI.create(Loopback.baseUrl(server.port()) + "/hearing-command-api/command/api/rest/hearing/hearings");
    }

    @Test
    void a_window_open_when_the_body_is_asked_for_should_send_the_whole_body_with_its_length() throws IOException {
        try (RawServer server = new RawServer(true)) {
            server.acceptAll();

            final CallResult result = client(Duration.ofSeconds(2), Duration.ofSeconds(5)).post(OPERATION, "att",
                    uri(server), TYPE, HEADERS, BODY, window(System.nanoTime(), Duration.ofSeconds(5)));

            assertThat(result).isEqualTo(new CallResult.Accepted());
            final Received received = server.requests().getFirst();
            assertThat(received.bodyBytes()).isEqualTo(BODY.length);
            assertThat(received.head()).contains("content-length: " + BODY.length)
                    .contains("cjscppuid: 77777777-7777-4777-8777-777777777777").contains("content-type: " + TYPE)
                    .startsWith("post /hearing-command-api/command/api/rest/hearing/hearings http/1.1");
        }
    }

    @Test
    void a_window_passed_before_the_send_should_send_no_body_byte_and_be_not_sent() throws IOException {
        try (RawServer server = new RawServer(true)) {
            server.acceptAll();

            final CallResult result = client(Duration.ofSeconds(2), Duration.ofSeconds(5)).post(OPERATION, "att",
                    uri(server), TYPE, HEADERS, BODY, window(System.nanoTime() - Duration.ofSeconds(1).toNanos(),
                            Duration.ofMillis(100)));

            assertThat(result).isEqualTo(GUARDED);
            assertThat(server.requests()).allSatisfy(received -> assertThat(received.bodyBytes()).isZero());
        }
    }

    // The fillers are closed by the test once the call is under way, which is what frees the queue.
    @SuppressWarnings("PMD.CloseResource")
    @Test
    void a_window_that_passes_while_the_connection_is_slow_should_send_no_body_byte_and_be_not_sent()
            throws Exception {
        try (RawServer server = new RawServer(true)) {
            final List<Socket> fillers = server.fillAcceptQueue();
            final Duration length = Duration.ofMillis(300);
            final AtomicLong windowStarted = new AtomicLong();
            final CompletableFuture<CallResult> call = CompletableFuture.supplyAsync(() -> {
                final SendWindow window = window(System.nanoTime(), length);
                windowStarted.set(window.preparedNanos());
                return client(Duration.ofSeconds(8), Duration.ofSeconds(5)).post(OPERATION, "att", uri(server), TYPE,
                        HEADERS, BODY, window);
            });

            await().atMost(PATIENCE).until(() -> windowStarted.get() != 0
                    && System.nanoTime() - windowStarted.get() > length.multipliedBy(2).toNanos());
            assertThat(call).as("still connecting while the accept queue is full").isNotDone();
            for (final Socket filler : fillers) {
                filler.close();
            }
            server.acceptAll();

            assertThat(call.get(PATIENCE.toSeconds(), TimeUnit.SECONDS)).isEqualTo(GUARDED);
            await().atMost(PATIENCE).until(() -> server.connectionsServed() > fillers.size());
            assertThat(server.requests()).allSatisfy(received -> assertThat(received.bodyBytes()).isZero());
        }
    }

    // The fillers are closed by the test once the call has ended.
    @SuppressWarnings("PMD.CloseResource")
    @Test
    void a_connect_timeout_within_the_window_should_send_no_body_byte_and_be_not_sent() throws Exception {
        try (RawServer server = new RawServer(true)) {
            final List<Socket> fillers = server.fillAcceptQueue();
            final CallObserver observer = mock(CallObserver.class);

            final CallResult result = new GuardedCommandClient(Duration.ofMillis(300), Duration.ofSeconds(5), observer)
                    .post(OPERATION, "att", uri(server), TYPE, HEADERS, BODY,
                            window(System.nanoTime(), Duration.ofSeconds(5)));

            for (final Socket filler : fillers) {
                filler.close();
            }
            server.acceptAll();
            assertThat(result).as("FR-034: a connect timeout is shown not sent").isEqualTo(
                    new CallResult.NotSent("failure=timeout"));
            await().atMost(PATIENCE).until(() -> server.connectionsServed() >= fillers.size());
            assertThat(server.requests()).allSatisfy(received -> assertThat(received.bodyBytes()).isZero());
            final ArgumentCaptor<CallAttempt> attempt = ArgumentCaptor.forClass(CallAttempt.class);
            verify(observer).attemptEnded(attempt.capture());
            assertThat(attempt.getValue().outcome()).isEqualTo(CallAttempt.Outcome.NO_ANSWER);
            assertThat(attempt.getValue().failureKind()).isEqualTo("timeout");
            assertThat(attempt.getValue().httpStatus()).isNull();
        }
    }

    @Test
    void a_write_that_stalls_after_the_guard_passed_should_be_uncertain() throws IOException {
        try (RawServer server = new RawServer(false)) {
            server.acceptAll();
            final byte[] large = new byte[64 * 1024 * 1024];

            final CallResult result = client(Duration.ofSeconds(2), Duration.ofSeconds(1)).post(OPERATION, "att",
                    uri(server), TYPE, HEADERS, large, window(System.nanoTime(), Duration.ofSeconds(5)));

            assertThat(result).isEqualTo(new CallResult.Uncertain("failure=timeout"));
        }
    }

    /** What one connection sent: its request head, lower-cased, and the body bytes that arrived. */
    private record Received(String head, int bodyBytes) {
    }

    /**
     * A raw HTTP/1.1 server on a loopback port with an accept queue of one. Reading, it records each
     * connection's head and body and answers 202 once a body has arrived whole; not reading, it
     * accepts and holds each connection, so a large write stalls.
     */
    private static final class RawServer implements AutoCloseable {

        private final ServerSocket socket;
        private final boolean reading;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final List<Received> received = new CopyOnWriteArrayList<>();
        private final List<Socket> held = new CopyOnWriteArrayList<>();
        private final AtomicInteger served = new AtomicInteger();

        private RawServer(final boolean reading) throws IOException {
            this.socket = new ServerSocket(0, 1, InetAddress.getByName(Loopback.ADDRESS));
            this.reading = reading;
        }

        private int port() {
            return socket.getLocalPort();
        }

        private List<Received> requests() {
            return received.stream().filter(request -> !request.head().isEmpty()).toList();
        }

        private int connectionsServed() {
            return served.get();
        }

        /**
         * Connects until a connect times out: the accept queue is then full and a new connect waits.
         * The caller closes the connections returned.
         */
        @SuppressWarnings({"PMD.CloseResource", "PMD.AvoidInstantiatingObjectsInLoops"})
        private List<Socket> fillAcceptQueue() throws IOException {
            final List<Socket> fillers = new ArrayList<>();
            boolean full = false;
            while (!full && fillers.size() < 4096) {
                final Socket filler = new Socket();
                try {
                    filler.connect(new InetSocketAddress(Loopback.ADDRESS, port()), 200);
                    fillers.add(filler);
                } catch (final SocketTimeoutException timedOut) {
                    filler.close();
                    full = true;
                }
            }
            assertThat(full).as("the accept queue filled").isTrue();
            return fillers;
        }

        private void acceptAll() {
            executor.submit(() -> {
                while (!socket.isClosed()) {
                    final Socket connection = socket.accept();
                    executor.submit(() -> serve(connection));
                }
                return null;
            });
        }

        // The streams are the connection's, closed with it; a held connection is closed by close().
        @SuppressWarnings("PMD.CloseResource")
        private Void serve(final Socket connection) throws IOException {
            if (reading) {
                try (connection) {
                    connection.setSoTimeout(5000);
                    final InputStream in = connection.getInputStream();
                    final String head = readHead(in);
                    final int length = contentLength(head);
                    final int body = readBody(in, length);
                    received.add(new Received(head, body));
                    if (!head.isEmpty() && body == length) {
                        final OutputStream out = connection.getOutputStream();
                        out.write("HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                } finally {
                    served.incrementAndGet();
                }
            } else {
                held.add(connection);
                served.incrementAndGet();
            }
            return null;
        }

        private static String readHead(final InputStream in) throws IOException {
            final ByteArrayOutputStream head = new ByteArrayOutputStream();
            int next = 0;
            boolean ended = false;
            while (!ended && next >= 0) {
                next = readByte(in);
                if (next >= 0) {
                    head.write(next);
                    ended = head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n");
                }
            }
            return head.toString(StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
        }

        private static int readByte(final InputStream in) throws IOException {
            int next;
            try {
                next = in.read();
            } catch (final SocketTimeoutException | SocketException closed) {
                next = -1;
            }
            return next;
        }

        private static int contentLength(final String head) {
            return head.lines().filter(line -> line.startsWith("content-length:"))
                    .map(line -> Integer.parseInt(line.substring("content-length:".length()).trim()))
                    .findFirst().orElse(0);
        }

        private static int readBody(final InputStream in, final int length) throws IOException {
            int read = 0;
            while (read < length && readByte(in) >= 0) {
                read++;
            }
            return read;
        }

        // Each held connection is closed here, by the loop.
        @SuppressWarnings("PMD.CloseResource")
        @Override
        public void close() throws IOException {
            socket.close();
            for (final Socket connection : held) {
                connection.close();
            }
            executor.shutdownNow();
        }
    }
}
