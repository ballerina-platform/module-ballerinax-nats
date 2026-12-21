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

import io.ballerina.runtime.observability.ObserverContext;

/**
 * Extension of ObserverContext for NATS.
 *
 * @since 1.1.0
 */
public class NatsObserverContext extends ObserverContext {

    NatsObserverContext(String context) {
        setObjectName(NatsObservabilityConstants.CONNECTOR_NAME);
        addTag(NatsObservabilityConstants.TAG_CONTEXT, context);
    }

    NatsObserverContext(String context, String url) {
        this(context);
        addTag(NatsObservabilityConstants.TAG_URL, urlTag(url));
    }

    public NatsObserverContext(String context, String url, String subject) {
        this(context);
        addServerTags(this, url, subject);
    }

    static void addServerTags(ObserverContext observerContext, String url, String subject) {
        observerContext.addTag(NatsObservabilityConstants.TAG_URL, urlTag(url));
        observerContext.addTag(NatsObservabilityConstants.TAG_SUBJECT, subject);
    }

    // The NATS client has no URL once the connection is closed
    private static String urlTag(String url) {
        return url == null ? NatsObservabilityConstants.UNKNOWN : withoutCredentials(url);
    }

    /**
     * Removes the user name and password, or the token, from a server URL.
     */
    static String withoutCredentials(String url) {
        return url.replaceFirst("^([A-Za-z][A-Za-z0-9+.-]*://)?[^/?#]*@", "$1");
    }
}
