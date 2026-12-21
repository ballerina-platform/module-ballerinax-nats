/*
 * Copyright (c) 2019, WSO2 Inc. (http://www.wso2.org) All Rights Reserved.
 *
 * WSO2 Inc. licenses this file to you under the Apache License,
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
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.Utils;
import io.nats.client.Connection;
import io.nats.client.Message;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsJetStreamMetaData;
import io.opentelemetry.api.trace.StatusCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Providing tracing functionality to NATS.
 *
 * @since 1.1.0
 */
public class NatsTracingUtil {

    private static final Logger log = LoggerFactory.getLogger(NatsTracingUtil.class);

    private static final String TRACEPARENT = "traceparent";
    private static final List<String> TRACE_HEADERS = List.of(TRACEPARENT, "tracestate", "baggage");
    private static final String MESSAGE_ID_HEADER = "Nats-Msg-Id";
    private static final String OBJECT_LISTENER = "Listener";
    private static final String ACTION_REPLY = "reply";

    /**
     * Adds the server URL and the subject to the span of the client call that is running now.
     */
    public static void traceResourceInvocation(Environment environment, BObject clientObj, String subject) {
        try {
            ObserverContext observerContext = observedContext(environment);
            if (observerContext != null) {
                Connection connection = (Connection) clientObj.getNativeData(Constants.NATS_CONNECTION);
                NatsObserverContext.addServerTags(observerContext, connection.getConnectedUrl(), subject);
            }
        } catch (Throwable t) {
            log.debug("Failed to tag a NATS client call", t);
        }
    }

    /**
     * Tags the span of the publishing call, and returns the headers that carry its trace context to the receiver.
     * The Ballerina message has no headers of its own, so there are none to keep.
     *
     * @return the headers, or {@code null} when there is no trace context or the message has no room for it
     */
    public static Headers injectTraceContext(Environment environment, NatsEventObserver observer,
                                             Connection connection, String subject, int size) {
        try {
            BSpan span = spanOf(observedContext(environment));
            if (span == null) {
                return null;
            }
            span.addTags(publishTags(observer, subject, size));
            return traceHeaders(span, connection, size);
        } catch (Throwable t) {
            log.debug("Failed to inject the trace context into a NATS message", t);
            return null;
        }
    }

    /**
     * Adds the position a JetStream message got in its stream to the span of the publishing call.
     */
    public static void tagPublished(Environment environment, PublishAck ack) {
        try {
            BSpan span = spanOf(observedContext(environment));
            if (span != null) {
                span.addTag(NatsEventObserverContext.TAG_EVENT_POSITION, String.valueOf(ack.getSeqno()));
            }
        } catch (Throwable t) {
            log.debug("Failed to tag a JetStream publish span", t);
        }
    }

    /**
     * Links the span of a request to the span that published the reply.
     */
    public static void traceReply(Environment environment, Message reply) {
        try {
            BSpan span = spanOf(observedContext(environment));
            if (span != null) {
                linkToPublisher(span, reply);
            }
        } catch (Throwable t) {
            log.debug("Failed to trace the reply to a NATS request", t);
        }
    }

    /**
     * Tags the span of the client call that consumed a message, and links it to the span that published the message.
     *
     * @param delivery the message to settle, or {@code null} when it is not tracked
     */
    public static void traceConsume(Environment environment, NatsEventObserver observer, Message message,
                                    String destination, NatsDelivery delivery) {
        try {
            BSpan span = spanOf(observedContext(environment));
            if (span == null) {
                return;
            }
            span.addTags(messageTags(observer, message, destination, null));
            linkToPublisher(span, message);
            if (delivery != null) {
                delivery.receivedBy(span.extractContextAsHttpHeaders());
            }
        } catch (Throwable t) {
            log.debug("Failed to trace a consumed JetStream message", t);
        }
    }

    /**
     * Creates the observer context of a handler run.
     *
     * @param delivery the message to settle, or {@code null} when there is nothing to settle
     * @return the context, or {@code null} when nothing is observed
     */
    public static ObserverContext handlerContext(NatsEventObserver observer, String url, Message message,
                                                 String destination, String consumerGroup, String handlerName,
                                                 NatsDelivery delivery) {
        if (!observer.isEnabled()) {
            return null;
        }
        try {
            // Without tracing there is no span to tag, and the context only carries the tags of the runtime's metrics
            ObserverContext observerContext = new ObserverContext();
            if (ObserveUtils.isTracingEnabled()) {
                Map<String, String> tags = messageTags(observer, message, destination, consumerGroup);
                tags.put(NatsEventObserverContext.TAG_HANDLER_NAME, handlerName);
                observerContext = new NatsDeliveryObserverContext(url, message.getSubject(),
                        traceHeadersOf(message.getHeaders()), tags, delivery);
            }
            observer.tagRuntimeContext(observerContext, destination);
            return observerContext;
        } catch (Throwable t) {
            log.debug("Failed to create the observer context of a NATS handler", t);
            return null;
        }
    }

