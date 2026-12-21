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

package io.ballerina.stdlib.nats.jetstream.listener;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.types.AnnotatableType;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.stdlib.nats.Constants;
import io.ballerina.stdlib.nats.Utils;
import io.ballerina.stdlib.nats.observability.NatsEventObserver;
import io.ballerina.stdlib.nats.observability.NatsMetricsReporter;
import io.ballerina.stdlib.nats.observability.NatsMetricsUtil;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamSubscription;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;

import static io.ballerina.runtime.api.constants.RuntimeConstants.ORG_NAME_SEPARATOR;
import static io.ballerina.runtime.api.constants.RuntimeConstants.VERSION_SEPARATOR;

/**
 * Extern functions of the APIs provided by the JetStreamListener.
 */
public class ListenerUtils {
    private static final CountDownLatch countDownLatch = new CountDownLatch(1);

    private ListenerUtils() {}

    public static Object streamListenerInit(BObject selfObj, BObject natsClientObj) {
        Connection natsConnection = (Connection) natsClientObj.getNativeData(Constants.NATS_CONNECTION);
        try {
            JetStream jetStream = natsConnection.jetStream();
            selfObj.addNativeData(Constants.JET_STREAM, jetStream);
            selfObj.addNativeData(Constants.NATS_CONNECTION, natsConnection);
            NatsEventObserver.attachToJetStream(selfObj, NatsMetricsUtil.TYPE_LISTENER, natsClientObj);
            selfObj.addNativeData(Constants.NATS_METRIC_UTIL, natsClientObj.getNativeData(Constants.NATS_METRIC_UTIL));
            ConcurrentHashMap<String, Dispatcher> dispatcherList = new ConcurrentHashMap<>();
            selfObj.addNativeData(Constants.DISPATCHER_LIST, dispatcherList);
            ArrayList<JetStreamSubscription> subscriptionsList = new ArrayList<>();
            selfObj.addNativeData(Constants.BASIC_SUBSCRIPTION_LIST, subscriptionsList);
            List<BObject> serviceList = Collections.synchronizedList(new ArrayList<>());
            selfObj.addNativeData(Constants.SERVICE_LIST, serviceList);
        } catch (IOException e) {
            String errorMsg = "Error occurred while initializing the JetStreamListener.";
            return Utils.createNatsError(errorMsg, e);
        }
        return null;
    }

