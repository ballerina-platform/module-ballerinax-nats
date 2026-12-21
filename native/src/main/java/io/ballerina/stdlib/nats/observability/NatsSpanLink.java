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

import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A span link: the trace context it points to and the tags that identify what it points to. Every NATS call concerns
 * one message, so a span has one link at most.
 *
 * @since 3.4.0
 */
final class NatsSpanLink {

    private static final String TRACEPARENT = "traceparent";
    // Span links need Ballerina 2201.14.2 or later. On earlier runtimes they are skipped.
    private static final AtomicBoolean SUPPORTED = new AtomicBoolean(true);

    private final Map<String, String> traceContext;
    private final Map<String, String> attributes;

    NatsSpanLink(Map<String, String> traceContext, Map<String, String> attributes) {
        this.traceContext = Map.copyOf(traceContext);
        this.attributes = Map.copyOf(attributes);
    }

    void addTo(BSpan span) {
        if (spanId() != null) {
            addTo(link -> span.addLink(link.traceContext, link.attributes), SUPPORTED);
        }
    }

    void addTo(Consumer<NatsSpanLink> target, AtomicBoolean supported) {
        if (!supported.get()) {
            return;
        }
        try {
            target.accept(this);
        } catch (NoSuchMethodError e) {
            supported.set(false);
        }
    }

    // The span this link points to, as "<trace id>-<span id>", or null without a valid traceparent.
    String spanId() {
        String traceParent = traceContext.get(TRACEPARENT);
        if (traceParent == null) {
            return null;
        }
        String[] ids = traceParent.split("-");
        return ids.length > 2 ? ids[1] + "-" + ids[2] : null;
    }

    boolean pointsTo(Map<String, String> otherContext) {
        String spanId = spanId();
        return spanId != null && spanId.equals(new NatsSpanLink(otherContext, Map.of()).spanId());
    }
}
