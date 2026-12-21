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

import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserverContext;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.hasMetric;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.inflight;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.message;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.metric;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.observer;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.settled;

/**
 * Tests what the event observer counts, and the bookkeeping behind it.
 */
public class NatsEventObserverTest {

    private static final Runnable NOTHING = () -> { };

    @BeforeMethod
    public void reset() {
        ObservabilityTestSupport.reset();
    }

    @DataProvider
    public Object[][] servers() {
        return new Object[][]{
                {"nats://localhost:4222", "localhost", "4222"},
                {"Broker.Example.COM", "broker.example.com", "4222"},
                {"tls://broker:4443/path", "broker", "4443"},
                {"nats://user:p@ss@broker:4223", "broker", "4223"},
                {"nats://token@broker", "broker", "4222"},
                {"nats://a:1,nats://b:2", "a", "1"},
                {"nats://broker:4223?client=app", "broker", "4223"},
                {"nats://user:pass@broker:4223?client=user@example.org", "broker", "4223"},
                {"broker#fragment", "broker", "4222"},
                {"nats://user:se#cret@broker:4223", "user", "none"},
                {"nats://[::1]:4223", "::1", "4223"},
                {"nats://[FE80::1]", "fe80::1", "4222"},
                {"fe80::1", "fe80::1", "4222"},
                {" ", "none", "none"},
                {null, "none", "none"}
        };
    }

    @Test(dataProvider = "servers")
    public void testServerOfUrl(String url, String address, String port) {
        Assert.assertEquals(NatsEventObserver.parseServer(url), new String[]{address, port});
    }

    @Test
    public void testDestinationTemplate() {
        NatsEventObserver observer = new NatsEventObserver(true, "client", null, "replies.");
        Assert.assertEquals(observer.template("orders.created"), "orders.created");
        Assert.assertEquals(observer.template("orders.*"), "orders.*");
        Assert.assertEquals(observer.template(null), "none");
        Assert.assertEquals(observer.template(""), "none");
        // Reply subjects have a unique id, whoever generated them
        Assert.assertEquals(observer.template("_INBOX.dKfAz2N7RFVVkGoSFUp6Bd.1"), "_INBOX.*");
        Assert.assertEquals(observer.template("replies.dKfAz2N7RFVVkGoSFUp6Bd"), "replies.*");
        Assert.assertEquals(observer.template("other.dKfAz2N7RFVVkGoSFUp6Bd"), "other.*");
        Assert.assertEquals(observer.template("other.dKfAz2N7RFVVkGoSFUp6Bd.end"), "other.*.end");
        // 22 characters as well, but a name
        Assert.assertEquals(observer.template("customerorderprocessed"), "customerorderprocessed");
    }

    @Test
    public void testRequestersDoNotDecideHowManySeriesThereAre() {
        NatsEventObserver observer = observer("listener");
        for (int i = 0; i < 5; i++) {
            observer.replied("answers.to." + i, true, 2);
            observer.replied("_INBOX." + i, i % 2 == 0, 2);
        }
        Assert.assertEquals(metric("event_total", "event.stage", "published", "destination.template", "reply"), 5.0);
        Assert.assertEquals(metric("event_total", "event.outcome", "failure", "destination.template", "_INBOX.*"), 2.0);
        Assert.assertEquals(metric("event_total"), 10.0);
        Assert.assertFalse(hasMetric("event_total", "destination.template", "answers.to.1"));
    }

    @Test
    public void testStatusIsReadWhileConnectionEventsWait() {
        NatsConnectionState state = new NatsConnectionState("client", "localhost", "4222");
        boolean[] locked = {false};
        state.link(() -> {
            locked[0] = Thread.holdsLock(state);
            return true;
        });
        Assert.assertTrue(locked[0], "a connection event can come between reading and recording the status");
        Assert.assertEquals(metric("event_links_active"), 1.0);
        state.closed();
    }

    @Test
    public void testErrorType() {
        Assert.assertEquals(NatsEventObserver.errorType(null), "none");
        Assert.assertEquals(NatsEventObserver.errorType(new TimeoutException()), "TimeoutException");
        Assert.assertEquals(NatsEventObserver.errorType(new IllegalStateException() { }), "_OTHER");
    }

