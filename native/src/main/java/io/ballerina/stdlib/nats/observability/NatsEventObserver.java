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
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.nats.client.Connection;
import io.nats.client.Message;
import io.nats.client.impl.NatsJetStreamMetaData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.DIRECTION_INBOUND;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.DIRECTION_OUTBOUND;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.NONE;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OTHER_ERROR;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OUTCOME_FAILURE;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OUTCOME_RELEASED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OUTCOME_SKIPPED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.OUTCOME_SUCCESS;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.REASON_ACK_FAILED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.STAGE_PUBLISHED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.STAGE_RECEIVED;
import static io.ballerina.stdlib.nats.observability.NatsMetricsUtil.TYPE_CLIENT;

/**
 * Records what one NATS client or listener object does as {@code event_*} metrics. It is on when metrics or tracing
 * is on, because the identity tags it adds to the runtime's observer contexts are span tags too.
 *
 * @since 3.4.0
 */
public final class NatsEventObserver {

    public static final String NATIVE_DATA_KEY = "NatsEventObserver";

    private static final Logger log = LoggerFactory.getLogger(NatsEventObserver.class);

    private static final String DEFAULT_PORT = "4222";
    private static final String DEFAULT_INBOX_PREFIX = "_INBOX.";
    // The unique ids that NATS clients put in the reply subjects they generate
    private static final Pattern GENERATED_TOKEN =
            Pattern.compile("(?<![^.])(?=[A-Za-z]*[0-9])[0-9A-Za-z]{22}(?![^.])");
    // The path, the query and the fragment of a URL
    private static final Pattern AFTER_AUTHORITY = Pattern.compile("[/?#].*");
    private static final Pattern PORT = Pattern.compile("[0-9]+");
    // Replies to subjects the requesters choose, which are as many as they like
    private static final String REPLY_TEMPLATE = "reply";
    private static final NatsEventObserver DISABLED = new NatsEventObserver(false, TYPE_CLIENT, null, null);

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;
    private final String inboxPrefix;
    private final NatsConnectionState connectionState;

    NatsEventObserver(boolean enabled, String type, String server, String inboxPrefix) {
        this.enabled = enabled;
        this.type = type;
        String[] parsed = parseServer(server);
        this.serverAddress = parsed[0];
        this.serverPort = parsed[1];
        this.inboxPrefix = inboxPrefix == null || inboxPrefix.isEmpty() ? DEFAULT_INBOX_PREFIX : inboxPrefix;
        this.connectionState = new NatsConnectionState(type, serverAddress, serverPort);
    }

    // A JetStream client or listener, which uses the connection of the client it is created from
    NatsEventObserver(NatsEventObserver connectionOwner, String type) {
        this.enabled = connectionOwner.enabled;
        this.type = type;
        this.serverAddress = connectionOwner.serverAddress;
        this.serverPort = connectionOwner.serverPort;
        this.inboxPrefix = connectionOwner.inboxPrefix;
        this.connectionState = connectionOwner.connectionState;
    }

    /**
     * Creates the observer of an object that opens its own connection, and attaches it to the object.
     */
    public static NatsEventObserver attach(BObject object, String type, Object url, String inboxPrefix) {
        try {
            NatsEventObserver observer = new NatsEventObserver(
                    ObserveUtils.isMetricsEnabled() || ObserveUtils.isTracingEnabled(), type, firstServer(url),
                    inboxPrefix);
            if (observer.enabled) {
                observer.connectionState.register();
            }
            object.addNativeData(NATIVE_DATA_KEY, observer);
            return observer;
        } catch (Throwable t) {
            log.debug("Failed to observe a NATS connection", t);
            return of(null);
        }
    }

    /**
     * Creates the observer of a JetStream client or listener, and attaches it to the object.
     */
    public static void attachToJetStream(BObject object, String type, BObject natsClient) {
        object.addNativeData(NATIVE_DATA_KEY, new NatsEventObserver(of(natsClient), type));
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static NatsEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof NatsEventObserver natsObserver ? natsObserver : DISABLED;
    }

