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

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.jetstream.message.MessageUtils;
import io.nats.client.Connection;
import io.nats.client.Message;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.metric;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.observer;

/**
 * Tests that messaging goes on when the metrics or the tracer fail.
 */
public class ObservabilityFailureTest {

    private static final Runnable NOTHING = () -> { };
    private static final Environment BROKEN_ENVIRONMENT = ObservabilityTestSupport.brokenEnvironment();

    @BeforeMethod
    public void reset() {
        ObservabilityTestSupport.reset();
    }

    @AfterMethod(alwaysRun = true)
    public void repair() {
        ObservabilityTestSupport.failMetrics(false);
    }

    @Test
    public void testFailingMetricsDoNotStopASettlement() {
        ObservabilityTestSupport.failMetrics(true);
        int[] acks = {0};
        Message message = ObservabilityTestSupport.message("orders", 1, 1, null, () -> acks[0]++);
        NatsEventObserver observer = observer("listener");
        BObject caller = ObservabilityTestSupport.object();
        caller.addNativeData(Constants.JET_STREAM_MESSAGE, message);
        caller.addNativeData(NatsEventObserver.NATIVE_DATA_KEY, observer);
        caller.addNativeData(NatsDelivery.NATIVE_DATA_KEY, observer.delivered(message, "orders", null, "onMessage"));
        Assert.assertEquals(observer.inflight(), 1);

        // Neither the metrics nor the span of the call work
        MessageUtils.ack(BROKEN_ENVIRONMENT, caller);
        Assert.assertEquals(acks[0], 1);
        // The connector still knows what is settled, and does not settle it again when it closes
        Assert.assertEquals(observer.inflight(), 0);
        ObservabilityTestSupport.failMetrics(false);
        observer.closed();
        Assert.assertEquals(metric("event_total", "event.stage", "settled"), 0.0);
    }

    @Test
    public void testFailingMetricsStayInside() {
        ObservabilityTestSupport.failMetrics(true);
        BObject object = ObservabilityTestSupport.object();
        NatsEventObserver observer = NatsEventObserver.attach(object, "client",
                StringUtils.fromString("nats://localhost:4222"), null);
        Assert.assertTrue(observer.isEnabled());
        observer.received("orders", null, 5);
        observer.published("orders", true, 5);
        observer.skipped("orders", null, NatsMetricsUtil.REASON_NO_HANDLER_MATCHED);
        observer.bound("orders", "onMessage", System.nanoTime(), null);

        NatsMetricsReporter reporter = new NatsMetricsReporter(ObservabilityTestSupport.connection(true, 100));
        reporter.reportNewClient();
        reporter.reportClientClose();
        reporter.reportPublish("orders", 5);
        Assert.assertTrue(ObservabilityTestSupport.tagKeys().isEmpty());

        ObservabilityTestSupport.failMetrics(false);
        observer.received("orders", null, 5);
        Assert.assertEquals(metric("event_total", "event.stage", "received"), 1.0, "it does not recover");
    }

    @Test
    public void testAServerListThatCannotBeReadIsLeftToTheNatsClient() {
        BObject object = ObservabilityTestSupport.object();
        NatsEventObserver observer = NatsEventObserver.attach(object, "client", StringUtils.fromString(","), null);
        Assert.assertFalse(observer.isEnabled());
        Assert.assertSame(NatsEventObserver.of(object), observer);
    }

