/*
 * Copyright (c) 2022, WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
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
import io.ballerina.stdlib.nats.observability.NatsMetricsUtil;
import io.ballerina.stdlib.nats.observability.NatsTracingUtil;
import io.nats.client.Message;

/**
 * Extern functions of the APIs provided by the JetStreamMessage client.
 */
public class MessageUtils {
    public static void ack(Environment environment, BObject messageObj) {
        Message streamMessage = (Message) messageObj.getNativeData(Constants.JET_STREAM_MESSAGE);
        settle(environment, NatsEventObserver.of(messageObj), deliveryOf(messageObj),
                NatsMetricsUtil.OUTCOME_ACCEPTED, () -> streamMessage.ack());
    }

    public static void nak(Environment environment, BObject messageObj) {
        Message streamMessage = (Message) messageObj.getNativeData(Constants.JET_STREAM_MESSAGE);
        settle(environment, NatsEventObserver.of(messageObj), deliveryOf(messageObj),
                NatsMetricsUtil.OUTCOME_RELEASED, () -> streamMessage.nak());
    }

    public static void inProgress(Environment environment, BObject messageObj) {
        Message streamMessage = (Message) messageObj.getNativeData(Constants.JET_STREAM_MESSAGE);
        extend(environment, NatsEventObserver.of(messageObj), deliveryOf(messageObj),
                () -> streamMessage.inProgress());
    }

    /**
     * Makes a call that settles a message, and records what became of the message.
     */
    public static void settle(Environment environment, NatsEventObserver observer, NatsDelivery delivery,
                              String outcome, Runnable call) {
        observer.tagRuntimeCall(environment, delivery);
        boolean settled = false;
        try {
            call.run();
            settled = true;
        } finally {
            observer.settled(delivery, outcome, !settled);
            NatsTracingUtil.traceSettlement(environment, observer, delivery, outcome, !settled);
        }
    }

    /**
     * Makes a call that asks for more time to settle a message, which stays in flight.
     */
    public static void extend(Environment environment, NatsEventObserver observer, NatsDelivery delivery,
                              Runnable call) {
        observer.tagRuntimeCall(environment, delivery);
        NatsTracingUtil.traceSettlement(environment, observer, delivery, null, false);
        call.run();
    }

    private static NatsDelivery deliveryOf(BObject messageObj) {
        return (NatsDelivery) messageObj.getNativeData(NatsDelivery.NATIVE_DATA_KEY);
    }

    private MessageUtils() {}
}
