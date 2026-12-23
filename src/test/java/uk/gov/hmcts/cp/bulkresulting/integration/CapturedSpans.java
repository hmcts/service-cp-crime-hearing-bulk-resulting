package uk.gov.hmcts.cp.bulkresulting.integration;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Every span the process ends, as text: its name, attributes, events with their attributes, links'
 * attributes and status description. Bound as a {@link SpanProcessor} beside the exporting one, so it
 * sees each sampled span as it ends, on the thread that ends it. Import {@link Configuration} to bind it.
 */
public final class CapturedSpans implements SpanProcessor {

    private final List<String> ended = new ArrayList<>();

    @Override
    public void onStart(final Context parentContext, final ReadWriteSpan span) {
        // Only ended spans are captured: their attributes are final then.
    }

    @Override
    public boolean isStartRequired() {
        return false;
    }

    @Override
    public void onEnd(final ReadableSpan span) {
        final String text = text(span.toSpanData());
        synchronized (ended) {
            ended.add(text);
        }
    }

    @Override
    public boolean isEndRequired() {
        return true;
    }

    /**
     * The spans ended so far, as text.
     *
     * @return one line per span
     */
    public List<String> lines() {
        synchronized (ended) {
            return List.copyOf(ended);
        }
    }

    /** Forgets the spans ended so far. */
    public void clear() {
        synchronized (ended) {
            ended.clear();
        }
    }

    private static String text(final SpanData span) {
        final StringBuilder line = new StringBuilder(span.getName()).append(' ').append(span.getAttributes().asMap())
                .append(' ').append(span.getStatus().getDescription());
        for (final EventData event : span.getEvents()) {
            line.append(' ').append(event.getName()).append(' ').append(event.getAttributes().asMap());
        }
        for (final LinkData link : span.getLinks()) {
            line.append(' ').append(link.getAttributes().asMap());
        }
        return line.toString();
    }

    /** Binds the span capture in the test context. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Configuration {

        /**
         * The span capture, collected by the tracer provider with the other span processors.
         *
         * @return the capture
         */
        @Bean
        public CapturedSpans capturedSpans() {
            return new CapturedSpans();
        }
    }
}