    /**
     * Tags the span of an {@code ack}, {@code nak} or {@code inProgress} call, and links it to the span that received
     * the message.
     *
     * @param outcome what the call decided for the message, or {@code null} when it only asks for more time
     */
    public static void traceSettlement(Environment environment, NatsEventObserver observer, NatsDelivery delivery,
                                       String outcome, boolean failed) {
        if (delivery == null) {
            return;
        }
        try {
            ObserverContext observerContext = observedContext(environment);
            BSpan span = spanOf(observerContext);
            if (span == null) {
                return;
            }
            span.addTags(settlementTags(observer, delivery, outcome, failed));
            NatsSpanLink link = new NatsSpanLink(delivery.traceContext(),
                    Map.of(NatsEventObserverContext.TAG_DESTINATION_NAME, delivery.subject()));
            // No link to the handler the call is made from: it is already the parent
            BSpan parentSpan = spanOf(observerContext.getParent());
            if (parentSpan == null || !link.pointsTo(parentSpan.extractContextAsHttpHeaders())) {
                link.addTo(span);
            }
        } catch (Throwable t) {
            log.debug("Failed to trace a JetStream settlement", t);
        }
    }

    /**
     * Starts the span of the reply a listener sends with the value {@code onRequest} returned.
     *
     * @return the span, or {@code null} when the handler run has none
     */
    public static BSpan startReplySpan(ObserverContext handlerContext, NatsEventObserver observer, String replyTo,
                                       int size) {
        BSpan handlerSpan = ObserveUtils.isTracingEnabled() ? spanOf(handlerContext) : null;
        if (handlerSpan == null) {
            return null;
        }
        try {
            String serviceName = handlerContext.getServiceName();
            BSpan span = BSpan.start(handlerSpan, serviceName != null ? serviceName : NatsMetricsUtil.MODULE_NATS,
                    operationName(OBJECT_LISTENER, ACTION_REPLY), true);
            tagReply(span, observer, replyTo, size);
            return span;
        } catch (Throwable t) {
            log.debug("Failed to start the span of a NATS reply", t);
            return null;
        }
    }

    // A span that cannot be tagged is still returned, because it has to be finished
    private static void tagReply(BSpan span, NatsEventObserver observer, String replyTo, int size) {
        try {
            Map<String, String> tags = publishTags(observer, replyTo, size);
            tags.put(NatsEventObserverContext.TAG_DESTINATION_TEMPLATE, NatsEventObserver.replyTemplate(replyTo));
            span.addTags(tags);
        } catch (Throwable t) {
            log.debug("Failed to tag the span of a NATS reply", t);
        }
    }

    /**
     * Returns the headers that carry the trace context of a span, or {@code null} when they cannot be sent.
     */
    public static Headers traceHeaders(BSpan span, Connection connection, int size) {
        if (span == null) {
            return null;
        }
        try {
            return traceHeaders(span.extractContextAsHttpHeaders(), connection.getServerInfo().isHeadersSupported(),
                    connection.getMaxPayload(), size);
        } catch (Throwable t) {
            log.debug("Failed to create the trace headers of a NATS message", t);
            return null;
        }
    }

    // The server counts the headers as payload, and closes the connection of a client that exceeds the limit. So a
    // message without room for the headers is sent without them, as is every message to a server without headers.
    static Headers traceHeaders(Map<String, String> traceContext, boolean supported, long maxPayload, int size) {
        if (!supported || !traceContext.containsKey(TRACEPARENT)) {
            return null;
        }
        Headers headers = new Headers();
        traceContext.forEach((key, value) -> headers.put(key, value));
        return maxPayload > 0 && (long) size + headers.serializedLength() > maxPayload ? null : headers;
    }

    public static void finishSpan(BSpan span, boolean failed) {
        if (span == null) {
            return;
        }
        if (failed) {
            tagError(span);
        }
        try {
            span.finishSpan();
        } catch (Throwable t) {
            log.debug("Failed to finish a NATS span", t);
        }
    }

    private static void tagError(BSpan span) {
        try {
            span.addTag(ObservabilityConstants.TAG_KEY_ERROR, ObservabilityConstants.TAG_TRUE_VALUE);
            span.setStatus(StatusCode.ERROR);
        } catch (Throwable t) {
            log.debug("Failed to mark a NATS span as failed", t);
        }
    }

    // Named like the spans the runtime starts for the module's calls: <org>/<module>/<object>:<action>.
    static String operationName(String objectName, String action) {
        Module module = Utils.getModule();
        String prefix = module == null ? Constants.ORG_NAME + "/" + Constants.NATS
                : module.getOrg() + "/" + module.getName();
        return prefix + "/" + objectName + ":" + action;
    }