    @Test
    public void testCoreMessages() {
        NatsEventObserver observer = observer("listener");
        observer.received("orders.*", "workers", 5);
        observer.received("orders.*", null, 0);
        observer.skipped("orders.*", "workers", NatsMetricsUtil.REASON_VALIDATION_FAILED);
        observer.published("_INBOX.abc", true, 7);
        observer.published("orders.created", false, 9);
        observer.bound("orders.*", "onMessage", System.nanoTime(), null);
        observer.bound("orders.*", "onMessage", System.nanoTime(), new TimeoutException());

        Assert.assertEquals(metric("event_total", "module", "nats", "protocol", "nats", "type", "listener",
                "server.address", "localhost", "server.port", "4222", "destination.template", "orders.*",
                "destination.kind", "subject", "consumer.group", "workers", "destination.partition", "none",
                "event.stage", "received", "event.outcome", "success", "event.outcome_reason", "none",
                "handler.name", "none", "event.type", "message", "event.backfill", "none"), 1.0);
        Assert.assertEquals(metric("event_total", "consumer.group", "none", "event.stage", "received"), 1.0);
        Assert.assertEquals(metric("event_total", "event.outcome", "skipped", "event.outcome_reason",
                "validation_failed"), 1.0);
        Assert.assertEquals(metric("event_total", "event.stage", "published", "event.outcome", "success",
                "destination.template", "_INBOX.*"), 1.0);
        Assert.assertEquals(metric("event_total", "event.stage", "published", "event.outcome", "failure"), 1.0);
        // Only what arrived or was sent is counted as bytes
        Assert.assertEquals(metric("event_bytes_transferred_total", "direction", "inbound"), 5.0);
        Assert.assertEquals(metric("event_bytes_transferred_total", "direction", "outbound"), 7.0);
        Assert.assertTrue(hasMetric("event_databinding_duration_seconds", "error.type", "none"));
        Assert.assertTrue(hasMetric("event_databinding_duration_seconds", "error.type", "TimeoutException"));
        // Every series of a metric has the same tags
        ObservabilityTestSupport.tagKeys().forEach((name, series) -> Assert.assertEquals(series.size(), 1, name));
    }

