package uk.gov.hmcts.cp.bulkresulting.cp;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Flow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CallResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.SendWindow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;

/**
 * The transport of hearing's commands (004 plan.md, Write guard; FR-005a, FR-034, FR-034a): the JDK
 * HTTP client over HTTP/1.1, no redirect, no retry, the connect timeout on the client and, as the
 * request's timeout, the read timeout or the time left before the answer is needed, whichever is
 * shorter (plan.md, Processing deadline). The body, serialised before the call, is sent with its exact
 * {@code Content-Length} through a guarded body publisher: when the client first asks for the body,
 * which it does only once the connection is up ({@code HearingCommandClientIT}), the publisher checks
 * the send window on the monotonic clock; past it, it fails with the guard's own exception before any
 * body byte, the exchange is aborted, and the result is not sent ({@code failure=send-window}). A
 * request that passed the guard may still reach hearing late (FR-037).
 */
public class GuardedCommandClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardedCommandClient.class);
    private static final int HTTP_OK = 200;
    private static final int HTTP_MULTIPLE_CHOICES = 300;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_REQUEST_TIMEOUT = 408;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_INTERNAL_SERVER_ERROR = 500;

    private final HttpClient httpClient;
    private final Duration readTimeout;
    private final CallObserver observer;

    /**
     * Creates the transport.
     *
     * @param connectTimeout the connect timeout
     * @param readTimeout    the read timeout, the request's longest timeout
     * @param observer       the call hook, told of each attempt
     */
    public GuardedCommandClient(final Duration connectTimeout, final Duration readTimeout,
                                final CallObserver observer) {
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build();
        this.readTimeout = readTimeout;
        this.observer = observer;
    }

    /**
     * Posts one command and classifies its result (FR-034).
     *
     * @param operation   the CP action name, for the call hook
     * @param step        the command's step, for the call hook
     * @param uri         the command's URI
     * @param contentType the command's media type
     * @param headers     the other headers ({@code CJSCPPUID}, {@code CPPCLIENTCORRELATIONID})
     * @param body        the serialised body
     * @param window      the send window
     * @return the call's result
     */
    public CallResult post(final String operation, final String step, final URI uri, final String contentType,
                           final Map<String, String> headers, final byte[] body, final SendWindow window) {
        final HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(window.requestTimeout(readTimeout, System.nanoTime()))
                .header("Content-Type", contentType)
                .POST(new GuardedBody(body, window, this::afterGuard));
        headers.forEach(request::header);
        final long started = System.nanoTime();
        Integer status = null;
        CallResult result;
        try {
            status = httpClient.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            result = classify(status);
        } catch (final IOException transportFailure) {
            result = transport(transportFailure);
        } catch (final InterruptedException interrupted) {
            // The request may already be on the wire: uncertain, under the bounded "any other failure" kind.
            Thread.currentThread().interrupt();
            result = new CallResult.Uncertain("failure=reset");
        }
        final Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        if (!(result instanceof CallResult.Accepted)) {
            LOGGER.warn("Dependency {} command failed: {} after {} ms", HearingCommandClient.DEPENDENCY,
                    describe(result), elapsed.toMillis());
        }
        observer.attemptEnded(CallAttempts.attempt(HearingCommandClient.DEPENDENCY, operation, step, status, false,
                detail(result), elapsed));
        return result;
    }

    /**
     * A test-only pause point between the write guard and the first body byte (004 User Story 5
     * scenario 8): does nothing here, and nothing in the service overrides it. A fault suite's subclass
     * overrides it to hold a request that has passed the guard, as an instance that froze while sending
     * would, so it reaches hearing late. It is given nothing: no identifier, header or body.
     */
    protected void afterGuard() {
        // No pause in the service: only a fault suite's subclass holds the request here.
    }

    private static CallResult classify(final int status) {
        final CallResult result;
        if (status >= HTTP_OK && status < HTTP_MULTIPLE_CHOICES) {
            result = new CallResult.Accepted();
        } else if (status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            result = new CallResult.Refused(status);
        } else if (status == HTTP_REQUEST_TIMEOUT || status == HTTP_TOO_MANY_REQUESTS
                || status >= HTTP_INTERNAL_SERVER_ERROR) {
            result = new CallResult.Uncertain("status=" + status);
        } else {
            result = new CallResult.Rejected(status);
        }
        return result;
    }

    /**
     * Only a refused connection or a connect timeout is shown not sent; any other failure may have
     * been.
     */
    private static CallResult transport(final IOException failure) {
        final CallResult result;
        if (guarded(failure)) {
            result = new CallResult.NotSent("failure=send-window");
        } else if (failure instanceof HttpConnectTimeoutException) {
            result = new CallResult.NotSent("failure=timeout");
        } else if (failure instanceof ConnectException) {
            result = new CallResult.NotSent("failure=connection-refused");
        } else if (failure instanceof HttpTimeoutException) {
            result = new CallResult.Uncertain("failure=timeout");
        } else {
            result = new CallResult.Uncertain("failure=reset");
        }
        return result;
    }

    private static String detail(final CallResult result) {
        final String detail;
        if (result instanceof CallResult.NotSent notSent) {
            detail = notSent.detail();
        } else if (result instanceof CallResult.Uncertain uncertain) {
            detail = uncertain.detail();
        } else {
            detail = null;
        }
        return detail;
    }

    /** The guard's own exception, wherever the client put it in the cause chain. */
    private static boolean guarded(final Throwable failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof SendWindowPassedException)) {
            cause = cause.getCause();
        }
        return cause != null;
    }

    private static String describe(final CallResult result) {
        final String described;
        if (result instanceof CallResult.Uncertain uncertain) {
            described = "uncertain " + uncertain.detail();
        } else if (result instanceof CallResult.NotSent notSent) {
            described = "not sent " + notSent.detail();
        } else if (result instanceof CallResult.Refused refused) {
            described = "refused status=" + refused.status();
        } else if (result instanceof CallResult.Rejected rejected) {
            described = "rejected status=" + rejected.status();
        } else {
            described = "accepted";
        }
        return described;
    }

    /**
     * The guarded body: the window is checked when the client first asks for the body; past it, the
     * subscriber gets the guard's exception and no byte; within it, the test-only pause point runs
     * (a no-op in the service), then the bytes are published.
     */
    private static final class GuardedBody implements HttpRequest.BodyPublisher {

        private final byte[] body;
        private final SendWindow window;
        private final Runnable afterGuard;

        private GuardedBody(final byte[] body, final SendWindow window, final Runnable afterGuard) {
            this.body = body;
            this.window = window;
            this.afterGuard = afterGuard;
        }

        @Override
        public long contentLength() {
            return body.length;
        }

        @Override
        public void subscribe(final Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (window.passed(System.nanoTime())) {
                subscriber.onSubscribe(new NoBytes());
                subscriber.onError(new SendWindowPassedException());
            } else {
                afterGuard.run();
                HttpRequest.BodyPublishers.ofByteArray(body).subscribe(subscriber);
            }
        }
    }

    /** A subscription that never publishes: the guard has failed it. */
    private static final class NoBytes implements Flow.Subscription {

        @Override
        public void request(final long count) {
            // Nothing is published: the guard has already signalled its error.
        }

        @Override
        public void cancel() {
            // Nothing to cancel.
        }
    }

    /** The guard's own exception: the send window passed before any body byte was sent (FR-034a). */
    /* default */ static final class SendWindowPassedException extends IOException {

        private static final long serialVersionUID = 1L;

        /* default */ SendWindowPassedException() {
            super("The send window passed before the body was asked for");
        }
    }
}
