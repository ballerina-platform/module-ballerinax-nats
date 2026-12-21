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

import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.tracer.BSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Observer context of one handler run. It makes the handler span a child of the span that published the message, and
 * tags the span with the message once the runtime has started it.
 *
 * @since 3.4.0
 */
final class NatsDeliveryObserverContext extends NatsObserverContext {

    private static final Logger log = LoggerFactory.getLogger(NatsDeliveryObserverContext.class);

    private final Map<String, String> spanTags;
    private final NatsDelivery delivery;

    // delivery is the message to settle, or null when there is nothing to settle
    NatsDeliveryObserverContext(String url, String subject, Map<String, String> publisherContext,
                                Map<String, String> spanTags, NatsDelivery delivery) {
        super(NatsObservabilityConstants.CONTEXT_CONSUMER, url, subject);
        this.spanTags = Map.copyOf(spanTags);
        this.delivery = delivery;
        if (!publisherContext.isEmpty()) {
            addProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES, publisherContext);
        }
    }

    @Override
    public void setSpan(BSpan span) {
        super.setSpan(span);
        if (span == null) {
            return;
        }
        try {
            span.addTags(spanTags);
            if (delivery != null) {
                delivery.receivedBy(span.extractContextAsHttpHeaders());
            }
        } catch (Throwable t) {
            log.debug("Failed to tag a NATS handler span", t);
        }
    }
}
