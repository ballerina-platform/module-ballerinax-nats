/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com) All Rights Reserved.
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.nats.observability;

import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.stdlib.nats.Constants;
import io.nats.client.Connection;
import io.nats.client.Message;
import io.nats.client.impl.Headers;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.connection;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.contextOf;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.environment;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.finished;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.message;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.observer;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.startSpan;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.tag;

/**
 * Tests the spans of the connector with the spans of the OpenTelemetry SDK: their tags, parents and links.
 */
public class NatsTracingUtilTest {

    private static final Runnable NOTHING = () -> { };
    private static final String TRACEPARENT = "traceparent";
    private static final String TRACE = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Connection CONNECTION = connection(true, 1_048_576);

    @BeforeMethod
    public void reset() {
        ObservabilityTestSupport.reset();
    }

    private static Headers publish(String spanName) {
        BSpan span = startSpan(spanName);
        Headers headers = NatsTracingUtil.injectTraceContext(environment(contextOf(span, null)), observer("client"),
                CONNECTION, "orders.created", 5);
        span.finishSpan();
        return headers;
    }

    @Test
    public void testPublishSendsTheTraceContextOfItsSpan() {
        Headers headers = publish("publish");
        SpanData span = finished("publish");
        Assert.assertTrue(headers.getFirst(TRACEPARENT).startsWith("00-" + span.getTraceId() + "-" + span.getSpanId()),
                headers.getFirst(TRACEPARENT));
        Assert.assertEquals(tag(span, "module"), "nats");
        Assert.assertEquals(tag(span, "destination.name"), "orders.created");
        Assert.assertEquals(tag(span, "destination.template"), "orders.created");
        Assert.assertEquals(tag(span, "destination.kind"), "subject");
        Assert.assertEquals(tag(span, "event.size"), "5");
        Assert.assertEquals(tag(span, "server.address"), "localhost");

        // Without a span there is nothing to send, and no context is made up
        Assert.assertNull(NatsTracingUtil.injectTraceContext(environment(null), observer("client"), CONNECTION,
                "orders", 5));
        NatsTracingUtil.tagPublished(environment(null), null);
    }

    @Test
    public void testHeadersAreLeftOutWhenTheServerWouldNotTakeThem() {
        Map<String, String> context = Map.of(TRACEPARENT, TRACE);
        String sent = "NATS/1.0\r\n" + TRACEPARENT + ":" + TRACE + "\r\n\r\n";
        int headerBytes = sent.length();
        Assert.assertEquals(new Headers().put(TRACEPARENT, TRACE).getSerialized(),
                sent.getBytes(StandardCharsets.UTF_8));
        Assert.assertNotNull(NatsTracingUtil.traceHeaders(context, true, 1000, 1000 - headerBytes));
        Assert.assertNull(NatsTracingUtil.traceHeaders(context, true, 1000, 1000 - headerBytes + 1));
        Assert.assertNotNull(NatsTracingUtil.traceHeaders(context, true, -1, Integer.MAX_VALUE));
        Assert.assertNull(NatsTracingUtil.traceHeaders(context, false, 1000, 1));
        Assert.assertNull(NatsTracingUtil.traceHeaders(Map.of("baggage", "a=b"), true, 1000, 1));
        Assert.assertNull(NatsTracingUtil.traceHeaders(null, CONNECTION, 1));
        Assert.assertNull(NatsTracingUtil.traceHeaders(startSpan("a"), null, 1), "a failure was not contained");
        Assert.assertNull(NatsTracingUtil.traceHeaders(startSpan("b"), connection(false, 1000), 1));
    }

    @Test
    public void testTraceHeadersOfAMessage() {
        Assert.assertTrue(NatsTracingUtil.traceHeadersOf(null).isEmpty());
        Headers headers = new Headers().put("tracestate", "vendor=1");
        Assert.assertTrue(NatsTracingUtil.traceHeadersOf(headers).isEmpty(), "trace context without a traceparent");
        headers.put(TRACEPARENT, TRACE).put("content-type", "text/plain");
        Assert.assertEquals(NatsTracingUtil.traceHeadersOf(headers),
                Map.of(TRACEPARENT, TRACE, "tracestate", "vendor=1"));
    }

    @Test
    public void testHandlerContinuesTheTraceOfThePublisher() {
        NatsEventObserver observer = observer("listener");
        Headers headers = publish("publish").put("Nats-Msg-Id", "id-1");
        Message message = message("orders.created", 42, 3, headers, NOTHING);
        NatsDelivery delivery = observer.delivered(message, "orders.*", "workers", "onMessage");
        ObserverContext context = NatsTracingUtil.handlerContext(observer, "nats://user:secret@localhost:4222",
                message, "orders.*", "workers", "onMessage", delivery);
        @SuppressWarnings("unchecked")
        Map<String, String> parent =
                (Map<String, String>) context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES);

