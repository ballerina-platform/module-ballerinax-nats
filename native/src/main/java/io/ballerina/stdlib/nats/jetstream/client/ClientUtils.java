/*
 * Copyright (c) 2022, WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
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

package io.ballerina.stdlib.nats.jetstream.client;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BDecimal;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.Utils;
import io.ballerina.stdlib.nats.jetstream.message.MessageUtils;
import io.ballerina.stdlib.nats.observability.NatsDelivery;
import io.ballerina.stdlib.nats.observability.NatsEventObserver;
import io.ballerina.stdlib.nats.observability.NatsMetricsUtil;
import io.ballerina.stdlib.nats.observability.NatsTracingUtil;
import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.api.PublishAck;
import io.nats.client.impl.Headers;

import java.io.IOException;
import java.time.Duration;

/**
 * Extern functions of the APIs provided by the JetStreamManagementClient.
 */
public class ClientUtils {

    // The error the server rejects a message with that is larger than the stream allows
    private static final int MESSAGE_TOO_LARGE = 10054;

    private ClientUtils() {}

    public static Object streamClientInit(BObject selfObj, BObject natsClientObj) {
        Connection natsConnection = (Connection) natsClientObj.getNativeData(Constants.NATS_CONNECTION);
        try {
            JetStreamManagement jetStreamManagement = natsConnection.jetStreamManagement();
            selfObj.addNativeData(Constants.JET_STREAM_MANAGEMENT, jetStreamManagement);
            selfObj.addNativeData(Constants.NATS_CONNECTION, natsConnection);
            NatsEventObserver.attachToJetStream(selfObj, NatsMetricsUtil.TYPE_CLIENT, natsClientObj);
        } catch (IOException e) {
            String errorMsg = "Error occurred while initializing the JetStreamClient.";
            return Utils.createNatsError(errorMsg, e);
        }
        return null;
    }

    public static Object publishMessage(Environment environment, BObject clientObject,
                                        BMap<BString, Object> message) {
        byte[] byteContent = (message.getArrayValue(StringUtils.fromString(Constants.MESSAGE_CONTENT))).getByteArray();
        String subjectValue = (message.getStringValue(StringUtils.fromString(Constants.MESSAGE_SUBJECT))).getValue();
        NatsEventObserver observer = NatsEventObserver.of(clientObject);
        observer.tagRuntimeCall(environment, subjectValue);
        boolean published = false;
        try {
            Connection natsConnection = (Connection) clientObject.getNativeData(Constants.NATS_CONNECTION);
            JetStream jetStream = getJetStream(clientObject, natsConnection);
            Headers headers = NatsTracingUtil.injectTraceContext(environment, observer, natsConnection, subjectValue,
                    byteContent.length);
            PublishAck ack = publish(jetStream, subjectValue, headers, byteContent);
            published = true;
            NatsTracingUtil.tagPublished(environment, ack);
        } catch (IOException | JetStreamApiException e) {
            String errorMsg = "Error occurred while publishing message.";
            return Utils.createNatsError(errorMsg, e);
        } finally {
            observer.published(subjectValue, published, byteContent.length);
        }
        return null;
    }

    /**
     * Publishes a message with the trace headers. They count towards the message size a stream allows, which the
     * client does not know. When the stream rejects the message for its size, it has not stored it, so the message is
     * published again without the headers: tracing must not make a message fail.
     */
    static PublishAck publish(JetStream jetStream, String subject, Headers headers, byte[] content)
            throws IOException, JetStreamApiException {
        try {
            return jetStream.publish(subject, headers, content);
        } catch (JetStreamApiException e) {
            if (headers == null || e.getApiErrorCode() != MESSAGE_TOO_LARGE) {
                throw e;
            }
            return jetStream.publish(subject, content);
        }
    }

    public static Object consumeMessage(Environment environment, BObject clientObject, BString subject,
                                        BDecimal timeout) {
        NatsEventObserver observer = NatsEventObserver.of(clientObject);
        observer.tagRuntimeCall(environment, subject.getValue());
        try {
            Connection natsConnection = (Connection) clientObject.getNativeData(Constants.NATS_CONNECTION);
            JetStream jetStream = getJetStream(clientObject, natsConnection);
            JetStreamSubscription streamSubscription = jetStream.subscribe(subject.getValue());
            Message message = streamSubscription.nextMessage(Duration.ofSeconds(timeout.intValue()));
            BMap<BString, Object> msgRecord = ValueCreator.createRecordValue(
                    Utils.getModule(), Constants.STREAM_MESSAGE);
            Object[] msgRecordValues = new Object[2];

            msgRecordValues[0] = StringUtils.fromString(message.getSubject());
            msgRecordValues[1] = ValueCreator.createArrayValue(message.getData());

            BMap<BString, Object> populatedMsgRecord = ValueCreator.createRecordValue(msgRecord, msgRecordValues);
            populatedMsgRecord.addNativeData(Constants.JET_STREAM_MESSAGE, message);
            NatsDelivery delivery = observer.delivered(message, subject.getValue(), NatsMetricsUtil.NONE,
                    NatsMetricsUtil.NONE);
            NatsTracingUtil.traceConsume(environment, observer, message, subject.getValue(), delivery);
            if (delivery != null) {
                populatedMsgRecord.addNativeData(NatsDelivery.NATIVE_DATA_KEY, delivery);
            }
            return populatedMsgRecord;
        } catch (IOException | JetStreamApiException | InterruptedException e) {
            String errorMsg = "Error occurred while consuming message.";
            return Utils.createNatsError(errorMsg, e);
        }
    }

    private static JetStream getJetStream(BObject clientObject, Connection natsConnection) throws IOException {
        if (clientObject.getNativeData(Constants.JET_STREAM) != null) {
            return (JetStream) clientObject.getNativeData(Constants.JET_STREAM);
        }
        JetStream jetStream = natsConnection.jetStream();
        clientObject.addNativeData(Constants.JET_STREAM, jetStream);
        return jetStream;
    }

    public static void ack(Environment environment, BObject clientObject, BMap<BString, Object> message) {
        Message jetStreamMessage = (Message) message.getNativeData(Constants.JET_STREAM_MESSAGE);
        MessageUtils.settle(environment, NatsEventObserver.of(clientObject), deliveryOf(message),
                NatsMetricsUtil.OUTCOME_ACCEPTED, () -> jetStreamMessage.ack());
    }

    public static void nak(Environment environment, BObject clientObject, BMap<BString, Object> message) {
        Message jetStreamMessage = (Message) message.getNativeData(Constants.JET_STREAM_MESSAGE);
        MessageUtils.settle(environment, NatsEventObserver.of(clientObject), deliveryOf(message),
                NatsMetricsUtil.OUTCOME_RELEASED, () -> jetStreamMessage.nak());
    }

    public static void inProgress(Environment environment, BObject clientObject, BMap<BString, Object> message) {
        Message jetStreamMessage = (Message) message.getNativeData(Constants.JET_STREAM_MESSAGE);
        MessageUtils.extend(environment, NatsEventObserver.of(clientObject), deliveryOf(message),
                () -> jetStreamMessage.inProgress());
    }

    private static NatsDelivery deliveryOf(BMap<BString, Object> message) {
        return (NatsDelivery) message.getNativeData(NatsDelivery.NATIVE_DATA_KEY);
    }
}