    @Test
    public void testSettlementIsCountedOnce() {
        NatsEventObserver observer = observer("listener");
        NatsDelivery acked = observer.delivered(message("orders.1", 1, 1, null, NOTHING), "orders.*", "workers",
                "onMessage");
        NatsDelivery naked = observer.delivered(message("orders.2", 2, 1, null, NOTHING), "orders.*", "workers",
                "onMessage");
        NatsDelivery failed = observer.delivered(message("orders.3", 3, 1, null, NOTHING), "orders.*", "workers",
                "onMessage");
        Assert.assertEquals(inflight(), 3.0);

        observer.settled(acked, "accepted", false);
        observer.settled(acked, "released", false);
        observer.settled(naked, "released", false);
        observer.settled(failed, "accepted", true);
        Assert.assertEquals(settled("accepted", "none"), 1.0);
        Assert.assertEquals(settled("released", "none"), 1.0);
        Assert.assertEquals(settled("released", "ack_failed"), 1.0);
        Assert.assertEquals(metric("event_total", "event.stage", "settled", "handler.name", "onMessage",
                "consumer.group", "workers", "destination.template", "orders.*"), 3.0);
        Assert.assertEquals(inflight(), 0.0);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testRedeliveryReleasesTheDeliveryBeforeIt() {
        NatsEventObserver observer = observer("listener");
        NatsDelivery first = observer.delivered(message("orders", 1, 1, null, NOTHING), "orders", null, "onMessage");
        NatsDelivery second = observer.delivered(message("orders", 1, 2, null, NOTHING), "orders", null, "onMessage");
        Assert.assertEquals(settled("released", "lock_lost"), 1.0);
        Assert.assertEquals(inflight(), 1.0);

        // Too late: the message is already with its second delivery
        observer.settled(first, "accepted", false);
        Assert.assertEquals(settled("accepted", "none"), 0.0);
        Assert.assertEquals(inflight(), 1.0);
        observer.settled(second, "accepted", false);
        Assert.assertEquals(settled("accepted", "none"), 1.0);
        Assert.assertEquals(inflight(), 0.0);
    }

    @Test
    public void testClosingReleasesWhatIsNotSettled() {
        NatsEventObserver client = observer("client");
        NatsEventObserver listener = new NatsEventObserver(client, "listener");
        NatsDelivery consumed = client.delivered(message("orders", 1, 1, null, NOTHING), "orders", null, "none");
        NatsDelivery handled = listener.delivered(message("orders", 2, 1, null, NOTHING), "orders", null,
                "onMessage");
        Assert.assertEquals(inflight(), 2.0);

        // The JetStream listener closes the connection of the client it is created from
        listener.closed();
        client.closed();
        Assert.assertEquals(settled("released", "none"), 2.0);
        Assert.assertEquals(metric("event_total", "event.stage", "settled", "type", "listener"), 1.0);
        Assert.assertEquals(inflight(), 0.0);

        client.settled(consumed, "accepted", false);
        listener.settled(handled, "accepted", true);
        Assert.assertEquals(metric("event_total", "event.stage", "settled"), 2.0, "settled again after the close");
        // A message that arrives while the connection closes is not in flight for ever
        listener.delivered(message("orders", 3, 1, null, NOTHING), "orders", null, "onMessage");
        Assert.assertEquals(inflight(), 0.0);
    }

    @Test
    public void testMessagesPastTheLimitAreCountedButNotTracked() {
        NatsEventObserver observer = observer("client");
        for (int i = 1; i <= NatsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.delivered(message("orders", i, 1, null, NOTHING), "orders", null, "none");
        }
        NatsDelivery untracked = observer.delivered(message("orders", 1_000_000, 1, null, NOTHING), "orders", null,
                "none");
        Assert.assertEquals(observer.inflight(), NatsObservabilityConstants.MAX_TRACKED_MESSAGES);
        observer.settled(untracked, "accepted", false);
        Assert.assertEquals(settled("accepted", "none"), 1.0);
        Assert.assertEquals(inflight(), (double) NatsObservabilityConstants.MAX_TRACKED_MESSAGES);
    }

    @Test
    public void testLinkFollowsTheConnection() {
        BObject object = ObservabilityTestSupport.object();
        NatsEventObserver observer = NatsEventObserver.attach(object, "client",
                StringUtils.fromString("nats://localhost:4222"), "_INBOX.");
        Assert.assertSame(NatsEventObserver.of(object), observer);
        Assert.assertTrue(hasMetric("event_links_active", "link.kind", "connection", "destination.template", "none"));
        Assert.assertEquals(metric("event_links_active"), 0.0);

        ConnectionListener[] listener = new ConnectionListener[1];
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("addConnectionListener")) {
                        listener[0] = (ConnectionListener) args[0];
                        return null;
                    }
                    return Connection.Status.CONNECTED;
                });
        observer.connected(connection);
        NatsDelivery delivery = observer.delivered(message("orders", 1, 1, null, NOTHING), "orders", null, "none");
        Assert.assertEquals(metric("event_links_active"), 1.0);
        listener[0].connectionEvent(connection, ConnectionListener.Events.DISCONNECTED);
        listener[0].connectionEvent(connection, ConnectionListener.Events.DISCONNECTED);
        Assert.assertEquals(metric("event_links_active"), 0.0);
        listener[0].connectionEvent(connection, ConnectionListener.Events.RECONNECTED);
        listener[0].connectionEvent(connection, ConnectionListener.Events.RESUBSCRIBED);
        Assert.assertEquals(metric("event_links_active"), 1.0);

        // The message can still be acknowledged after the reconnect
        observer.settled(delivery, "accepted", false);
        Assert.assertEquals(settled("accepted", "none"), 1.0);

        listener[0].connectionEvent(connection, ConnectionListener.Events.CLOSED);
        observer.closed();
        listener[0].connectionEvent(connection, ConnectionListener.Events.RECONNECTED);
        Assert.assertEquals(metric("event_links_active"), 0.0);
    }

    @Test
    public void testCloseIsRecordedOnceTheConnectionIsDrained() {
        NatsEventObserver observer = observer("listener");
        NatsDelivery delivery = observer.delivered(message("orders", 1, 1, null, NOTHING), "orders", null,
                "onMessage");
        CompletableFuture<Boolean> drained = new CompletableFuture<>();
        observer.closedAfter(drained);
        // A handler that finishes while the connection drains still settles its message
        observer.settled(delivery, "accepted", false);
        observer.delivered(message("orders", 2, 1, null, NOTHING), "orders", null, "onMessage");
        drained.completeExceptionally(new TimeoutException());
        Assert.assertEquals(settled("accepted", "none"), 1.0);
        Assert.assertEquals(settled("released", "none"), 1.0);

        NatsEventObserver failed = observer("listener");
        failed.delivered(message("orders", 1, 1, null, NOTHING), "orders", null, "onMessage");
        failed.closedAfter(null);
        Assert.assertEquals(inflight(), 0.0);
    }

    @Test
    public void testRuntimeTags() {
        ObserverContext context = new ObserverContext();
        observer("listener").tagRuntimeCall(ObservabilityTestSupport.environment(context), "orders.*");
        Assert.assertEquals(context.getTag("module").getValue(), "nats");
        Assert.assertEquals(context.getTag("protocol").getValue(), "nats");
        Assert.assertEquals(context.getTag("type").getValue(), "listener");
        Assert.assertEquals(context.getTag("destination.template").getValue(), "orders.*");
        Assert.assertEquals(context.getTag("host").getValue(), NatsMetricsUtil.getInstanceUrl());

        // A call that is not observed is left alone
        observer("client").tagRuntimeCall(ObservabilityTestSupport.environment(null), "orders");
    }

    @Test
    public void testObjectWithoutAnObserverRecordsNothing() {
        BObject object = ObservabilityTestSupport.object();
        NatsEventObserver disabled = NatsEventObserver.of(object);
        Assert.assertFalse(disabled.isEnabled());
        Assert.assertSame(NatsEventObserver.of(null), disabled);
        ObserverContext context = new ObserverContext();
        disabled.tagRuntimeContext(context, "orders");
        disabled.tagRuntimeCall(ObservabilityTestSupport.environment(context), "orders");
        Assert.assertEquals(context.getAllTags(), Set.of());

        Assert.assertNull(disabled.delivered(message("orders", 1, 1, null, NOTHING), "orders", null, "none"));
        disabled.connected(null);
        disabled.received("orders", null, 5);
        disabled.skipped("orders", null, NatsMetricsUtil.REASON_NO_HANDLER_MATCHED);
        disabled.published("orders", true, 5);
        disabled.bound("orders", "onMessage", 0, null);
        disabled.settled(null, "accepted", false);
        disabled.closed();

        // A JetStream object takes over the observer of its client
        BObject jetStream = ObservabilityTestSupport.object();
        NatsEventObserver.attachToJetStream(jetStream, "listener", object);
        Assert.assertFalse(NatsEventObserver.of(jetStream).isEnabled());
        Assert.assertEquals(NatsEventObserver.of(jetStream).getType(), "listener");
        Assert.assertTrue(ObservabilityTestSupport.tagKeys().isEmpty(), "a disabled observer reported a metric");
    }

    @Test
    public void testFailuresInsideTheObserverStayInside() {
        NatsEventObserver observer = observer("client");
        // The proxies throw for everything they are not made for
        observer.connected(ObservabilityTestSupport.connection(true, 100));
        NatsDelivery delivery = observer.delivered(message("orders", -1, 1, null, NOTHING), "orders", null, null);
        observer.settled(delivery, null, false);
        Assert.assertEquals(metric("event_total", "event.stage", "received"), 1.0);
    }

    @Test
    public void testNatsMetricsKeepTheUrlOfAClosedConnection() {
        String[] url = {"nats://user:secret@localhost:4222"};
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> url[0]);
        NatsObserverContext context = new NatsObserverContext("producer", url[0], "orders");
        Assert.assertEquals(context.getTag("url").getValue(), "nats://localhost:4222");
        Assert.assertEquals(new NatsObserverContext("producer", null).getTag("url").getValue(), "unknown");
        Assert.assertEquals(NatsObserverContext.withoutCredentials("localhost:4222"), "localhost:4222");
        Assert.assertEquals(NatsObserverContext.withoutCredentials("nats://broker:4222?client=user@example.org"),
                "nats://broker:4222?client=user@example.org");

        NatsMetricsReporter reporter = new NatsMetricsReporter(connection);
        reporter.reportNewClient();
        Assert.assertEquals(metric("nats_publishers", "url", "nats://localhost:4222"), 1.0);
        // The NATS client moves to another server, where a message is published, and is closed
        url[0] = "nats://localhost:4223";
        reporter.reportPublish("orders", 5);
        url[0] = null;
        reporter.reportClientClose();
        Assert.assertEquals(metric("nats_publishers", "url", "nats://localhost:4222"), 0.0);
        Assert.assertFalse(hasMetric("nats_publishers", "url", "nats://localhost:4223"));
        reporter.reportProducerError("orders", "publish");
        Assert.assertEquals(metric("nats_errors", "url", "nats://localhost:4223"), 1.0);
    }
}
