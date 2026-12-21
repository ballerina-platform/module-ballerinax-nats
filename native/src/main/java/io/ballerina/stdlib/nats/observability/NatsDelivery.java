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

import java.util.Map;

/**
 * A JetStream message handed to the application, which settles it later with an {@code ack} or a {@code nak}.
 *
 * @since 3.4.0
 */
public final class NatsDelivery {

    public static final String NATIVE_DATA_KEY = "NatsDelivery";

    private final NatsConnectionState connection;
    private final Key key;
    private final String type;
    private final String destination;
    private final String subject;
    private final String consumerGroup;
    private final String handlerName;
    // The span that received the message, for the link of its settlement
    private volatile Map<String, String> traceContext = Map.of();
    // Guarded by the connection state
    private boolean finished = false;

    NatsDelivery(NatsConnectionState connection, Key key, String type, String destination, String subject,
                 String consumerGroup, String handlerName) {
        this.connection = connection;
        this.key = key;
        this.type = type;
        this.destination = destination;
        this.subject = subject;
        this.consumerGroup = consumerGroup;
        this.handlerName = handlerName;
    }

    NatsConnectionState connection() {
        return connection;
    }

    Key key() {
        return key;
    }

    String type() {
        return type;
    }

    // The low-cardinality name of the subject, for metric tags
    String destination() {
        return destination;
    }

    String subject() {
        return subject;
    }

    String consumerGroup() {
        return consumerGroup;
    }

    String handlerName() {
        return handlerName;
    }

    Map<String, String> traceContext() {
        return traceContext;
    }

    void receivedBy(Map<String, String> spanContext) {
        traceContext = Map.copyOf(spanContext);
    }

    /**
     * Returns true the first time only, so the fate of a message is counted once.
     */
    boolean finish() {
        if (finished) {
            return false;
        }
        finished = true;
        return true;
    }

    /**
     * Identifies a message of one consumer. A redelivery has the same key as the delivery before it.
     *
     * @param stream   the stream the message is stored in
     * @param consumer the server-side consumer that delivers it
     * @param sequence the position of the message in the stream
     */
    record Key(String stream, String consumer, long sequence) {
    }
}