    boolean isEnabled() {
        return enabled;
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    int inflight() {
        return connectionState.inflight();
    }

    /**
     * Records that the connection is made, and follows it from now on.
     */
    public void connected(Connection connection) {
        if (!enabled) {
            return;
        }
        try {
            connection.addConnectionListener((source, event) -> connectionState.on(event));
            // The connection was made before the listener was added, and may already be lost again
            connectionState.link(() -> connection.getStatus() == Connection.Status.CONNECTED);
        } catch (Throwable t) {
            log.debug("Failed to follow a NATS connection", t);
        }
    }

    /**
     * Records the connection being closed, by any of the objects that share it.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            connectionState.closed();
        } catch (Throwable t) {
            log.debug("Failed to record a closed NATS connection", t);
        }
    }

    /**
     * Records that the connection is about to be drained. This comes before the drain, which first waits for the server
     * and only then returns, so that a close call in the meantime knows of it.
     *
     * @return whether to record the close when draining fails: the failure of a later drain does not end the first one
     */
    public boolean startDraining() {
        return !enabled || connectionState.startDraining();
    }

    /**
     * Returns whether the connection is being drained. A close call then only waits for a while, and may be
     * interrupted, but the end of the drain closes the connection. Until then handlers still settle messages.
     */
    public boolean isDraining() {
        return connectionState.isDraining();
    }

    /**
     * Records the connection being closed once it is drained. Until then handlers still run and settle messages.
     *
     * @param drained completes when the connection is drained and closed, or {@code null} when draining failed
     */
    public void closedAfter(CompletableFuture<Boolean> drained) {
        if (!enabled) {
            return;
        }
        if (drained == null) {
            closed();
        } else {
            drained.whenComplete((result, error) -> closed());
        }
    }

    /**
     * Records one message arriving.
     *
     * @param destination the subject subscribed to, which may have wildcards
     */
    public void received(String destination, String consumerGroup, int bytes) {
        if (!enabled) {
            return;
        }
        try {
            NatsMetricsUtil.reportEventStage(eventContext(destination, consumerGroup), STAGE_RECEIVED,
                    OUTCOME_SUCCESS, NONE, NONE);
            NatsMetricsUtil.reportBytesTransferred(context(destination), DIRECTION_INBOUND, bytes);
        } catch (Throwable t) {
            log.debug("Failed to record a received NATS message", t);
        }
    }

    /**
     * Records a received message the connector dropped without giving it to the application.
     */
    public void skipped(String destination, String consumerGroup, String reason) {
        if (!enabled) {
            return;
        }
        try {
            NatsMetricsUtil.reportEventStage(eventContext(destination, consumerGroup), STAGE_RECEIVED,
                    OUTCOME_SKIPPED, reason, NONE);
        } catch (Throwable t) {
            log.debug("Failed to record a skipped NATS message", t);
        }
    }

    /**
     * Records one JetStream message arriving, and tracks it until it is settled.
     *
     * @return the delivery to settle, or {@code null} when nothing is observed
     */
    public NatsDelivery delivered(Message message, String destination, String consumerGroup, String handlerName) {
        if (!enabled) {
            return null;
        }
        received(destination, consumerGroup, message.getData().length);
        try {
            NatsJetStreamMetaData metaData = message.metaData();
            NatsDelivery delivery = new NatsDelivery(connectionState, new NatsDelivery.Key(metaData.getStream(),
                    metaData.getConsumer(), metaData.streamSequence()), type, template(destination),
                    message.getSubject(), groupOf(consumerGroup), handlerName);
            connectionState.track(delivery);
            return delivery;
        } catch (Throwable t) {
            log.debug("Failed to track a JetStream message", t);
            return null;
        }
    }

    /**
     * Records the settlement of a JetStream message. When it failed, the message stays with the server.
     */
    public void settled(NatsDelivery delivery, String outcome, boolean failed) {
        if (!enabled || delivery == null) {
            return;
        }
        try {
            delivery.connection().settled(delivery, failed ? OUTCOME_RELEASED : outcome,
                    failed ? REASON_ACK_FAILED : NONE);
        } catch (Throwable t) {
            log.debug("Failed to record a JetStream settlement", t);
        }
    }

    /**
     * Records one message handed to the server, or the failure to do so.
     */
    public void published(String subject, boolean success, int bytes) {
        if (!enabled) {
            return;
        }
        try {
            NatsMetricsUtil.reportEventStage(eventContext(subject, NONE), STAGE_PUBLISHED,
                    success ? OUTCOME_SUCCESS : OUTCOME_FAILURE, NONE, NONE);
            if (success) {
                NatsMetricsUtil.reportBytesTransferred(context(subject), DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a published NATS message", t);
        }
    }

    /**
     * Records the reply to a request, or the failure to send it.
     */
    public void replied(String replyTo, boolean success, int bytes) {
        published(replyTemplate(replyTo), success, bytes);
    }

    /**
     * Records the binding of a payload to its Ballerina type.
     *
     * @param handlerName the handler the payload is for, or {@code none} for the reply to a client's request
     */
    public void bound(String destination, String handlerName, long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            NatsMetricsUtil.reportDatabindingDuration(context(destination), handlerName, errorType(error),
                    (System.nanoTime() - startNanos) / 1_000_000_000.0);
        } catch (Throwable t) {
            log.debug("Failed to record a NATS data binding", t);
        }
    }

    /**
     * Adds the standard identity tags to the runtime's observer context of a Ballerina call, so the runtime's
     * own metrics for it can be filtered like the {@code event_*} metrics.
     */
    void tagRuntimeContext(ObserverContext context, String destination) {
        if (!enabled || context == null) {
            return;
        }
        context.addTag(NatsEventObserverContext.TAG_MODULE, NatsMetricsUtil.MODULE_NATS);
        context.addTag(NatsEventObserverContext.TAG_PROTOCOL, NatsMetricsUtil.PROTOCOL_NATS);
        context.addTag(NatsEventObserverContext.TAG_TYPE, type);
        context.addTag(NatsEventObserverContext.TAG_DESTINATION_TEMPLATE, template(destination));
        String instanceUrl = NatsMetricsUtil.getInstanceUrl();
        if (instanceUrl != null) {
            context.addTag(NatsEventObserverContext.TAG_INSTANCE_URL, instanceUrl);
        }
    }

    /**
     * Adds the standard identity tags to the observer context of the client call that is running now.
     */
    public void tagRuntimeCall(Environment environment, String destination) {
        if (!enabled) {
            return;
        }
        try {
            tagRuntimeContext(ObserveUtils.getObserverContextOfCurrentFrame(environment), destination);
        } catch (Throwable t) {
            log.debug("Failed to tag a NATS client call", t);
        }
    }

    /**
     * Adds the standard identity tags to the observer context of the call that settles a JetStream message.
     */
    public void tagRuntimeCall(Environment environment, NatsDelivery delivery) {
        tagRuntimeCall(environment, delivery == null ? null : delivery.destination());
    }

    /**
     * Returns the {@code destination.template} of a subject. The reply subjects that clients generate have a unique
     * id in them, which is replaced, because each of them would be a series of its own.
     */
    String template(String subject) {
        if (subject == null || subject.isEmpty()) {
            return NONE;
        }
        if (subject.startsWith(inboxPrefix)) {
            return inboxPrefix + "*";
        }
        if (subject.startsWith(DEFAULT_INBOX_PREFIX)) {
            return DEFAULT_INBOX_PREFIX + "*";
        }
        return GENERATED_TOKEN.matcher(subject).replaceAll("*");
    }

    /**
     * Returns the {@code destination.template} of a reply. The requester chooses the subject, so it must not decide how
     * many series there are.
     */
    static String replyTemplate(String replyTo) {
        return replyTo.startsWith(DEFAULT_INBOX_PREFIX) ? DEFAULT_INBOX_PREFIX + "*" : REPLY_TEMPLATE;
    }

    private NatsEventObserverContext context(String destination) {
        return new NatsEventObserverContext(type, serverAddress, serverPort, template(destination));
    }

    private NatsEventObserverContext eventContext(String destination, String consumerGroup) {
        NatsEventObserverContext observerContext = context(destination);
        observerContext.addTag(NatsEventObserverContext.TAG_CONSUMER_GROUP, groupOf(consumerGroup));
        observerContext.addTag(NatsEventObserverContext.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    static String groupOf(String queueName) {
        return queueName == null || queueName.isEmpty() ? NONE : queueName;
    }

    /**
     * Returns the {@code error.type} tag value for a failure.
     */
    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        String name = error instanceof BError bError ? TypeUtils.getType(bError).getName()
                : error.getClass().getSimpleName();
        return name == null || name.isEmpty() ? OTHER_ERROR : name;
    }

    private static String firstServer(Object url) {
        if (url instanceof BArray urls) {
            return urls.size() == 0 ? null : urls.getBString(0).getValue();
        }
        return url == null ? null : url.toString();
    }

    // The first configured server, lower-cased and without credentials, so one server is always one series
    static String[] parseServer(String url) {
        if (url == null || url.isBlank()) {
            return new String[]{NONE, NONE};
        }
        String server = NatsObserverContext.withoutCredentials(url.split(",")[0].trim());
        int scheme = server.indexOf("://");
        if (scheme >= 0) {
            server = server.substring(scheme + 3);
        }
        server = AFTER_AUTHORITY.matcher(server).replaceFirst("");
        String host = server;
        String port = DEFAULT_PORT;
        int colon = server.lastIndexOf(':');
        // An IPv6 address has colons of its own, so its port only follows the closing bracket
        if (colon > 0 && (server.indexOf(':') == colon || server.charAt(colon - 1) == ']')) {
            host = server.substring(0, colon);
            // What is no port can be part of a password, in a URL that the NATS client does not accept
            String configured = server.substring(colon + 1);
            port = PORT.matcher(configured).matches() ? configured : NONE;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new String[]{host.toLowerCase(Locale.ROOT), port};
    }
}
