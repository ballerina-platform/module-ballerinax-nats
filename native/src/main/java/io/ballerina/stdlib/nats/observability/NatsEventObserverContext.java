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

import io.ballerina.runtime.observability.ObserverContext;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set.
 *
 * @since 3.4.0
 */
class NatsEventObserverContext extends ObserverContext {

    static final String TAG_ERROR_TYPE = "error.type";
    static final String TAG_SERVER_ADDRESS = "server.address";
    static final String TAG_SERVER_PORT = "server.port";

    static final String TAG_MODULE = "module";
    static final String TAG_PROTOCOL = "protocol";
    static final String TAG_TYPE = "type";
    static final String TAG_DIRECTION = "direction";
    // Added only to the runtime's own metrics, not to the event_* metrics
    static final String TAG_INSTANCE_URL = "host";

    static final String TAG_DESTINATION_TEMPLATE = "destination.template";
    static final String TAG_DESTINATION_KIND = "destination.kind";
    static final String TAG_DESTINATION_NAME = "destination.name";
    static final String TAG_CONSUMER_GROUP = "consumer.group";
    static final String TAG_DESTINATION_PARTITION = "destination.partition";

    static final String TAG_EVENT_STAGE = "event.stage";
    static final String TAG_EVENT_OUTCOME = "event.outcome";
    static final String TAG_EVENT_OUTCOME_REASON = "event.outcome_reason";
    static final String TAG_HANDLER_NAME = "handler.name";
    static final String TAG_EVENT_TYPE = "event.type";
    static final String TAG_INPROGRESS_KIND = "inprogress.kind";
    static final String TAG_LINK_KIND = "link.kind";
    static final String TAG_EVENT_BACKFILL = "event.backfill";

    // Event-scoped tags, recorded on spans only
    static final String TAG_EVENT_ID = "event.id";
    static final String TAG_EVENT_SIZE = "event.size";
    static final String TAG_EVENT_POSITION = "event.position";
    static final String TAG_EVENT_CREATED = "event.created";
    static final String TAG_EVENT_REDELIVERY_COUNT = "event.redelivery_count";

    NatsEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(TAG_MODULE, NatsMetricsUtil.MODULE_NATS);
        addTag(TAG_PROTOCOL, NatsMetricsUtil.PROTOCOL_NATS);
        addTag(TAG_TYPE, type);
        addTag(TAG_SERVER_ADDRESS, serverAddress);
        addTag(TAG_SERVER_PORT, serverPort);
    }

    NatsEventObserverContext(String type, String serverAddress, String serverPort, String destination) {
        this(type, serverAddress, serverPort);
        addTag(TAG_DESTINATION_TEMPLATE, destination);
        addTag(TAG_DESTINATION_KIND, NatsMetricsUtil.DESTINATION_KIND_SUBJECT);
    }
}
