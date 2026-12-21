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

package io.ballerina.stdlib.nats.basic.client;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.Utils;
import io.ballerina.stdlib.nats.observability.NatsEventObserver;
import io.ballerina.stdlib.nats.observability.NatsMetricsReporter;
import io.ballerina.stdlib.nats.observability.NatsObservabilityConstants;
import io.ballerina.stdlib.nats.observability.NatsTracingUtil;
import io.nats.client.Connection;
import io.nats.client.impl.Headers;


/**
 * Extern function to publish message to a given subject.
 *
 * @since 0.995
 */
public class Publish {

    public static Object publish(Environment environment, BObject clientObject,
                                        BMap<BString, Object> message) {
        String subject = message.getStringValue(StringUtils.fromString(Constants.MESSAGE_SUBJECT)).getValue();
        BArray data = message.getArrayValue(StringUtils.fromString(Constants.MESSAGE_CONTENT));
        Object replyTo = message.get(StringUtils.fromString(Constants.MESSAGE_REPLY_TO));
        NatsEventObserver observer = NatsEventObserver.of(clientObject);
        observer.tagRuntimeCall(environment, subject);
        NatsTracingUtil.traceResourceInvocation(environment, clientObject, subject);
        Connection natsConnection = (Connection) clientObject.getNativeData(Constants.NATS_CONNECTION);
        NatsMetricsReporter natsMetricsReporter =
                (NatsMetricsReporter) clientObject.getNativeData(Constants.NATS_METRIC_UTIL);
        byte[] byteContent = data.getBytes();
        Headers headers = NatsTracingUtil.injectTraceContext(environment, observer, natsConnection, subject,
                byteContent.length);
        boolean published = false;
        try {
            if (TypeUtils.getType(replyTo).getTag() == TypeTags.STRING_TAG) {
                natsConnection.publish(subject, ((BString) replyTo).getValue(), headers, byteContent);
            } else {
                natsConnection.publish(subject, headers, byteContent);
            }
            published = true;
            natsMetricsReporter.reportPublish(subject, byteContent.length);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            natsMetricsReporter.reportProducerError(subject, NatsObservabilityConstants.ERROR_TYPE_PUBLISH);
            return Utils.createNatsError(Constants.PRODUCER_ERROR + subject, ex);
        } finally {
            observer.published(subject, published, byteContent.length);
        }
        return null;
    }
}
