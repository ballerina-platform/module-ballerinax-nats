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

package io.ballerina.stdlib.nats;

import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.stdlib.nats.basic.client.CloseConnection;
import io.ballerina.stdlib.nats.observability.NatsEventObserver;
import io.ballerina.stdlib.nats.observability.NatsMetricsReporter;
import io.ballerina.stdlib.nats.observability.NatsMetricsUtil;
import io.ballerina.stdlib.nats.observability.ObservabilityTestSupport;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.metric;

/**
 * Tests that every way to close a connection takes it off the gauges, and only once.
 */
public class ConnectionCloseTest {

    // Runs while a drain waits for the server, before it returns
    private static Runnable whileDrainStarts = () -> { };

    @BeforeMethod
    public void reset() {
        whileDrainStarts = () -> { };
        ObservabilityTestSupport.reset();
    }

    private static Connection connection(CompletableFuture<Boolean> drained) {
        boolean[] closing = {false, false};
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getConnectedUrl" -> "nats://localhost:4222";
                    // Like the NATS client, which leaves closing to the drain once there is one
                    case "getStatus" -> (closing[1] ? drained.isDone() : closing[0]) ? Connection.Status.CLOSED
                            : Connection.Status.CONNECTED;
                    case "close" -> {
                        if (Thread.interrupted()) {
                            throw new InterruptedException("interrupted");
                        }
                        closing[0] = true;
                        yield null;
                    }
                    case "drain" -> {
                        if (drained == null || closing[1] && Thread.interrupted()) {
                            throw new IllegalStateException("Connection is Draining");
                        }
                        closing[1] = true;
                        whileDrainStarts.run();
                        yield drained;
                    }
                    default -> null;
                });
    }

    private static BObject connected(String type) {
        return connected(type, CompletableFuture.completedFuture(true));
    }

    private static BObject connected(String type, CompletableFuture<Boolean> drained) {
        BObject object = ObservabilityTestSupport.object();
        Connection connection = connection(drained);
        NatsEventObserver.attach(object, type, StringUtils.fromString("nats://localhost:4222"), null)
                .connected(connection);
        NatsMetricsReporter reporter = new NatsMetricsReporter(connection);
        reporter.reportNewClient();
        object.addNativeData(Constants.NATS_CONNECTION, connection);
        object.addNativeData(Constants.NATS_METRIC_UTIL, reporter);
        object.addNativeData(Constants.DISPATCHER_LIST, new ConcurrentHashMap<String, Dispatcher>());
        object.addNativeData(Constants.BASIC_SUBSCRIPTION_LIST, new ArrayList<String>());
        Assert.assertEquals(metric("nats_publishers"), 1.0);
        Assert.assertEquals(metric("event_links_active", "type", type), 1.0);
        return object;
    }

    private static void assertOpen() {
        Assert.assertEquals(metric("nats_publishers"), 1.0, "closed while it drains");
        Assert.assertEquals(metric("event_links_active"), 1.0, "closed while it drains");
    }

    private static void assertClosed() {
        Assert.assertEquals(metric("nats_publishers"), 0.0);
        Assert.assertEquals(metric("event_links_active"), 0.0);
    }

    @Test
    public void testClientClosedTwice() {
        BObject client = connected(NatsMetricsUtil.TYPE_CLIENT);
        Assert.assertNull(CloseConnection.close(client));
        assertClosed();
        Assert.assertNull(CloseConnection.close(client));
        assertClosed();
    }

    @Test
    public void testListenerStop() {
        Assert.assertNull(io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.immediateStop(
                connected(NatsMetricsUtil.TYPE_LISTENER)));
        assertClosed();
        reset();
        Assert.assertNull(io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(
                connected(NatsMetricsUtil.TYPE_LISTENER)));
        assertClosed();
    }

    // The JetStream listener closes the connection of its client, which the application may close as well
    @Test
    public void testJetStreamListenerStop() {
        for (boolean graceful : new boolean[]{true, false}) {
            reset();
            BObject client = connected(NatsMetricsUtil.TYPE_CLIENT);
            BObject listener = ObservabilityTestSupport.object();
            Assert.assertNull(io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(listener,
                    client));
            Assert.assertNull(graceful
                    ? io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(listener)
                    : io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.immediateStop(listener));
            assertClosed();
            Assert.assertNull(CloseConnection.close(client));
            assertClosed();
        }
    }

    @Test
    public void testGracefulStopLowersTheGaugesOnceDrained() {
        CompletableFuture<Boolean> drained = new CompletableFuture<>();
        Assert.assertNull(io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(
                connected(NatsMetricsUtil.TYPE_LISTENER, drained)));
        assertOpen();
        drained.complete(true);
        assertClosed();

        reset();
        drained = new CompletableFuture<>();
        BObject listener = ObservabilityTestSupport.object();
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(listener,
                connected(NatsMetricsUtil.TYPE_CLIENT, drained));
        Assert.assertNull(io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(listener));
        assertOpen();
        // A drain that fails ends the connection as well
        drained.completeExceptionally(new TimeoutException());
        assertClosed();
    }

    // A handler may still settle its message, so closing during a drain must not count it as released
    @Test
    public void testCloseDuringADrain() {
        CompletableFuture<Boolean> drained = new CompletableFuture<>();
        BObject client = connected(NatsMetricsUtil.TYPE_CLIENT, drained);
        BObject listener = ObservabilityTestSupport.object();
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(listener, client);
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(listener);
        Assert.assertNull(CloseConnection.close(client));
        Assert.assertNull(io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.immediateStop(listener));
        assertOpen();
        drained.complete(true);
        assertClosed();

        reset();
        drained = new CompletableFuture<>();
        BObject core = connected(NatsMetricsUtil.TYPE_LISTENER, drained);
        io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(core);
        io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.immediateStop(core);
        assertOpen();
        drained.complete(true);
        assertClosed();
    }

    @Test
    public void testInterruptedCloseDuringADrain() {
        ObservabilityTestSupport.loadModule();
        CompletableFuture<Boolean> drained = new CompletableFuture<>();
        BObject client = connected(NatsMetricsUtil.TYPE_CLIENT, drained);
        BObject jetStream = ObservabilityTestSupport.object();
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(jetStream, client);
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(jetStream);
        assertInterrupted(() -> CloseConnection.close(client));
        assertInterrupted(() -> io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.immediateStop(jetStream));
        // A second graceful stop that fails does not end the drain either
        assertInterrupted(() -> io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(jetStream));
        assertOpen();
        drained.complete(true);
        assertClosed();

        reset();
        CompletableFuture<Boolean> coreDrained = new CompletableFuture<>();
        BObject core = connected(NatsMetricsUtil.TYPE_LISTENER, coreDrained);
        io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(core);
        assertInterrupted(() -> io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.immediateStop(core));
        assertInterrupted(() -> io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(core));
        assertOpen();
        coreDrained.complete(true);
        assertClosed();
    }

    // The NATS client is draining before its drain call returns, and another thread may close the connection by then
    @Test
    public void testInterruptedCloseWhileADrainStarts() {
        ObservabilityTestSupport.loadModule();
        CompletableFuture<Boolean> drained = new CompletableFuture<>();
        BObject client = connected(NatsMetricsUtil.TYPE_CLIENT, drained);
        BObject jetStream = ObservabilityTestSupport.object();
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(jetStream, client);
        boolean[] closedMeanwhile = {false};
        whileDrainStarts = () -> CompletableFuture.runAsync(() -> {
            assertInterrupted(() -> CloseConnection.close(client));
            assertOpen();
            closedMeanwhile[0] = true;
        }).join();
        Assert.assertNull(io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(jetStream));
        Assert.assertTrue(closedMeanwhile[0]);
        assertOpen();
        drained.complete(true);
        assertClosed();

        reset();
        CompletableFuture<Boolean> coreDrained = new CompletableFuture<>();
        BObject core = connected(NatsMetricsUtil.TYPE_LISTENER, coreDrained);
        whileDrainStarts = () -> CompletableFuture.runAsync(() -> assertInterrupted(
                () -> io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.immediateStop(core))).join();
        Assert.assertNull(io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(core));
        assertOpen();
        coreDrained.complete(true);
        assertClosed();
    }

    // Nothing else would take the connection off the gauges
    @Test
    public void testInterruptedCloseWithoutADrain() {
        ObservabilityTestSupport.loadModule();
        BObject client = connected(NatsMetricsUtil.TYPE_CLIENT);
        assertInterrupted(() -> CloseConnection.close(client));
        assertClosed();
        reset();
        BObject listener = connected(NatsMetricsUtil.TYPE_LISTENER);
        assertInterrupted(() -> io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.immediateStop(listener));
        assertClosed();
    }

    private static void assertInterrupted(Supplier<Object> stop) {
        Thread.currentThread().interrupt();
        try {
            Assert.assertTrue(stop.get() instanceof BError, "the call was not interrupted");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void testGracefulStopThatCannotDrain() {
        ObservabilityTestSupport.loadModule();
        Object error = io.ballerina.stdlib.nats.basic.consumer.ListenerUtils.gracefulStop(
                connected(NatsMetricsUtil.TYPE_LISTENER, null));
        Assert.assertEquals(((BError) error).getMessage(), "Connection is already closed. Connection is Draining");
        assertClosed();

        reset();
        BObject listener = ObservabilityTestSupport.object();
        io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.streamListenerInit(listener,
                connected(NatsMetricsUtil.TYPE_CLIENT, null));
        error = io.ballerina.stdlib.nats.jetstream.listener.ListenerUtils.gracefulStop(listener);
        // This listener interrupts its caller when it cannot stop, which must not reach the next test
        Assert.assertTrue(Thread.interrupted());
        Assert.assertEquals(((BError) error).getMessage(),
                "Error occurred while stopping the listener. Connection is Draining");
        assertClosed();
    }
}