        // What the runtime does with the context
        BSpan handler = BSpan.start(parent, "service", "handler", false);
        context.setSpan(handler);
        handler.finishSpan();
        SpanData span = finished("handler");
        Assert.assertEquals(span.getTraceId(), finished("publish").getTraceId());
        Assert.assertEquals(span.getParentSpanId(), finished("publish").getSpanId());
        Assert.assertEquals(tag(span, "handler.name"), "onMessage");
        Assert.assertEquals(tag(span, "consumer.group"), "workers");
        Assert.assertEquals(tag(span, "destination.name"), "orders.created");
        Assert.assertEquals(tag(span, "destination.template"), "orders.*");
        Assert.assertEquals(tag(span, "event.id"), "id-1");
        Assert.assertEquals(tag(span, "event.position"), "42");
        Assert.assertEquals(tag(span, "event.redelivery_count"), "2");
        Assert.assertEquals(tag(span, "event.created"), "1700000000123");
        Assert.assertEquals(tag(span, "event.size"), "5");

        // The tags of the context are tags of the runtime's metrics too, so they are not those of one message
        Assert.assertEquals(context.getTag("url").getValue(), "nats://localhost:4222");
        Assert.assertEquals(context.getTag("destination.template").getValue(), "orders.*");
        Assert.assertNull(context.getTag("event.position"));
        Assert.assertNull(context.getTag("event.id"));
    }

    @Test
    public void testHandlerOfAMessageWithoutATrace() {
        Message message = message("orders", 0, 1, null, NOTHING);
        ObserverContext context = NatsTracingUtil.handlerContext(observer("listener"), null, message, "orders", null,
                "onMessage", null);
        Assert.assertNull(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
        context.setSpan(null);
        BSpan span = startSpan("core");
        context.setSpan(span);
        span.finishSpan();
        Assert.assertNull(tag(finished("core"), "event.position"), "a core message has no position");
        Assert.assertEquals(tag(finished("core"), "consumer.group"), "none");

        Assert.assertNull(NatsTracingUtil.handlerContext(NatsEventObserver.of(null), null, message, "orders", null,
                "onMessage", null));
        Assert.assertNull(NatsTracingUtil.handlerContext(observer("listener"), null, null, "orders", null,
                "onMessage", null), "a failure was not contained");
    }

    @Test
    public void testConsumeLinksToThePublisherAndTheAckToTheConsume() {
        NatsEventObserver observer = observer("client");
        Message message = message("orders.created", 7, 1, publish("publish"), NOTHING);
        NatsDelivery delivery = observer.delivered(message, "orders.created", null, "none");
        BSpan consume = startSpan("consume");
        NatsTracingUtil.traceConsume(environment(contextOf(consume, null)), observer, message, "orders.created",
                delivery);
        consume.finishSpan();
        SpanData consumed = finished("consume");
        Assert.assertEquals(consumed.getLinks().size(), 1);
        Assert.assertEquals(consumed.getLinks().get(0).getSpanContext().getSpanId(),
                finished("publish").getSpanId());
        Assert.assertEquals(tag(consumed, "event.position"), "7");

        BSpan caller = startSpan("caller");
        BSpan ack = startSpan("ack");
        NatsTracingUtil.traceSettlement(environment(contextOf(ack, contextOf(caller, null))), observer, delivery,
                "accepted", false);
        ack.finishSpan();
        SpanData acked = finished("ack");
        Assert.assertEquals(acked.getLinks().size(), 1);
        Assert.assertEquals(acked.getLinks().get(0).getSpanContext().getSpanId(), consumed.getSpanId());
        Assert.assertEquals(tag(acked, "event.stage"), "settled");
        Assert.assertEquals(tag(acked, "event.outcome"), "accepted");
        Assert.assertNull(tag(acked, "event.outcome_reason"));
        Assert.assertEquals(tag(acked, "event.position"), "7");

        // Nothing to trace, or nowhere to
        NatsTracingUtil.traceConsume(environment(null), observer, message, "orders.created", delivery);
        NatsTracingUtil.traceSettlement(environment(null), observer, delivery, "accepted", false);
        NatsTracingUtil.traceSettlement(null, observer, null, "accepted", false);
    }

    @Test
    public void testAckInTheHandlerHasNoLinkToIt() {
        NatsEventObserver observer = observer("listener");
        Message message = message("orders", 1, 1, null, NOTHING);
        NatsDelivery delivery = observer.delivered(message, "orders", null, "onMessage");
        ObserverContext handler = NatsTracingUtil.handlerContext(observer, null, message, "orders", null,
                "onMessage", delivery);
        handler.setSpan(startSpan("handler"));

        BSpan ack = startSpan("ack");
        NatsTracingUtil.traceSettlement(environment(contextOf(ack, handler)), observer, delivery, "accepted", true);
        ack.finishSpan();
        Assert.assertTrue(finished("ack").getLinks().isEmpty(), "the handler is already the parent");
        Assert.assertEquals(tag(finished("ack"), "event.outcome"), "released");
        Assert.assertEquals(tag(finished("ack"), "event.outcome_reason"), "ack_failed");

        // Asking for more time settles nothing
        BSpan inProgress = startSpan("inProgress");
        NatsTracingUtil.traceSettlement(environment(contextOf(inProgress, null)), observer, delivery, null, false);
        inProgress.finishSpan();
        Assert.assertNull(tag(finished("inProgress"), "event.stage"));
        Assert.assertEquals(finished("inProgress").getLinks().size(), 1);
    }

    @Test
    public void testReplyIsAChildOfTheHandler() {
        BSpan handlerSpan = startSpan("handler");
        ObserverContext handler = contextOf(handlerSpan, null);
        BSpan reply = NatsTracingUtil.startReplySpan(handler, observer("listener"), "_INBOX.abc", 3);
        Headers headers = NatsTracingUtil.traceHeaders(reply, CONNECTION, 3);
        NatsTracingUtil.finishSpan(reply, false);
        handlerSpan.finishSpan();
        SpanData span = finished("ballerinax/nats/Listener:reply");
        Assert.assertEquals(span.getParentSpanId(), finished("handler").getSpanId());
        Assert.assertEquals(tag(span, "destination.name"), "_INBOX.abc");
        Assert.assertEquals(tag(span, "destination.template"), "_INBOX.*");
        Assert.assertEquals(span.getStatus().getStatusCode(), StatusCode.UNSET);

        // The request that gets the reply links to it
        BSpan request = startSpan("request");
        NatsTracingUtil.traceReply(environment(contextOf(request, null)), message("_INBOX.abc", 0, 1, headers,
                NOTHING));
        request.finishSpan();
        Assert.assertEquals(finished("request").getLinks().get(0).getSpanContext().getSpanId(), span.getSpanId());

        Assert.assertNull(NatsTracingUtil.startReplySpan(null, observer("listener"), "reply", 3));
        // The requester chooses the subject of the reply, so only the name of the span has it
        NatsTracingUtil.finishSpan(NatsTracingUtil.startReplySpan(contextOf(startSpan("other"), null),
                observer("listener"), "chosen.by.the.requester", 3), false);
        Assert.assertTrue(ObservabilityTestSupport.finishedAll("ballerinax/nats/Listener:reply").stream()
                .anyMatch(other -> "reply".equals(tag(other, "destination.template"))
                        && "chosen.by.the.requester".equals(tag(other, "destination.name"))));
        NatsTracingUtil.traceReply(environment(null), null);
        NatsTracingUtil.finishSpan(null, true);
    }

    @Test
    public void testFailedSpan() {
        NatsTracingUtil.finishSpan(startSpan("failed"), true);
        Assert.assertEquals(finished("failed").getStatus().getStatusCode(), StatusCode.ERROR);
        Assert.assertEquals(tag(finished("failed"), "error"), "true");
    }

    @Test
    public void testClientCallHasTheServerWithoutCredentials() {
        BObject client = ObservabilityTestSupport.object();
        client.addNativeData(Constants.NATS_CONNECTION, CONNECTION);
        ObserverContext context = new ObserverContext();
        NatsTracingUtil.traceResourceInvocation(environment(context), client, "orders");
        Assert.assertEquals(context.getTag("url").getValue(), "nats://localhost:4222");
        Assert.assertEquals(context.getTag("subject").getValue(), "orders");

        // A call that is not observed gets no context: one without a span breaks the next observed call
        NatsTracingUtil.traceResourceInvocation(environment(null), client, "orders");
        Assert.assertEquals(ObservabilityTestSupport.strandWrites(), List.of());
    }

    @Test
    public void testSpanLink() {
        NatsSpanLink link = new NatsSpanLink(Map.of(TRACEPARENT, TRACE), Map.of());
        Assert.assertEquals(link.spanId(), "0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331");
        Assert.assertTrue(link.pointsTo(Map.of(TRACEPARENT, TRACE)));
        Assert.assertFalse(link.pointsTo(Map.of()));
        Assert.assertNull(new NatsSpanLink(Map.of(TRACEPARENT, "malformed"), Map.of()).spanId());
        Assert.assertFalse(new NatsSpanLink(Map.of(), Map.of()).pointsTo(Map.of()));

        BSpan span = startSpan("no-link");
        new NatsSpanLink(Map.of(), Map.of()).addTo(span);
        span.finishSpan();
        Assert.assertTrue(finished("no-link").getLinks().isEmpty());
    }

    @Test
    public void testLinksAreSkippedOnARuntimeWithoutThem() {
        NatsSpanLink link = new NatsSpanLink(Map.of(TRACEPARENT, TRACE), Map.of());
        AtomicBoolean supported = new AtomicBoolean(true);
        int[] calls = {0};
        for (int i = 0; i < 2; i++) {
            link.addTo(target -> {
                calls[0]++;
                throw new NoSuchMethodError("addLink");
            }, supported);
        }
        Assert.assertFalse(supported.get());
        Assert.assertEquals(calls[0], 1, "an unsupported call was tried again");
    }
}
