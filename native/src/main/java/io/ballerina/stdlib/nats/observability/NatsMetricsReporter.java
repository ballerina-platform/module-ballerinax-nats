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

import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.MetricRegistry;
import io.nats.client.Connection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Providing metrics functionality to NATS.
 *
 * @since 1.1.0
 */
public class NatsMetricsReporter {

    private static final MetricRegistry metricRegistry = DefaultMetricRegistry.getInstance();
    private static final Logger log = LoggerFactory.getLogger(NatsMetricsReporter.class);
    private final Connection connection;
    private volatile String lastConnectedUrl;
    // The URL the connection was counted with, until it is closed. The NATS client may move to another server.
    private final AtomicReference<String> publisherUrl = new AtomicReference<>();

    public NatsMetricsReporter(Connection connection) {
        this.connection = connection;
        this.lastConnectedUrl = connection.getConnectedUrl();
    }

    /**
     * Reports a new producer connection.
     */
    public void reportNewClient() {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        String url = connectedUrl();
        if (!publisherUrl.compareAndSet(null, url)) {
            return;
        }
        incrementGauge(
                new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, url),
                NatsObservabilityConstants.METRIC_PUBLISHERS[0],
                NatsObservabilityConstants.METRIC_PUBLISHERS[1]);

    }

    /**
     * Reports a producer disconnection. Only the first one of a connection counts.
     */
    public void reportClientClose() {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        String url = publisherUrl.getAndSet(null);
        if (url == null) {
            return;
        }
        decrementGauge(
                new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, url),
                NatsObservabilityConstants.METRIC_PUBLISHERS[0],
                NatsObservabilityConstants.METRIC_PUBLISHERS[1]);

    }

    /**
     * Reports a producer disconnection once the connection is drained, like {@link NatsEventObserver#closedAfter}.
     *
     * @param drained completes when the connection is drained and closed, or {@code null} when draining failed
     */
    public void reportClientCloseAfter(CompletableFuture<Boolean> drained) {
        if (drained == null) {
            reportClientClose();
        } else {
            drained.whenComplete((result, error) -> reportClientClose());
        }
    }

    /**
     * Reports a message being published by a NATS producer.
     *
     * @param subject Subject the message is published to.
     * @param size    Size in bytes of the message.
     */
    public void reportPublish(String subject, int size) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        reportPublish(new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, connectedUrl(),
                                              subject), size);
    }

    /**
     * Reports a message being successfully received and handled.
     *
     * @param subject Subject the message is received to.
     */
    public void reportDelivery(String subject) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        incrementCounter(
                new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, connectedUrl(),
                                        subject),
                NatsObservabilityConstants.METRIC_DELIVERED[0],
                NatsObservabilityConstants.METRIC_DELIVERED[1]);

    }

    /**
     * Reports a request by a NATS producer.
     *
     * @param subject Subject the request message is published to.
     * @param size    Size in bytes of the request message.
     */
    public void reportRequest(String subject, int size) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        NatsObserverContext observerContext = new NatsObserverContext(
                NatsObservabilityConstants.CONTEXT_PRODUCER, connectedUrl(), subject);
        incrementCounter(observerContext,
                         NatsObservabilityConstants.METRIC_REQUEST[0],
                         NatsObservabilityConstants.METRIC_REQUEST[1]);
        //Since a request also includes a message being published, that metric must be reported as well.
        reportPublish(observerContext, size);
    }

    /**
     * Reports a response received by a NATS producer after a request is published.
     *
     * @param subject Subject of the request message from which the response was derived.
     */
    public void reportResponse(String subject) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        incrementCounter(
                new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, connectedUrl(),
                                        subject),
                NatsObservabilityConstants.METRIC_RESPONSE[0],
                NatsObservabilityConstants.METRIC_RESPONSE[1]);
    }

    /**
     * Reports a consumer subscribing to a subject.
     *
     * @param url     URL of the NATS server that the consumer is connected to.
     * @param subject Subject that the consumer subscribes to.
     */
    public static void reportSubscription(String url, String subject) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        NatsObserverContext observerContext = new NatsObserverContext(
                NatsObservabilityConstants.CONTEXT_PRODUCER, url, subject);
        incrementGauge(observerContext, NatsObservabilityConstants.METRIC_SUBSCRIPTION[0],
                       NatsObservabilityConstants.METRIC_SUBSCRIPTION[1]);
    }

    /**
     * Reports a consumer unsubscribing from a subject.
     *
     * @param subject Subject that the consumer unsubscribes from.
     */
    public void reportUnsubscription(String subject) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        decrementGauge(
                new NatsObserverContext(NatsObservabilityConstants.CONTEXT_PRODUCER, connectedUrl(),
                                        subject),
                NatsObservabilityConstants.METRIC_SUBSCRIPTION[0],
                NatsObservabilityConstants.METRIC_SUBSCRIPTION[1]);
    }

    /**
     * Reports a consumer unsubscribing from multiple subjects.
     *
     * @param subjects Subjects that the consumer unsubscribes from.
     */
    public void reportBulkUnsubscription(ArrayList<String> subjects) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        for (String subject : subjects) {
            this.reportUnsubscription(subject);
        }

    }

    /**
     * Reports a consumer consuming a message.
     *
     * @param subject Subject that the consumer receives the message from.
     * @param size    Size of the message in bytes.
     */
    public void reportConsume(String subject, int size) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        reportConsume(new NatsObserverContext(NatsObservabilityConstants.CONTEXT_CONSUMER, connectedUrl(),
                                              subject), size);
    }

    /**
     * Reports an error generated by a producer.
     *
     * @param subject   Subject that the producer is subscribed to.
     * @param errorType type of the error.
     */
    public void reportProducerError(String subject, String errorType) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        reportError(subject, NatsObservabilityConstants.CONTEXT_PRODUCER, errorType);
    }

    /**
     * Reports an error generated by a consumer.
     *
     * @param subject   Subject that the consumer is subscribed to.
     * @param errorType type of the error.
     */
    public void reportConsumerError(String subject, String errorType) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        this.reportError(subject, NatsObservabilityConstants.CONTEXT_CONSUMER, errorType);
    }

    private static void reportPublish(NatsObserverContext observerContext, int size) {
        incrementCounter(observerContext, NatsObservabilityConstants.METRIC_PUBLISHED[0],
                         NatsObservabilityConstants.METRIC_PUBLISHED[1]);
        incrementCounter(observerContext, NatsObservabilityConstants.METRIC_PUBLISHED_SIZE[0],
                         NatsObservabilityConstants.METRIC_PUBLISHED_SIZE[1], size);
    }

    private static void reportConsume(NatsObserverContext observerContext, int size) {
        incrementCounter(observerContext, NatsObservabilityConstants.METRIC_CONSUMED[0],
                         NatsObservabilityConstants.METRIC_CONSUMED[1]);
        incrementCounter(observerContext, NatsObservabilityConstants.METRIC_CONSUMED_SIZE[0],
                         NatsObservabilityConstants.METRIC_CONSUMED_SIZE[1], size);
    }

    public void reportError(String subject, String context, String errorType) {
        NatsObserverContext observerContext = new NatsObserverContext(context, connectedUrl(), subject);
        observerContext.addTag(NatsObservabilityConstants.TAG_ERROR_TYPE, errorType);
        incrementCounter(observerContext, NatsObservabilityConstants.METRIC_ERRORS[0],
                         NatsObservabilityConstants.METRIC_ERRORS[1]);
    }

    private static void incrementCounter(NatsObserverContext observerContext, String name, String desc) {
        incrementCounter(observerContext, name, desc, 1);
    }

    private static void incrementCounter(NatsObserverContext observerContext, String name, String desc, int amount) {
        if (metricRegistry == null) {
            return;
        }
        try {
            metricRegistry.counter(new MetricId(
                    NatsObservabilityConstants.CONNECTOR_NAME + "_" + name, desc, observerContext.getAllTags()))
                    .increment(amount);
        } catch (Throwable t) {
            log.debug("Failed to report a NATS metric", t);
        }
    }

    private static void incrementGauge(NatsObserverContext observerContext, String name, String desc) {
        if (metricRegistry == null) {
            return;
        }
        try {
            metricRegistry.gauge(new MetricId(
                    NatsObservabilityConstants.CONNECTOR_NAME + "_" + name, desc, observerContext.getAllTags()))
                    .increment();
        } catch (Throwable t) {
            log.debug("Failed to report a NATS metric", t);
        }
    }

    private static void decrementGauge(NatsObserverContext observerContext, String name, String desc) {
        if (metricRegistry == null) {
            return;
        }
        try {
            metricRegistry.gauge(new MetricId(
                    NatsObservabilityConstants.CONNECTOR_NAME + "_" + name, desc, observerContext.getAllTags()))
                    .decrement();
        } catch (Throwable t) {
            log.debug("Failed to report a NATS metric", t);
        }
    }

    // The NATS client has no URL once the connection is closed, and the close is reported after it
    private String connectedUrl() {
        String url = connection.getConnectedUrl();
        if (url != null) {
            lastConnectedUrl = url;
        }
        return lastConnectedUrl;
    }
}
