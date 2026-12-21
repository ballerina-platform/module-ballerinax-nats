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

import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.StatisticConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;

/**
 * Reports the {@code event_*} metrics, which every event connector publishes under the same names and tags. The
 * {@code nats_*} metrics are reported by {@link NatsMetricsReporter}.
 *
 * @since 3.4.0
 */
public final class NatsMetricsUtil {

    private static final Logger log = LoggerFactory.getLogger(NatsMetricsUtil.class);

    // No module prefix: the module is a tag, so one query spans every event connector
    private static final String[] METRIC_EVENTS = {
            "event_total", "Events finishing each stage of their lifecycle"};
    private static final String[] METRIC_EVENT_BYTES_TRANSFERRED = {
            "event_bytes_transferred_total", "Total payload bytes moved"};
    private static final String[] METRIC_DATABINDING_DURATION = {
            "event_databinding_duration_seconds", "Time taken to bind received payloads to the handler's type"};
    private static final String[] METRIC_INPROGRESS = {
            "event_inprogress", "Events taken from the source but not yet finished"};
    private static final String[] METRIC_LINKS_ACTIVE = {
            "event_links_active", "Links to the NATS server that are currently up"};

    private static final StatisticConfig DURATION_STATISTIC_CONFIG = StatisticConfig.builder()
            .percentiles(0.5, 0.75, 0.9, 0.95, 0.99)
            .expiry(Duration.ofMinutes(5))
            .buckets(10)
            .build();
    // A gauge built with no statistic config is emitted as one series; the default config emits twelve
    private static final StatisticConfig[] NO_STATISTICS = new StatisticConfig[0];

    // Tag value for a key that does not apply, so every series of a metric has the same keys
    public static final String NONE = "none";
    static final String OTHER_ERROR = "_OTHER";

    static final String MODULE_NATS = "nats";
    static final String PROTOCOL_NATS = "nats";
    public static final String TYPE_CLIENT = "client";
    public static final String TYPE_LISTENER = "listener";
    static final String DESTINATION_KIND_SUBJECT = "subject";
    static final String EVENT_TYPE_MESSAGE = "message";

    static final String DIRECTION_INBOUND = "inbound";
    static final String DIRECTION_OUTBOUND = "outbound";

    static final String STAGE_RECEIVED = "received";
    static final String STAGE_PUBLISHED = "published";
    static final String STAGE_SETTLED = "settled";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILURE = "failure";
    static final String OUTCOME_SKIPPED = "skipped";
    public static final String OUTCOME_ACCEPTED = "accepted";
    public static final String OUTCOME_RELEASED = "released";

    public static final String REASON_VALIDATION_FAILED = "validation_failed";
    public static final String REASON_NO_HANDLER_MATCHED = "no_handler_matched";
    static final String REASON_ACK_FAILED = "ack_failed";
    static final String REASON_LOCK_LOST = "lock_lost";

    static final String INPROGRESS_INFLIGHT = "inflight";
    static final String LINK_CONNECTION = "connection";

    // Resolved once, on first use, and safely published by class initialisation
    private static final class InstanceUrlHolder {
        static final String VALUE = resolve();

        private static String resolve() {
            try {
                return InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException e) {
                return null;
            }
        }
    }

    static String getInstanceUrl() {
        return InstanceUrlHolder.VALUE;
    }

    /**
     * Reports one event finishing a lifecycle stage on {@code event_total}.
     */
    static void reportEventStage(NatsEventObserverContext observerContext, String stage, String outcome,
                                 String reason, String handlerName) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(NatsEventObserverContext.TAG_EVENT_STAGE, stage);
            observerContext.addTag(NatsEventObserverContext.TAG_EVENT_OUTCOME, outcome);
            observerContext.addTag(NatsEventObserverContext.TAG_EVENT_OUTCOME_REASON, reason);
            observerContext.addTag(NatsEventObserverContext.TAG_HANDLER_NAME, handlerName);
            observerContext.addTag(NatsEventObserverContext.TAG_EVENT_TYPE, EVENT_TYPE_MESSAGE);
            // NATS has no bulk-load phase
            observerContext.addTag(NatsEventObserverContext.TAG_EVENT_BACKFILL, NONE);
            DefaultMetricRegistry.getInstance().counter(new MetricId(METRIC_EVENTS[0], METRIC_EVENTS[1],
                    observerContext.getAllTags())).increment();
        } catch (Throwable t) {
            log.debug("Failed to report event stage metric", t);
        }
    }

    /**
     * Reports payload bytes moved on {@code event_bytes_transferred_total}.
     */
    static void reportBytesTransferred(NatsEventObserverContext observerContext, String direction, long bytes) {
        if (!ObserveUtils.isMetricsEnabled() || bytes <= 0) {
            return;
        }
        try {
            observerContext.addTag(NatsEventObserverContext.TAG_DIRECTION, direction);
            DefaultMetricRegistry.getInstance().counter(new MetricId(METRIC_EVENT_BYTES_TRANSFERRED[0],
                    METRIC_EVENT_BYTES_TRANSFERRED[1], observerContext.getAllTags())).increment(bytes);
        } catch (Throwable t) {
            log.debug("Failed to report bytes transferred metric", t);
        }
    }

    /**
     * Reports the time taken to bind a received payload to its Ballerina type.
     */
    static void reportDatabindingDuration(NatsEventObserverContext observerContext, String handlerName,
                                          String errorType, double durationSecs) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(NatsEventObserverContext.TAG_HANDLER_NAME, handlerName);
            observerContext.addTag(NatsEventObserverContext.TAG_ERROR_TYPE, errorType);
            DefaultMetricRegistry.getInstance().gauge(new MetricId(METRIC_DATABINDING_DURATION[0],
                    METRIC_DATABINDING_DURATION[1], observerContext.getAllTags()), DURATION_STATISTIC_CONFIG)
                    .setValue(durationSecs);
        } catch (Throwable t) {
            log.debug("Failed to report databinding duration metric", t);
        }
    }

    /**
     * Changes {@code event_links_active} by {@code delta}. 0 registers the series, so a client that never
     * connects reads 0.
     */
    static void reportLinksActive(NatsEventObserverContext observerContext, int delta) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(NatsEventObserverContext.TAG_LINK_KIND, LINK_CONNECTION);
            // A connection is to the server, not to one subject
            observerContext.addTag(NatsEventObserverContext.TAG_DESTINATION_TEMPLATE, NONE);
            changeGauge(METRIC_LINKS_ACTIVE, observerContext, delta);
        } catch (Throwable t) {
            log.debug("Failed to report links active metric", t);
        }
    }

    /**
     * Changes the {@code event_inprogress} series of one subject by {@code delta}. It is changed and not set,
     * because connections that consume the same subject share the series.
     */
    static void reportInProgress(NatsEventObserverContext observerContext, String inprogressKind, int delta) {
        if (!ObserveUtils.isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(NatsEventObserverContext.TAG_INPROGRESS_KIND, inprogressKind);
            changeGauge(METRIC_INPROGRESS, observerContext, delta);
        } catch (Throwable t) {
            log.debug("Failed to report in-progress metric", t);
        }
    }

    private static void changeGauge(String[] metric, NatsEventObserverContext observerContext, int delta) {
        Gauge gauge = DefaultMetricRegistry.getInstance().gauge(new MetricId(metric[0], metric[1],
                observerContext.getAllTags()), NO_STATISTICS);
        if (delta > 0) {
            gauge.increment(delta);
        } else if (delta < 0) {
            gauge.decrement(-delta);
        }
    }

    private NatsMetricsUtil() {
    }
}
