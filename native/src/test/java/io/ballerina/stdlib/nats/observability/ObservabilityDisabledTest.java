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
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.MetricRegistry;
import io.ballerina.runtime.observability.metrics.spi.MetricProvider;
import io.nats.client.Connection;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the connector with metrics and tracing off, which is the default. The build runs each test class in a JVM of
 * its own, and this one must not use {@link ObservabilityTestSupport}, which turns them on.
 */
public class ObservabilityDisabledTest {

    private static final List<String> METRIC_CALLS = new ArrayList<>();

    @BeforeClass
    public void recordEveryUseOfTheMetricRegistry() {
        MetricProvider provider = (MetricProvider) Proxy.newProxyInstance(MetricProvider.class.getClassLoader(),
                new Class<?>[]{MetricProvider.class}, (proxy, method, args) -> {
                    METRIC_CALLS.add(method.getName());
                    return null;
                });
        DefaultMetricRegistry.setInstance(new MetricRegistry(provider));
        METRIC_CALLS.clear();
        Assert.assertFalse(ObserveUtils.isMetricsEnabled());
        Assert.assertFalse(ObserveUtils.isTracingEnabled());
    }

    private static BObject object() {
        Map<String, Object> nativeData = new HashMap<>();
        return (BObject) Proxy.newProxyInstance(BObject.class.getClassLoader(), new Class<?>[]{BObject.class},
                (proxy, method, args) -> method.getName().equals("addNativeData")
                        ? nativeData.put((String) args[0], args[1]) : nativeData.get(args[0].toString()));
    }

    @Test
    public void testAttachedObserverIsOff() {
        BObject client = object();
        NatsEventObserver observer = NatsEventObserver.attach(client, "client", "nats://localhost:4222", "_INBOX.");
        Assert.assertSame(NatsEventObserver.of(client), observer);
        Assert.assertFalse(observer.isEnabled());
        List<String> connectionCalls = new ArrayList<>();
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    connectionCalls.add(method.getName());
                    return null;
                });
        observer.connected(connection);
        Assert.assertEquals(connectionCalls, List.of(), "nothing should follow the connection");
        Assert.assertNull(observer.delivered(null, "orders", null, "onMessage"));
        Assert.assertNull(NatsTracingUtil.handlerContext(observer, null, null, "orders", null, "onMessage", null));
        observer.closedAfter(null);
        Assert.assertEquals(METRIC_CALLS, List.of());
    }

    @Test
    public void testNoMetricIsReported() {
        // On because of tracing, for example, while the metrics are off
        NatsEventObserver observer = new NatsEventObserver(true, "listener", "localhost", null);
        observer.received("orders", null, 5);
        observer.skipped("orders", null, NatsMetricsUtil.REASON_VALIDATION_FAILED);
        observer.published("orders", true, 5);
        observer.bound("orders", "onMessage", System.nanoTime(), null);
        NatsConnectionState state = new NatsConnectionState("client", "localhost", "4222");
        state.register();
        state.link(true);
        NatsDelivery delivery = new NatsDelivery(state, new NatsDelivery.Key("stream", "consumer", 1), "client",
                "orders", "orders", "none", "none");
        state.track(delivery);
        Assert.assertEquals(state.inflight(), 1);
        observer.settled(delivery, "accepted", false);
        Assert.assertEquals(state.inflight(), 0);
        state.closed();

        NatsMetricsReporter reporter = new NatsMetricsReporter((Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> "nats://localhost:4222"));
        reporter.reportNewClient();
        reporter.reportClientClose();
        reporter.reportPublish("orders", 5);
        reporter.reportDelivery("orders");
        reporter.reportRequest("orders", 5);
        reporter.reportResponse("orders");
        NatsMetricsReporter.reportSubscription("nats://localhost:4222", "orders");
        reporter.reportUnsubscription("orders");
        reporter.reportBulkUnsubscription(new ArrayList<>(List.of("orders")));
        reporter.reportConsume("orders", 5);
        reporter.reportProducerError("orders", NatsObservabilityConstants.ERROR_TYPE_PUBLISH);
        reporter.reportConsumerError("orders", NatsObservabilityConstants.ERROR_TYPE_MSG_RECEIVED);
        Assert.assertEquals(METRIC_CALLS, List.of(), "a metric was reported while metrics are off");
    }

    @Test
    public void testNoSpanAndNoHeaders() {
        // With tracing off the environment is not even asked for a context, so there does not have to be one
        NatsEventObserver observer = new NatsEventObserver(true, "client", null, null);
        Assert.assertNull(NatsTracingUtil.injectTraceContext(null, observer, null, "orders", 5));
        Assert.assertNull(NatsTracingUtil.startReplySpan(new ObserverContext(), observer, "reply", 5));
        NatsTracingUtil.traceResourceInvocation(null, object(), "orders");
        NatsTracingUtil.tagPublished(null, null);
        NatsTracingUtil.traceReply(null, null);
        NatsTracingUtil.traceConsume(null, observer, null, "orders", null);

        // The handler's context then only has the tags of the runtime's metrics
        ObserverContext context = NatsTracingUtil.handlerContext(observer, "nats://localhost:4222", null, "orders",
                null, "onMessage", null);
        Assert.assertSame(context.getClass(), ObserverContext.class);
        Assert.assertEquals(context.getTag("module").getValue(), "nats");
        Assert.assertNull(context.getTag("url"));
    }
}