    // The trace context a received message carries; empty when it has no traceparent.
    static Map<String, String> traceHeadersOf(Headers headers) {
        Map<String, String> traceContext = new HashMap<>();
        if (headers == null || headers.getFirst(TRACEPARENT) == null) {
            return traceContext;
        }
        for (String key : TRACE_HEADERS) {
            String value = headers.getFirst(key);
            if (value != null) {
                traceContext.put(key, value);
            }
        }
        return traceContext;
    }

    static Map<String, String> publishTags(NatsEventObserver observer, String subject, int size) {
        Map<String, String> tags = eventSpanTags(observer, subject, subject);
        tags.put(NatsEventObserverContext.TAG_EVENT_SIZE, String.valueOf(size));
        return tags;
    }

    static Map<String, String> messageTags(NatsEventObserver observer, Message message, String destination,
                                           String consumerGroup) {
        Map<String, String> tags = eventSpanTags(observer, destination, message.getSubject());
        tags.put(NatsEventObserverContext.TAG_CONSUMER_GROUP, NatsEventObserver.groupOf(consumerGroup));
        tags.put(NatsEventObserverContext.TAG_EVENT_SIZE, String.valueOf(message.getData().length));
        Headers headers = message.getHeaders();
        String messageId = headers == null ? null : headers.getFirst(MESSAGE_ID_HEADER);
        if (messageId != null) {
            tags.put(NatsEventObserverContext.TAG_EVENT_ID, messageId);
        }
        if (message.isJetStream()) {
            NatsJetStreamMetaData metaData = message.metaData();
            tags.put(NatsEventObserverContext.TAG_EVENT_POSITION, String.valueOf(metaData.streamSequence()));
            tags.put(NatsEventObserverContext.TAG_EVENT_CREATED,
                    String.valueOf(metaData.timestamp().toInstant().toEpochMilli()));
            tags.put(NatsEventObserverContext.TAG_EVENT_REDELIVERY_COUNT,
                    String.valueOf(metaData.deliveredCount() - 1));
        }
        return tags;
    }

    static Map<String, String> settlementTags(NatsEventObserver observer, NatsDelivery delivery, String outcome,
                                              boolean failed) {
        Map<String, String> tags = eventSpanTags(observer, delivery.destination(), delivery.subject());
        tags.put(NatsEventObserverContext.TAG_CONSUMER_GROUP, delivery.consumerGroup());
        tags.put(NatsEventObserverContext.TAG_EVENT_POSITION, String.valueOf(delivery.key().sequence()));
        if (outcome == null) {
            return tags;
        }
        tags.put(NatsEventObserverContext.TAG_EVENT_STAGE, NatsMetricsUtil.STAGE_SETTLED);
        if (!failed) {
            tags.put(NatsEventObserverContext.TAG_EVENT_OUTCOME, outcome);
        } else {
            tags.put(NatsEventObserverContext.TAG_EVENT_OUTCOME, NatsMetricsUtil.OUTCOME_RELEASED);
            tags.put(NatsEventObserverContext.TAG_EVENT_OUTCOME_REASON, NatsMetricsUtil.REASON_ACK_FAILED);
        }
        return tags;
    }

    private static Map<String, String> eventSpanTags(NatsEventObserver observer, String destination,
                                                     String subject) {
        Map<String, String> tags = new HashMap<>();
        tags.put(NatsEventObserverContext.TAG_MODULE, NatsMetricsUtil.MODULE_NATS);
        tags.put(NatsEventObserverContext.TAG_PROTOCOL, NatsMetricsUtil.PROTOCOL_NATS);
        tags.put(NatsEventObserverContext.TAG_TYPE, observer.getType());
        tags.put(NatsEventObserverContext.TAG_DESTINATION_TEMPLATE, observer.template(destination));
        tags.put(NatsEventObserverContext.TAG_DESTINATION_NAME, subject);
        tags.put(NatsEventObserverContext.TAG_DESTINATION_KIND, NatsMetricsUtil.DESTINATION_KIND_SUBJECT);
        tags.put(NatsEventObserverContext.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(NatsEventObserverContext.TAG_SERVER_PORT, observer.getServerPort());
        tags.put(NatsEventObserverContext.TAG_EVENT_TYPE, NatsMetricsUtil.EVENT_TYPE_MESSAGE);
        return tags;
    }

    private static void linkToPublisher(BSpan span, Message message) {
        new NatsSpanLink(traceHeadersOf(message.getHeaders()),
                Map.of(NatsEventObserverContext.TAG_DESTINATION_NAME, message.getSubject())).addTo(span);
    }

    // Null when tracing is off or the call is not observed. A new context is not created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static ObserverContext observedContext(Environment environment) {
        return ObserveUtils.isTracingEnabled() ? ObserveUtils.getObserverContextOfCurrentFrame(environment) : null;
    }

    private static BSpan spanOf(ObserverContext observerContext) {
        return observerContext == null ? null : observerContext.getSpan();
    }

    private NatsTracingUtil() {
    }
}