    public static void basicStreamStart(BObject listenerObject) {
        listenerObject.addNativeData(Constants.COUNTDOWN_LATCH, countDownLatch);
        // It is essential to keep a non-daemon thread running in order to avoid the java program or the
        // Ballerina service from exiting
        new Thread(() -> {
            try {
                countDownLatch.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }).start();
    }

    public static Object attach(Environment env, BObject listenerObject, BObject service,
                                Object annotationData) {
        Connection natsConnection = (Connection) listenerObject.getNativeData(Constants.NATS_CONNECTION);
        JetStream jetStream = (JetStream) listenerObject.getNativeData(Constants.JET_STREAM);
        @SuppressWarnings("unchecked")
        List<BObject> serviceList = (List<BObject>) listenerObject.getNativeData(Constants.SERVICE_LIST);
        BMap<BString, Object> subscriptionConfig =
                Utils.getSubscriptionConfig(((AnnotatableType) TypeUtils.getType(service))
                        .getAnnotation(StringUtils.fromString(
                                Utils.getModule().getOrg() + ORG_NAME_SEPARATOR +
                                        Utils.getModule().getName() + VERSION_SEPARATOR +
                                        Utils.getModule().getMajorVersion() + ":" +
                                        Constants.STREAM_SUBSCRIPTION_CONFIG)));
        String queueName = null;
        String subject;

        Runtime runtime = env.getRuntime();

        boolean autoAck = true;
        Dispatcher dispatcher = natsConnection.createDispatcher();

        // Add dispatcher. This is needed when closing the connection.
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Dispatcher> dispatcherList = (ConcurrentHashMap<String, Dispatcher>)
                listenerObject.getNativeData(Constants.DISPATCHER_LIST);
        dispatcherList.put(TypeUtils.getType(service).getName(), dispatcher);
        if (subscriptionConfig != null) {
            autoAck = subscriptionConfig.getBooleanValue(Constants.AUTO_ACK);
            if (subscriptionConfig.containsKey(Constants.QUEUE_NAME)) {
                queueName = subscriptionConfig.getStringValue(Constants.QUEUE_NAME).getValue();
            }
            // If the service config is not null, get subject from the config
            subject = subscriptionConfig.getStringValue(Constants.SUBJECT).getValue();
        } else if (TypeUtils.getType(annotationData).getTag() == TypeTags.STRING_TAG) {
            // Else get the service name as the subject
            subject = ((BString) annotationData).getValue();
            service.addNativeData(Constants.SERVICE_NAME, subject);
        } else {
            throw Utils.createNatsError("Subject name cannot be found.");
        }

        JetStreamSubscription streamSubscription;
        try {
            StreamMessageHandler streamMessageHandler =
                    new StreamMessageHandler(service, runtime, natsConnection.getConnectedUrl(), autoAck,
                            NatsEventObserver.of(listenerObject), subject, queueName);
            if (queueName != null) {
                streamSubscription = jetStream.subscribe(subject, queueName, dispatcher, streamMessageHandler, false,
                        null);
            } else {
                streamSubscription = jetStream.subscribe(subject, dispatcher, streamMessageHandler, false);
            }
        } catch (IOException | JetStreamApiException e) {
            throw Utils.createNatsError("Error occurred while creating the JetStream subscription.", e);
        }
        serviceList.add(service);
        @SuppressWarnings("unchecked")
        ArrayList<JetStreamSubscription> subscriptionsList =
                (ArrayList<JetStreamSubscription>) listenerObject
                        .getNativeData(Constants.BASIC_SUBSCRIPTION_LIST);
        subscriptionsList.add(streamSubscription);
        return null;
    }

    public static Object detach(BObject listener, BObject service) {
        @SuppressWarnings("unchecked")
        List<BObject> serviceList = (List<BObject>) listener.getNativeData(Constants.SERVICE_LIST);
        BMap<BString, Object> subscriptionConfig = Utils.getSubscriptionConfig(((AnnotatableType)
                TypeUtils.getType(service)).getAnnotation(StringUtils.fromString(Utils.getModule().getOrg()
                + ORG_NAME_SEPARATOR + Utils.getModule().getName() + VERSION_SEPARATOR +
                Utils.getModule().getMajorVersion() + ":" + Constants.STREAM_SUBSCRIPTION_CONFIG)));
        String serviceName = (String) service.getNativeData(Constants.SERVICE_NAME);
        String subject;
        if (subscriptionConfig == null) {
            if (serviceName == null) {
                return Utils.createNatsError(
                        "Error occurred while un-subscribing, Cannot find subscription configuration");
            } else {
                subject = serviceName;
            }
        } else {
            subject = subscriptionConfig.getStringValue(Constants.SUBJECT).getValue();
        }
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Dispatcher> dispatcherList = (ConcurrentHashMap<String, Dispatcher>)
                listener.getNativeData(Constants.DISPATCHER_LIST);
        Dispatcher dispatcher = dispatcherList.get(TypeUtils.getType(service).getName());
        try {
            dispatcher.unsubscribe(subject);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return Utils.createNatsError("Error occurred while un-subscribing.", ex);
        }
        serviceList.remove(service);
        dispatcherList.remove(TypeUtils.getType(service).getName());
        return null;
    }

    public static Object immediateStop(BObject listenerObject) {
        Connection natsConnection = (Connection) listenerObject.getNativeData(Constants.NATS_CONNECTION);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Dispatcher> dispatcherList = (ConcurrentHashMap<String, Dispatcher>)
                listenerObject.getNativeData(Constants.DISPATCHER_LIST);
        Iterator dispatchers = dispatcherList.entrySet().iterator();
        while (dispatchers.hasNext()) {
            Map.Entry pair = (Map.Entry) dispatchers.next();
            natsConnection.closeDispatcher((Dispatcher) pair.getValue());
            dispatchers.remove(); // avoids a ConcurrentModificationException
        }

        // Actual NATS connection is not used in any other clients. So we can close the actual connection.
        try {
            natsConnection.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Utils.createNatsError("Listener interrupted while closing NATS connection.", e);
        } finally {
            NatsEventObserver observer = NatsEventObserver.of(listenerObject);
            if (!observer.isDraining()) {
                observer.closed();
                ((NatsMetricsReporter) listenerObject.getNativeData(Constants.NATS_METRIC_UTIL)).reportClientClose();
            }
        }
        return null;
    }

    public static Object gracefulStop(BObject listenerObject) {
        Connection natsConnection =
                (Connection) listenerObject.getNativeData(Constants.NATS_CONNECTION);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Dispatcher> dispatcherList = (ConcurrentHashMap<String, Dispatcher>)
                listenerObject.getNativeData(Constants.DISPATCHER_LIST);
        Iterator dispatchers = dispatcherList.entrySet().iterator();
        while (dispatchers.hasNext()) {
            Map.Entry pair = (Map.Entry) dispatchers.next();
            natsConnection.closeDispatcher((Dispatcher) pair.getValue());
            dispatchers.remove(); // avoids a ConcurrentModificationException
        }

        NatsEventObserver observer = NatsEventObserver.of(listenerObject);
        boolean first = observer.startDraining();
        CompletableFuture<Boolean> drained = null;
        try {
            // Wait for the drain to succeed, passed 0 to wait forever.
            drained = natsConnection.drain(Duration.ZERO);
        } catch (InterruptedException | TimeoutException | IllegalStateException e) {
            Thread.currentThread().interrupt();
            return Utils.createNatsError("Error occurred while stopping the listener.", e);
        } finally {
            // A second stop can fail while the drain of the first one still goes on
            if (drained != null || first) {
                observer.closedAfter(drained);
                ((NatsMetricsReporter) listenerObject.getNativeData(Constants.NATS_METRIC_UTIL))
                        .reportClientCloseAfter(drained);
            }
        }
        return null;
    }
}
