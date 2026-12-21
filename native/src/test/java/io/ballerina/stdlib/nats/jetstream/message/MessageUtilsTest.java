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

package io.ballerina.stdlib.nats.jetstream.message;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.observability.NatsDelivery;
import io.ballerina.stdlib.nats.observability.NatsEventObserver;
import io.ballerina.stdlib.nats.observability.ObservabilityTestSupport;
import io.nats.client.Message;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.inflight;
import static io.ballerina.stdlib.nats.observability.ObservabilityTestSupport.settled;

/**
 * Tests that a settlement is recorded with its result, and that the result reaches the caller unchanged.
 */
public class MessageUtilsTest {

    private static final Environment ENVIRONMENT = ObservabilityTestSupport.environment(null);

    @BeforeMethod
    public void reset() {
        ObservabilityTestSupport.reset();
    }

    private static BObject caller(Runnable settlement) {
        Message message = ObservabilityTestSupport.message("orders", 1, 1, null, settlement);
        NatsEventObserver observer = ObservabilityTestSupport.observer("listener");
        BObject caller = ObservabilityTestSupport.object();
        caller.addNativeData(Constants.JET_STREAM_MESSAGE, message);
        caller.addNativeData(NatsEventObserver.NATIVE_DATA_KEY, observer);
        caller.addNativeData(NatsDelivery.NATIVE_DATA_KEY, observer.delivered(message, "orders", null, "onMessage"));
        return caller;
    }

    @Test
    public void testAckAndNak() {
        int[] calls = {0};
        MessageUtils.ack(ENVIRONMENT, caller(() -> calls[0]++));
        Assert.assertEquals(settled("accepted", "none"), 1.0);
        MessageUtils.nak(ENVIRONMENT, caller(() -> calls[0]++));
        Assert.assertEquals(settled("released", "none"), 1.0);
        Assert.assertEquals(inflight(), 0.0);
        Assert.assertEquals(calls[0], 2);
    }

    @Test
    public void testInProgressKeepsTheMessageInFlight() {
        BObject caller = caller(() -> { });
        MessageUtils.inProgress(ENVIRONMENT, caller);
        Assert.assertEquals(inflight(), 1.0);
        MessageUtils.ack(ENVIRONMENT, caller);
        Assert.assertEquals(inflight(), 0.0);
        Assert.assertEquals(settled("accepted", "none"), 1.0);
    }

    @Test
    public void testFailedAck() {
        IllegalStateException failure = new IllegalStateException("Connection is Closed");
        BObject caller = caller(() -> {
            throw failure;
        });
        IllegalStateException thrown = Assert.expectThrows(IllegalStateException.class,
                () -> MessageUtils.ack(ENVIRONMENT, caller));
        Assert.assertSame(thrown, failure);
        Assert.assertEquals(settled("released", "ack_failed"), 1.0);
        Assert.assertEquals(settled("accepted", "none"), 0.0);
        Assert.assertEquals(inflight(), 0.0);
    }

    @Test
    public void testSettlementWithoutObservability() {
        int[] calls = {0};
        BObject caller = ObservabilityTestSupport.object();
        caller.addNativeData(Constants.JET_STREAM_MESSAGE,
                ObservabilityTestSupport.message("orders", 1, 1, null, () -> calls[0]++));
        MessageUtils.ack(ENVIRONMENT, caller);
        MessageUtils.nak(ENVIRONMENT, caller);
        MessageUtils.inProgress(ENVIRONMENT, caller);
        Assert.assertEquals(calls[0], 3);
        Assert.assertTrue(ObservabilityTestSupport.tagKeys().isEmpty());
    }
}