    @Test
    public void testAMessageWithoutMetadataIsReceivedButNotTracked() {
        NatsEventObserver observer = observer("client");
        Message message = (Message) Proxy.newProxyInstance(Message.class.getClassLoader(),
                new Class<?>[]{Message.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getData")) {
                        return new byte[5];
                    }
                    throw new IllegalStateException("not a JetStream message");
                });
        NatsDelivery delivery = observer.delivered(message, "orders", null, "none");
        Assert.assertNull(delivery);
        observer.settled(delivery, "accepted", false);
        Assert.assertEquals(metric("event_total", "event.stage", "received"), 1.0);
        Assert.assertEquals(metric("event_total", "event.stage", "settled"), 0.0);
    }

    @Test
    public void testAConnectionThatCannotBeFollowed() {
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    throw new IllegalStateException(method.getName());
                });
        NatsEventObserver observer = observer("client");
        observer.connected(connection);
        observer.closed();
        Assert.assertEquals(metric("event_links_active"), 0.0);
    }

    @Test
    public void testAFailingTracerDoesNotStopACall() {
        NatsEventObserver observer = observer("client");
        Message message = ObservabilityTestSupport.message("orders", 1, 1, null, NOTHING);
        NatsDelivery delivery = observer.delivered(message, "orders", null, "none");
        BObject client = ObservabilityTestSupport.object();

        observer.tagRuntimeCall(BROKEN_ENVIRONMENT, "orders");
        NatsTracingUtil.traceResourceInvocation(BROKEN_ENVIRONMENT, client, "orders");
        Assert.assertNull(NatsTracingUtil.injectTraceContext(BROKEN_ENVIRONMENT, observer,
                ObservabilityTestSupport.connection(true, 100), "orders", 5), "headers without a trace");
        NatsTracingUtil.tagPublished(BROKEN_ENVIRONMENT, null);
        NatsTracingUtil.traceReply(BROKEN_ENVIRONMENT, message);
        NatsTracingUtil.traceConsume(BROKEN_ENVIRONMENT, observer, message, "orders", delivery);
        NatsTracingUtil.traceSettlement(BROKEN_ENVIRONMENT, observer, delivery, "accepted", false);
        NatsTracingUtil.finishSpan(ObservabilityTestSupport.brokenSpan(), true);
        Assert.assertEquals(ObservabilityTestSupport.brokenSpansEnded(), 1, "a span that cannot be tagged stays open");
        ObserverContext handler = ObservabilityTestSupport.contextOf(
                ObservabilityTestSupport.startSpan("handler"), null);
        handler.setServiceName("broken");
        NatsTracingUtil.finishSpan(NatsTracingUtil.startReplySpan(handler, observer, "reply", 5), false);
        Assert.assertEquals(ObservabilityTestSupport.brokenSpansEnded(), 2, "a reply that cannot be tagged stays open");
        // The context of a handler takes a broken span as well
        ObserverContext context = NatsTracingUtil.handlerContext(observer, null, message, "orders", null, "onMessage",
                delivery);
        context.setSpan(ObservabilityTestSupport.brokenSpan());
        Assert.assertNotNull(context.getSpan());

        // The message is still there to settle
        observer.settled(delivery, "accepted", false);
        Assert.assertEquals(metric("event_total", "event.stage", "settled", "event.outcome", "accepted"), 1.0);
    }

    @Test
    public void testNatsMetrics() {
        NatsMetricsReporter reporter = new NatsMetricsReporter(ObservabilityTestSupport.connection(true, 100));
        reporter.reportNewClient();
        reporter.reportNewClient();
        Assert.assertEquals(metric("nats_publishers", "context", "producer", "url", "nats://localhost:4222"), 1.0,
                "one connection was counted twice");
        reporter.reportClientClose();
        reporter.reportClientClose();
        Assert.assertEquals(metric("nats_publishers"), 0.0, "one connection was closed twice");

        reporter.reportPublish("orders", 5);
        reporter.reportRequest("orders", 7);
        reporter.reportResponse("orders");
        Assert.assertEquals(metric("nats_published", "subject", "orders"), 2.0, "a request is a message as well");
        Assert.assertEquals(metric("nats_published_size", "subject", "orders"), 12.0);
        Assert.assertEquals(metric("nats_requests", "subject", "orders"), 1.0);
        Assert.assertEquals(metric("nats_responses", "subject", "orders"), 1.0);

        reporter.reportConsume("orders", 5);
        reporter.reportDelivery("orders");
        Assert.assertEquals(metric("nats_consumed", "context", "consumer", "subject", "orders"), 1.0);
        Assert.assertEquals(metric("nats_consumed_size", "context", "consumer"), 5.0);
        Assert.assertEquals(metric("nats_delivered", "subject", "orders"), 1.0);

        for (String subject : List.of("orders", "payments", "refunds")) {
            NatsMetricsReporter.reportSubscription("nats://user:secret@localhost:4222", subject);
        }
        reporter.reportUnsubscription("refunds");
        Assert.assertEquals(metric("nats_subscriptions"), 2.0);
        reporter.reportBulkUnsubscription(new ArrayList<>(List.of("orders", "payments")));
        Assert.assertEquals(metric("nats_subscriptions"), 0.0);

        reporter.reportProducerError("orders", NatsObservabilityConstants.ERROR_TYPE_PUBLISH);
        reporter.reportConsumerError("orders", NatsObservabilityConstants.ERROR_TYPE_MSG_RECEIVED);
        Assert.assertEquals(metric("nats_errors", "context", "producer", "error_type", "publish"), 1.0);
        Assert.assertEquals(metric("nats_errors", "context", "consumer", "error_type", "message_received"), 1.0);
    }
}
