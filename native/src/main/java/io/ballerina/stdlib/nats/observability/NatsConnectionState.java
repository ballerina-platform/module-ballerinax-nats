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

import io.nats.client.ConnectionListener;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.INPROGRESS_INFLIGHT;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.NONE;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OUTCOME_RELEASED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.REASON_LOCK_LOST;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.STAGE_SETTLED;

/**
 * State of one NATS connection: whether it is up, and the JetStream messages received over it that are not settled.
 * A JetStream client or listener shares the connection, and so this state, with the {@code nats:Client} it is
 * created from. Closing one of them ends the connection for all.
 * <p>
 * Only what happens on this connection is known here. When the server delivers a message again to another member of a
 * queue group, the message stays in flight here until this connection is closed.
 *
 * @since 3.4.0
 */
final class NatsConnectionState {

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final String type;
    private final String serverAddress;
    private final String serverPort;

    private LinkState linkState = LinkState.NEW;
    private boolean draining = false;
    private final Map<NatsDelivery.Key, NatsDelivery> unsettled = new HashMap<>();

    NatsConnectionState(String type, String serverAddress, String serverPort) {
        this.type = type;
        this.serverAddress = serverAddress;
        this.serverPort = serverPort;
    }

    /**
     * Registers the link's series with 0, so a connection that is never made reads 0 instead of nothing.
     */
    void register() {
        NatsMetricsUtil.reportLinksActive(linkContext(), 0);
    }

    /**
     * Follows the connection events of the NATS client. A lost connection does not release the unsettled messages:
     * the server keeps the state of the consumer, so they can still be acknowledged after a reconnect, and are not
     * delivered again before their time to acknowledge is over. A redelivery releases the delivery before it.
     */
    void on(ConnectionListener.Events event) {
        if (event == ConnectionListener.Events.CONNECTED || event == ConnectionListener.Events.RECONNECTED) {
            link(true);
        } else if (event == ConnectionListener.Events.DISCONNECTED) {
            link(false);
        } else if (event == ConnectionListener.Events.CLOSED) {
            closed();
        }
    }

    /**
     * Reads whether the connection is up and records it. A connection event that comes in between has to wait, so it is
     * recorded after the status it changes.
     */
    synchronized void link(BooleanSupplier up) {
        link(up.getAsBoolean());
    }

    synchronized void link(boolean up) {
        if (linkState == LinkState.CLOSED) {
            return;
        }
        if (up && linkState != LinkState.UP) {
            linkState = LinkState.UP;
            NatsMetricsUtil.reportLinksActive(linkContext(), 1);
        } else if (!up && linkState == LinkState.UP) {
            linkState = LinkState.DOWN;
            NatsMetricsUtil.reportLinksActive(linkContext(), -1);
        }
    }

    /**
     * Records that the connection is about to be drained. The end of the drain closes it.
     *
     * @return whether this is the first drain, whose failure closes the connection
     */
    synchronized boolean startDraining() {
        boolean first = !draining;
        draining = true;
        return first;
    }

    synchronized boolean isDraining() {
        return draining && linkState != LinkState.CLOSED;
    }

    /**
     * Records the end of the connection. The unsettled messages stay with the server.
     */
    synchronized void closed() {
        if (linkState == LinkState.CLOSED) {
            return;
        }
        link(false);
        linkState = LinkState.CLOSED;
        for (NatsDelivery delivery : unsettled.values()) {
            delivery.finish();
            reportInflight(delivery, -1);
            countSettled(delivery, OUTCOME_RELEASED, NONE);
        }
        unsettled.clear();
    }

    /**
     * Tracks a message until it is settled. Past the limit a message is not tracked, but its settlement still counts.
     */
    synchronized void track(NatsDelivery delivery) {
        if (linkState == LinkState.CLOSED) {
            return;
        }
        NatsDelivery previous = unsettled.remove(delivery.key());
        if (previous != null) {
            // Delivered again, so the time to acknowledge the delivery before it is over
            previous.finish();
            reportInflight(previous, -1);
            countSettled(previous, OUTCOME_RELEASED, REASON_LOCK_LOST);
        }
        if (unsettled.size() < NatsObservabilityConstants.MAX_TRACKED_MESSAGES) {
            unsettled.put(delivery.key(), delivery);
            reportInflight(delivery, 1);
        }
    }

    /**
     * Counts the settlement of a message, unless its fate is already counted.
     */
    synchronized void settled(NatsDelivery delivery, String outcome, String reason) {
        if (!delivery.finish()) {
            return;
        }
        if (unsettled.remove(delivery.key(), delivery)) {
            reportInflight(delivery, -1);
        }
        countSettled(delivery, outcome, reason);
    }

    synchronized int inflight() {
        return unsettled.size();
    }

    private void countSettled(NatsDelivery delivery, String outcome, String reason) {
        NatsMetricsUtil.reportEventStage(deliveryContext(delivery), STAGE_SETTLED, outcome, reason,
                delivery.handlerName());
    }

    private void reportInflight(NatsDelivery delivery, int delta) {
        NatsMetricsUtil.reportInProgress(deliveryContext(delivery), INPROGRESS_INFLIGHT, delta);
    }

    private NatsEventObserverContext linkContext() {
        return new NatsEventObserverContext(type, serverAddress, serverPort);
    }

    private NatsEventObserverContext deliveryContext(NatsDelivery delivery) {
        NatsEventObserverContext context = new NatsEventObserverContext(delivery.type(), serverAddress, serverPort,
                delivery.destination());
        context.addTag(NatsEventObserverContext.TAG_CONSUMER_GROUP, delivery.consumerGroup());
        context.addTag(NatsEventObserverContext.TAG_DESTINATION_PARTITION, NONE);
        return context;
    }
}
