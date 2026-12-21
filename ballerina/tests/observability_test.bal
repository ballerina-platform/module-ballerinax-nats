// Copyright (c) 2026 WSO2 LLC. (http://www.wso2.com) All Rights Reserved.
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;

// Observability is turned on for the tests in tests/Config.toml. Each test here uses its own subjects and streams, so
// the series and spans it checks are its own. The mock tracer passes no trace context on, so the parents and the links
// of the spans are checked by the native tests.

const string OBS_GROUP = "observability";
// Tests that read the mock tracer's spans. The mock tracer cannot return spans in a GraalVM native image, so the
// build leaves this group out of GraalVM test runs.
const string OBS_SPAN_GROUP = "observability-spans";

const string OBS_CORE_SUBJECT = "obs.core";
const string OBS_WILDCARD_SUBJECT = "obs.core.wild.*";
const string OBS_REQUEST_SUBJECT = "obs.request";
const string OBS_BINDING_SUBJECT = "obs.binding";
const string OBS_FAILURE_SUBJECT = "obs.failure";
const string OBS_ERROR_SUBJECT = "obs.error";
const string OBS_CLIENT_SUBJECT = "obsjs.client";
const string OBS_LISTENER_SUBJECT = "obsjs.listener";
const string OBS_CLOSE_SUBJECT = "obsjs.close";
const string OBS_REDELIVERY_SUBJECT = "obsjs.redelivery";
const string OBS_SMALL_SUBJECT = "obsjs.small";

const string OBS_CORE_PORT = "4222";
const string OBS_JS_PORT = "4226";

// The tag keys of each event_* metric, from the observability design
final readonly & map<string[]> OBS_TAG_KEYS = {
    "event_total": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "consumer.group", "destination.partition", "event.stage", "event.outcome",
        "event.outcome_reason", "handler.name", "event.type", "event.backfill"],
    "event_bytes_transferred_total": ["module", "protocol", "type", "server.address", "server.port",
        "destination.template", "destination.kind", "direction"],
    "event_databinding_duration_seconds": ["module", "protocol", "type", "server.address", "server.port",
        "destination.template", "destination.kind", "handler.name", "error.type"],
    "event_inprogress": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "consumer.group", "destination.partition", "inprogress.kind"],
    "event_links_active": ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "link.kind"]
};

isolated int[] obsHandled = [];
isolated string[] obsErrors = [];

isolated function obsRecordHandled(int value) {
    lock {
        obsHandled.push(value);
    }
}

isolated function obsHandledCount(int value) returns int {
    lock {
        return obsHandled.filter(handled => handled == value).length();
    }
}

isolated function obsRecordError(string message) {
    lock {
        obsErrors.push(message);
    }
}

isolated function obsErrorCount() returns int {
    lock {
        return obsErrors.length();
    }
}

isolated function obsHasTags(map<string> actual, map<string> expected) returns boolean {
    foreach [string, string] [key, value] in expected.entries() {
        if actual[key] != value {
            return false;
        }
    }
    return true;
}

isolated function obsMetricValue(string name, map<string> tags) returns float {
    float total = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == name && obsHasTags(metric.tags, tags) {
            int|float value = metric.value;
            total += value is int ? <float>value : value;
        }
    }
    return total;
}

isolated function obsHasMetric(string name, map<string> tags) returns boolean {
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == name && obsHasTags(metric.tags, tags) {
            return true;
        }
    }
    return false;
}

// The event_total count of one stage of a subject's messages
isolated function obsEvents(string subject, string 'type, string stage, string outcome, string reason = "none",
        string handlerName = "none", string group = "none", string port = OBS_CORE_PORT) returns int {
    return <int>obsMetricValue("event_total", {
        "module": "nats",
        "protocol": "nats",
        "type": 'type,
        "server.address": "localhost",
        "server.port": port,
        "destination.template": subject,
        "destination.kind": "subject",
        "consumer.group": group,
        "destination.partition": "none",
        "event.stage": stage,
        "event.outcome": outcome,
        "event.outcome_reason": reason,
        "handler.name": handlerName,
        "event.type": "message",
        "event.backfill": "none"
    });
}

isolated function obsBytes(string subject, string direction) returns float =>
    obsMetricValue("event_bytes_transferred_total", {"destination.template": subject, "direction": direction});

isolated function obsInflight(string subject, string 'type) returns float =>
    obsMetricValue("event_inprogress", {
        "destination.template": subject,
        "type": 'type,
        "inprogress.kind": "inflight"
    });

isolated function obsLinks(string 'type, string port) returns float => obsMetricValue("event_links_active", {
    "module": "nats",
    "type": 'type,
    "server.address": "localhost",
    "server.port": port,
    "destination.template": "none",
    "link.kind": "connection"
});

// Checks the condition every 100 ms for up to the given number of seconds
isolated function obsWaitUntil(isolated function () returns boolean condition, int timeoutSeconds = 20)
        returns boolean {
    foreach int i in 0 ..< timeoutSeconds * 10 {
        if condition() {
            return true;
        }
        runtime:sleep(0.1);
    }
    return condition();
}

isolated string[] obsProbed = [];

isolated function obsIsProbed(string subject) returns boolean {
    lock {
        return obsProbed.indexOf(subject) !is ();
    }
}

Service obsProbeService = service object {
    remote function onMessage(BytesMessage message) {
        string subject = message.subject;
        lock {
            obsProbed.push(subject);
        }
    }
};

// Starts the listener, and waits until the server has its subscriptions. It does not confirm them, and drops what is
// published before. It takes them in order, so once it delivers to the last one it has the others as well.
function obsStart(Listener natsListener, Client natsClient, string probe) returns error? {
    check natsListener.attach(obsProbeService, probe);
    check natsListener.'start();
    foreach int i in 0 ..< 100 {
        check natsClient->publishMessage({subject: probe, content: "probe".toBytes()});
        runtime:sleep(0.1);
        if obsIsProbed(probe) {
            return;
        }
    }
    return error("the server does not deliver to " + probe);
}

// The mock tracer keeps the spans per service. The calls a test function makes are spans of the default service, and
// the runtime names the services of this package ballerinax_nats_svc_<N>.
function obsSpans() returns mockextension:Span[] {
    string[] serviceNames = ["Ballerina", "nats"];
    foreach int i in 0 ..< 100 {
        serviceNames.push(string `ballerinax_nats_svc_${i}`);
    }
    mockextension:Span[] spans = [];
    foreach string serviceName in serviceNames {
        spans.push(...mockextension:getFinishedSpans(serviceName));
    }
    return spans;
}

function obsSpansOf(string operationName, map<string> tags) returns mockextension:Span[] =>
    obsSpans().filter(span => span.operationName == operationName && obsHasTags(span.tags, tags));

function obsHandlerSpans(string handlerName, string template) returns mockextension:Span[] =>
    obsSpans().filter(span => obsHasTags(span.tags, {
        "handler.name": handlerName,
        "destination.template": template
    }));

// Waits up to 20 seconds for the spans of the onMessage runs of a subject
function obsWaitForHandlerSpans(string subject, int count) {
    foreach int i in 0 ..< 200 {
        if obsHandlerSpans("onMessage", subject).length() >= count {
            return;
        }
        runtime:sleep(0.1);
    }
}

// Creates an empty stream, also when an earlier run left one behind
function obsCreateStream(JetStreamClient jetStream, string name, string subject, float? maxMsgSize = ())
        returns error? {
    Error? deleted = jetStream->deleteStream(name);
    if deleted is () {
        runtime:sleep(0.1);
    }
    StreamConfiguration config = {name, subjects: [subject], storageType: MEMORY};
    if maxMsgSize is float {
        config.maxMsgSize = maxMsgSize;
    }
    check jetStream->addStream(config);
}

Service obsCoreService = @ServiceConfig {
    subject: OBS_CORE_SUBJECT,
    queueName: "obs-queue"
} service object {
    remote function onMessage(BytesMessage message) {
        obsRecordHandled(message.content.length());
    }
};

Service obsWildcardService = @ServiceConfig {
    subject: OBS_WILDCARD_SUBJECT
} service object {
    remote function onMessage(BytesMessage message) {
        obsRecordHandled(message.content.length());
    }
};

// Core NATS: messages are published and received, and there is nothing to settle
@test:Config {groups: [OBS_GROUP]}
function testObservedCoreMessages() returns error? {
    final float clientLinks = obsLinks("client", OBS_CORE_PORT);
    final float listenerLinks = obsLinks("listener", OBS_CORE_PORT);
    Client natsClient = check new (DEFAULT_URL);
    Listener natsListener = check new (DEFAULT_URL);
    test:assertEquals(obsLinks("client", OBS_CORE_PORT), clientLinks + 1.0, "the client's link is not up");
    test:assertEquals(obsLinks("listener", OBS_CORE_PORT), listenerLinks + 1.0, "the listener's link is not up");
    check natsListener.attach(obsCoreService);
    check natsListener.attach(obsWildcardService);
    check obsStart(natsListener, natsClient, "obsprobe.1");

    // 101 and 102 bytes, which no other handler here receives
    byte[] content = from int i in 0 ..< 101
        select 65;
    // The first message of each service goes alone: handlers that start together would each create a mock tracer, and
    // only the spans of the last one could be read
    check natsClient->publishMessage({subject: OBS_CORE_SUBJECT, content});
    test:assertTrue(obsWaitUntil(() => obsHandledCount(101) == 1), "the first message was not handled");
    check natsClient->publishMessage({subject: OBS_CORE_SUBJECT, content});
    check natsClient->publishMessage({subject: OBS_CORE_SUBJECT, content});
    content.push(66);
    check natsClient->publishMessage({subject: "obs.core.wild.one", content});
    test:assertTrue(obsWaitUntil(() => obsHandledCount(102) == 1), "the first message was not handled");
    check natsClient->publishMessage({subject: "obs.core.wild.two", content});
    test:assertTrue(obsWaitUntil(() => obsHandledCount(101) == 3 && obsHandledCount(102) == 2),
            "the messages were not handled");

    test:assertEquals(obsEvents(OBS_CORE_SUBJECT, "client", "published", "success"), 3);
    test:assertEquals(obsEvents(OBS_CORE_SUBJECT, "listener", "received", "success", group = "obs-queue"), 3);
    test:assertEquals(obsBytes(OBS_CORE_SUBJECT, "outbound"), 303.0);
    test:assertEquals(obsBytes(OBS_CORE_SUBJECT, "inbound"), 303.0);
    // Received messages are counted by the subject subscribed to, not by each subject that matches it
    test:assertEquals(obsEvents(OBS_WILDCARD_SUBJECT, "listener", "received", "success"), 2);
    test:assertFalse(obsHasMetric("event_total", {"destination.template": "obs.core.wild.one", "type": "listener"}));
    test:assertFalse(obsHasMetric("event_total", {"destination.template": OBS_CORE_SUBJECT, "event.stage": "settled"}));
    test:assertTrue(obsHasMetric("event_databinding_duration_seconds", {
        "destination.template": OBS_CORE_SUBJECT,
        "handler.name": "onMessage",
        "error.type": "none"
    }), "the binding is not timed");

    // The runtime's own metrics of the calls and of the handler have the identity tags
    foreach string 'type in ["client", "listener"] {
        test:assertTrue(obsWaitUntil(isolated function() returns boolean {
            foreach observe:Metric metric in observe:getAllMetrics() {
                if metric.name == "requests_total" && metric.tags.hasKey("host") && obsHasTags(metric.tags, {
                    "module": "nats",
                    "protocol": "nats",
                    "type": 'type,
                    "destination.template": OBS_CORE_SUBJECT
                }) {
                    return true;
                }
            }
            return false;
        }), "requests_total has no identity tags for the " + 'type);
    }

    check natsListener.gracefulStop();
    check natsClient.close();
    test:assertTrue(obsWaitUntil(() => obsLinks("client", OBS_CORE_PORT) == clientLinks
            && obsLinks("listener", OBS_CORE_PORT) == listenerLinks), "a link is still up after the close");
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedCoreMessages]}
function testObservedCoreSpans() {
    map<string> tags = {
        "module": "nats",
        "protocol": "nats",
        "server.address": "localhost",
        "server.port": OBS_CORE_PORT,
        "destination.kind": "subject",
        "destination.name": OBS_CORE_SUBJECT,
        "event.type": "message",
        "event.size": "101"
    };
    mockextension:Span[] publishes = obsSpansOf("ballerinax/nats/Client:publishMessage", tags);
    test:assertEquals(publishes.length(), 3);
    foreach mockextension:Span span in publishes {
        test:assertEquals(span.tags["type"], "client");
        test:assertEquals(span.tags["url"], DEFAULT_URL);
    }

    // Every delivery has its tags, not only the first
    mockextension:Span[] handlers = obsHandlerSpans("onMessage", OBS_CORE_SUBJECT);
    test:assertEquals(handlers.length(), 3);
    foreach mockextension:Span span in handlers {
        test:assertTrue(obsHasTags(span.tags, tags), span.tags.toString());
        test:assertEquals(span.tags["type"], "listener");
        test:assertEquals(span.tags["consumer.group"], "obs-queue");
        test:assertEquals(span.tags["subject"], OBS_CORE_SUBJECT);
    }
    // The span has the subject of the message, and the subject subscribed to
    string?[] names = from mockextension:Span span in obsHandlerSpans("onMessage", OBS_WILDCARD_SUBJECT)
        let string? name = span.tags["destination.name"]
        order by name
        select name;
    test:assertEquals(names, ["obs.core.wild.one", "obs.core.wild.two"]);
}

isolated function obsReplies() returns float => obsMetricValue("event_total", {
    "type": "listener",
    "event.stage": "published",
    "event.outcome": "success",
    "server.port": OBS_CORE_PORT,
    "destination.template": "reply"
});

Service obsRequestService = @ServiceConfig {
    subject: OBS_REQUEST_SUBJECT
} service object {
    remote function onRequest(BytesMessage message) returns string {
        return message.content.length().toString();
    }
};

public type ObsIntMessage record {|
    *AnydataMessage;
    int content;
|};

public type ObsBooleanMessage record {|
    *AnydataMessage;
    boolean content;
|};

// A request is published, and its reply is published by the listener and received by the client
@test:Config {groups: [OBS_GROUP]}
function testObservedRequest() returns error? {
    // The replies of every listener in this process share a series
    float replies = obsReplies();
    Client natsClient = check new (DEFAULT_URL, inboxPrefix = "obs-inbox.");
    Listener natsListener = check new (DEFAULT_URL);
    check natsListener.attach(obsRequestService);
    check obsStart(natsListener, natsClient, "obsprobe.2");

    ObsIntMessage reply = check natsClient->requestMessage({subject: OBS_REQUEST_SUBJECT, content: "four".toBytes()},
            10);
    test:assertEquals(reply.content, 4);
    ObsBooleanMessage|Error unbound = natsClient->requestMessage({
                                                                     subject: OBS_REQUEST_SUBJECT,
                                                                     content: "four".toBytes()
                                                                 }, 10);
    test:assertTrue(unbound is Error, "a number was bound to a boolean");

    test:assertEquals(obsEvents(OBS_REQUEST_SUBJECT, "client", "published", "success"), 2);
    test:assertEquals(obsEvents(OBS_REQUEST_SUBJECT, "listener", "received", "success"), 2);
    // Each reply subject has an id of its own, which is no name for a series
    test:assertEquals(obsEvents("obs-inbox.*", "client", "received", "success"), 2);
    test:assertEquals(obsEvents("obs-inbox.*", "client", "received", "skipped", "validation_failed"), 1);
    test:assertEquals(obsReplies(), replies + 2.0);
    test:assertFalse(obsHasMetric("event_total", {"type": "listener", "destination.template": "obs-inbox.*"}));
    test:assertTrue(obsHasMetric("event_databinding_duration_seconds", {
        "type": "client",
        "destination.template": "obs-inbox.*",
        "handler.name": "none",
        "error.type": "none"
    }), "the binding of the reply is not timed");

    // A message that asks for no reply has no handler in this service
    check natsClient->publishMessage({subject: OBS_REQUEST_SUBJECT, content: "none".toBytes()});
    test:assertTrue(obsWaitUntil(() => obsEvents(OBS_REQUEST_SUBJECT, "listener", "received", "skipped",
            "no_handler_matched") == 1), "the message without a handler was not skipped");
    check natsListener.immediateStop();
    check natsClient.close();
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedRequest]}
function testObservedRequestSpans() {
    test:assertEquals(obsSpansOf("ballerinax/nats/Client:requestMessage", {"destination.name": OBS_REQUEST_SUBJECT})
        .length(), 2);
    test:assertEquals(obsHandlerSpans("onRequest", OBS_REQUEST_SUBJECT).length(), 2);
    mockextension:Span[] replies = obsSpansOf("ballerinax/nats/Listener:reply", {"destination.template": "reply"})
        .filter(span => (span.tags["destination.name"] ?: "").startsWith("obs-inbox."));
    test:assertEquals(replies.length(), 2);
    foreach mockextension:Span span in replies {
        test:assertEquals(span.tags["type"], "listener");
        test:assertEquals(span.tags["event.size"], "1");
        test:assertNotEquals(span.tags["error"], "true");
    }
}

Service obsBindingService = @ServiceConfig {
    subject: OBS_BINDING_SUBJECT
} service object {
    remote function onMessage(ObsIntMessage message) {
        obsRecordHandled(message.content);
    }

    remote function onError(AnydataMessage message, Error err) {
        obsRecordError(message.subject + err.message());
    }
};

// A message that cannot be bound is skipped, and goes to onError
@test:Config {groups: [OBS_GROUP]}
function testObservedBindingFailure() returns error? {
    Client natsClient = check new (DEFAULT_URL);
    Listener natsListener = check new (DEFAULT_URL);
    check natsListener.attach(obsBindingService);
    check obsStart(natsListener, natsClient, "obsprobe.3");
    check natsClient->publishMessage({subject: OBS_BINDING_SUBJECT, content: "not a number"});
    check natsClient->publishMessage({subject: OBS_BINDING_SUBJECT, content: "not one either"});
    check natsClient->publishMessage({subject: OBS_BINDING_SUBJECT, content: 7001});
    test:assertTrue(obsWaitUntil(() => obsErrorCount() == 2 && obsHandledCount(7001) == 1));

    test:assertEquals(obsEvents(OBS_BINDING_SUBJECT, "listener", "received", "success"), 3);
    test:assertEquals(obsEvents(OBS_BINDING_SUBJECT, "listener", "received", "skipped", "validation_failed"), 2);
    boolean failed = false;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name == "event_databinding_duration_seconds"
            && metric.tags["destination.template"] == OBS_BINDING_SUBJECT && metric.tags["error.type"] != "none" {
            failed = true;
        }
    }
    test:assertTrue(failed, "the failed binding is not timed with its error type");
    check natsListener.gracefulStop();
    check natsClient.close();
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedBindingFailure]}
function testObservedOnErrorSpans() {
    mockextension:Span[] spans = obsHandlerSpans("onError", OBS_BINDING_SUBJECT);
    test:assertEquals(spans.length(), 2, "an onError run has no tags");
    test:assertEquals(obsHandlerSpans("onMessage", OBS_BINDING_SUBJECT).length(), 1);
}

Service obsErrorService = @ServiceConfig {
    subject: OBS_ERROR_SUBJECT
} service object {
    remote function onMessage(string content) returns error? {
        if content == "panic" {
            panic error("the handler panics");
        }
        return error("the handler fails");
    }
};

// A handler that fails or panics still leaves a finished span with the error
@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP]}
function testObservedHandlerFailure() returns error? {
    Client natsClient = check new (DEFAULT_URL);
    Listener natsListener = check new (DEFAULT_URL);
    check natsListener.attach(obsErrorService);
    check obsStart(natsListener, natsClient, "obsprobe.4");
    check natsClient->publishMessage({subject: OBS_ERROR_SUBJECT, content: "error"});
    // One after the other, so that both handlers use the same mock tracer
    obsWaitForHandlerSpans(OBS_ERROR_SUBJECT, 1);
    check natsClient->publishMessage({subject: OBS_ERROR_SUBJECT, content: "panic"});
    obsWaitForHandlerSpans(OBS_ERROR_SUBJECT, 2);
    mockextension:Span[] spans = obsHandlerSpans("onMessage", OBS_ERROR_SUBJECT);
    test:assertEquals(spans.length(), 2);
    foreach mockextension:Span span in spans {
        test:assertEquals(span.tags["error"], "true");
    }
    test:assertEquals(obsEvents(OBS_ERROR_SUBJECT, "listener", "received", "success"), 2);
    check natsListener.gracefulStop();
    check natsClient.close();
}

// What a closed client publishes and requests is counted as failed
@test:Config {groups: [OBS_GROUP]}
function testObservedPublishFailure() returns error? {
    Client natsClient = check new (DEFAULT_URL);
    check natsClient.close();
    Error? published = natsClient->publishMessage({subject: OBS_FAILURE_SUBJECT, content: "lost"});
    test:assertTrue(published is Error);
    BytesMessage|Error reply = natsClient->requestMessage({subject: OBS_FAILURE_SUBJECT, content: "lost".toBytes()}, 1);
    test:assertTrue(reply is Error);
    test:assertEquals(obsEvents(OBS_FAILURE_SUBJECT, "client", "published", "failure"), 2);
    test:assertEquals(obsEvents(OBS_FAILURE_SUBJECT, "client", "published", "success"), 0);
    test:assertFalse(obsHasMetric("event_bytes_transferred_total", {"destination.template": OBS_FAILURE_SUBJECT}));

    // Nobody listens on this port
    final float links = obsLinks("client", "4999");
    Client|Error unconnected = new ("nats://localhost:4999", retryConfig = {connectionTimeout: 1});
    test:assertTrue(unconnected is Error);
    test:assertTrue(obsHasMetric("event_links_active", {"server.port": "4999"}), "the link has no series");
    test:assertEquals(links, 0.0);
    test:assertEquals(obsLinks("client", "4999"), 0.0);
}

// A JetStream client that consumes messages and settles them itself
@test:Config {groups: [OBS_GROUP]}
function testObservedJetStreamClient() returns error? {
    Client natsClient = check new (JS_URL);
    JetStreamClient jetStream = check new (natsClient);
    check obsCreateStream(jetStream, "obsclient", OBS_CLIENT_SUBJECT);
    check jetStream->publishMessage({subject: OBS_CLIENT_SUBJECT, content: "m1".toBytes()});
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "published", "success", port = OBS_JS_PORT), 1);

    // Each call has a consumer of its own, so it gets the first message again
    JetStreamMessage[] messages = [];
    foreach int i in 0 ..< 4 {
        JetStreamMessage message = check jetStream->consumeMessage(OBS_CLIENT_SUBJECT, 5);
        messages.push(message);
    }
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "received", "success", port = OBS_JS_PORT), 4);
    test:assertEquals(obsBytes(OBS_CLIENT_SUBJECT, "inbound"), 8.0);
    test:assertEquals(obsInflight(OBS_CLIENT_SUBJECT, "client"), 4.0);

    jetStream->ack(messages[0]);
    jetStream->nak(messages[1]);
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "settled", "accepted", port = OBS_JS_PORT), 1);
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "settled", "released", port = OBS_JS_PORT), 1);
    test:assertEquals(obsInflight(OBS_CLIENT_SUBJECT, "client"), 2.0);
    // Asking for more time settles nothing, and a second ack settles nothing again
    jetStream->inProgress(messages[2]);
    jetStream->ack(messages[0]);
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "settled", "accepted", port = OBS_JS_PORT), 1);
    test:assertEquals(obsInflight(OBS_CLIENT_SUBJECT, "client"), 2.0);

    check jetStream->purgeStream("obsclient");
    check jetStream->deleteStream("obsclient");
    Error? published = jetStream->publishMessage({subject: OBS_CLIENT_SUBJECT, content: "lost".toBytes()});
    test:assertTrue(published is Error, "a message without a stream was published");
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "published", "failure", port = OBS_JS_PORT), 1);

    // Closing the connection leaves the messages with the server
    check natsClient.close();
    test:assertEquals(obsEvents(OBS_CLIENT_SUBJECT, "client", "settled", "released", port = OBS_JS_PORT), 3);
    test:assertEquals(obsInflight(OBS_CLIENT_SUBJECT, "client"), 0.0);
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedJetStreamClient]}
function testObservedJetStreamClientSpans() {
    map<string> tags = {"destination.name": OBS_CLIENT_SUBJECT, "type": "client", "event.position": "1"};
    test:assertEquals(obsSpansOf("ballerinax/nats/JetStreamClient:publishMessage", tags).length(), 1);
    mockextension:Span[] consumes = obsSpansOf("ballerinax/nats/JetStreamClient:consumeMessage", tags);
    test:assertEquals(consumes.length(), 4);
    foreach mockextension:Span span in consumes {
        test:assertEquals(span.tags["event.size"], "2");
        test:assertEquals(span.tags["event.redelivery_count"], "0");
        test:assertTrue(span.tags.hasKey("event.created"));
    }
    mockextension:Span[] acks = obsSpansOf("ballerinax/nats/JetStreamClient:ack", tags);
    test:assertEquals(acks.length(), 2);
    test:assertEquals(acks[0].tags["event.stage"], "settled");
    test:assertEquals(acks[0].tags["event.outcome"], "accepted");
    mockextension:Span[] naks = obsSpansOf("ballerinax/nats/JetStreamClient:nak", tags);
    test:assertEquals(naks.length(), 1);
    test:assertEquals(naks[0].tags["event.outcome"], "released");
    mockextension:Span[] extensions = obsSpansOf("ballerinax/nats/JetStreamClient:inProgress", tags);
    test:assertEquals(extensions.length(), 1);
    test:assertFalse(extensions[0].tags.hasKey("event.stage"), "inProgress settles nothing");
    foreach string operation in ["addStream", "purgeStream", "deleteStream"] {
        test:assertTrue(obsSpansOf("ballerinax/nats/JetStreamClient:" + operation,
                {"module": "nats", "destination.template": "obsclient"}).length() > 0, operation);
    }
}

JetStreamService obsStreamService = @StreamServiceConfig {
    subject: OBS_LISTENER_SUBJECT,
    queueName: "obs-stream-queue",
    autoAck: false
} service object {
    remote function onMessage(JetStreamMessage message, JetStreamCaller caller) returns error? {
        string content = check string:fromBytes(message.content);
        if content == "nak" && obsHandledCount(7102) == 0 {
            obsRecordHandled(7102);
            caller->nak();
            return;
        }
        caller->inProgress();
        caller->ack();
        obsRecordHandled(7101);
    }
};

// A JetStream listener whose handler settles the messages with the caller
@test:Config {groups: [OBS_GROUP]}
function testObservedJetStreamListener() returns error? {
    Client natsClient = check new (JS_URL);
    JetStreamClient jetStream = check new (natsClient);
    check obsCreateStream(jetStream, "obslistener", OBS_LISTENER_SUBJECT);
    final float links = obsLinks("client", OBS_JS_PORT);
    JetStreamListener jetStreamListener = check new (natsClient);
    check jetStreamListener.attach(obsStreamService);
    check jetStreamListener.'start();
    foreach string content in ["one", "nak", "two"] {
        check jetStream->publishMessage({subject: OBS_LISTENER_SUBJECT, content: content.toBytes()});
    }
    // The message given back is delivered again
    test:assertTrue(obsWaitUntil(() => obsHandledCount(7101) == 3), "the messages were not handled");
    test:assertTrue(obsWaitUntil(() => obsInflight(OBS_LISTENER_SUBJECT, "listener") == 0.0));
    test:assertEquals(obsEvents(OBS_LISTENER_SUBJECT, "listener", "received", "success", group = "obs-stream-queue",
            port = OBS_JS_PORT), 4);
    test:assertEquals(obsEvents(OBS_LISTENER_SUBJECT, "listener", "settled", "accepted", handlerName = "onMessage",
            group = "obs-stream-queue", port = OBS_JS_PORT), 3);
    test:assertEquals(obsEvents(OBS_LISTENER_SUBJECT, "listener", "settled", "released", handlerName = "onMessage",
            group = "obs-stream-queue", port = OBS_JS_PORT), 1);
    // The listener has no connection of its own: stopping it closes the one of the client
    test:assertEquals(obsLinks("client", OBS_JS_PORT), links);
    check jetStream->deleteStream("obslistener");
    check jetStreamListener.gracefulStop();
    test:assertTrue(obsWaitUntil(() => obsLinks("client", OBS_JS_PORT) == links - 1.0), "the link is still up");
}

@test:Config {groups: [OBS_GROUP, OBS_SPAN_GROUP], dependsOn: [testObservedJetStreamListener]}
function testObservedJetStreamListenerSpans() {
    mockextension:Span[] handlers = obsHandlerSpans("onMessage", OBS_LISTENER_SUBJECT);
    test:assertEquals(handlers.length(), 4, "a delivery has no tags");
    string?[] positions = from mockextension:Span span in handlers
        let string? position = span.tags["event.position"]
        order by position
        select position;
    test:assertEquals(positions, ["1", "2", "2", "3"]);
    test:assertEquals(handlers.filter(span => span.tags["event.redelivery_count"] == "1").length(), 1);
    foreach mockextension:Span span in handlers {
        test:assertEquals(span.tags["type"], "listener");
        test:assertEquals(span.tags["consumer.group"], "obs-stream-queue");
    }
    mockextension:Span[] acks = obsSpansOf("ballerinax/nats/JetStreamCaller:ack",
            {"destination.name": OBS_LISTENER_SUBJECT, "event.stage": "settled", "event.outcome": "accepted"});
    test:assertEquals(acks.length(), 3);
    test:assertEquals(acks[0].tags["type"], "listener");
    test:assertEquals(obsSpansOf("ballerinax/nats/JetStreamCaller:nak",
            {"destination.name": OBS_LISTENER_SUBJECT, "event.outcome": "released"}).length(), 1);
    test:assertEquals(obsSpansOf("ballerinax/nats/JetStreamCaller:inProgress",
            {"destination.name": OBS_LISTENER_SUBJECT}).length(), 3);
}

JetStreamService obsUnsettledService = @StreamServiceConfig {
    subject: OBS_CLOSE_SUBJECT,
    autoAck: false
} service object {
    remote function onMessage(JetStreamMessage message) {
        obsRecordHandled(7200 + message.content.length());
    }
};

// Messages that a listener has not settled when it stops go back to the server
@test:Config {groups: [OBS_GROUP]}
function testObservedStopReleasesUnsettledMessages() returns error? {
    Client natsClient = check new (JS_URL);
    JetStreamClient jetStream = check new (natsClient);
    check obsCreateStream(jetStream, "obsclose", OBS_CLOSE_SUBJECT);
    JetStreamListener jetStreamListener = check new (natsClient);
    check jetStreamListener.attach(obsUnsettledService);
    check jetStreamListener.'start();
    check jetStream->publishMessage({subject: OBS_CLOSE_SUBJECT, content: "1".toBytes()});
    check jetStream->publishMessage({subject: OBS_CLOSE_SUBJECT, content: "2".toBytes()});
    test:assertTrue(obsWaitUntil(() => obsHandledCount(7201) == 2), "the messages were not handled");
    test:assertEquals(obsInflight(OBS_CLOSE_SUBJECT, "listener"), 2.0);
    check jetStream->deleteStream("obsclose");
    check jetStreamListener.immediateStop();
    test:assertEquals(obsInflight(OBS_CLOSE_SUBJECT, "listener"), 0.0);
    test:assertEquals(obsEvents(OBS_CLOSE_SUBJECT, "listener", "settled", "released", handlerName = "onMessage",
            port = OBS_JS_PORT), 2);
}

JetStreamService obsRedeliveryService = @StreamServiceConfig {
    subject: OBS_REDELIVERY_SUBJECT,
    autoAck: false
} service object {
    remote function onMessage(JetStreamMessage message, JetStreamCaller caller) {
        obsRecordHandled(7300 + message.content.length());
        if obsHandledCount(7301) == 2 {
            caller->ack();
        }
    }
};

// The server waits 30 seconds for an ack before it delivers a message again
@test:Config {groups: [OBS_GROUP]}
function testObservedRedelivery() returns error? {
    Client natsClient = check new (JS_URL);
    JetStreamClient jetStream = check new (natsClient);
    check obsCreateStream(jetStream, "obsredelivery", OBS_REDELIVERY_SUBJECT);
    JetStreamListener jetStreamListener = check new (natsClient);
    check jetStreamListener.attach(obsRedeliveryService);
    check jetStreamListener.'start();
    check jetStream->publishMessage({subject: OBS_REDELIVERY_SUBJECT, content: "1".toBytes()});
    test:assertTrue(obsWaitUntil(() => obsEvents(OBS_REDELIVERY_SUBJECT, "listener", "settled", "accepted",
            handlerName = "onMessage", port = OBS_JS_PORT) == 1, 45), "the message was not delivered again");
    test:assertEquals(obsEvents(OBS_REDELIVERY_SUBJECT, "listener", "received", "success", port = OBS_JS_PORT), 2);
    test:assertEquals(obsEvents(OBS_REDELIVERY_SUBJECT, "listener", "settled", "released", "lock_lost", "onMessage",
            port = OBS_JS_PORT), 1);
    test:assertEquals(obsInflight(OBS_REDELIVERY_SUBJECT, "listener"), 0.0);
    check jetStream->deleteStream("obsredelivery");
    check jetStreamListener.immediateStop();
}

// The trace headers count towards the size a stream allows, but must not make it reject a message
@test:Config {groups: [OBS_GROUP]}
function testObservedPublishToAStreamOfSmallMessages() returns error? {
    Client natsClient = check new (JS_URL);
    JetStreamClient jetStream = check new (natsClient);
    check obsCreateStream(jetStream, "obssmall", OBS_SMALL_SUBJECT, 10);
    check jetStream->publishMessage({subject: OBS_SMALL_SUBJECT, content: "0123456789".toBytes()});
    Error? tooLarge = jetStream->publishMessage({subject: OBS_SMALL_SUBJECT, content: "0123456789a".toBytes()});
    test:assertTrue(tooLarge is Error, "a message that is too large was published");
    test:assertEquals(obsEvents(OBS_SMALL_SUBJECT, "client", "published", "success", port = OBS_JS_PORT), 1);
    test:assertEquals(obsEvents(OBS_SMALL_SUBJECT, "client", "published", "failure", port = OBS_JS_PORT), 1);
    check jetStream->deleteStream("obssmall");
    check natsClient.close();
}

@test:Config {
    groups: [OBS_GROUP],
    dependsOn: [
        testObservedCoreMessages,
        testObservedRequest,
        testObservedBindingFailure,
        testObservedPublishFailure,
        testObservedJetStreamClient,
        testObservedJetStreamListener,
        testObservedStopReleasesUnsettledMessages,
        testObservedRedelivery,
        testObservedPublishToAStreamOfSmallMessages
    ]
}
function testEventMetricsHaveExactlyTheirTags() {
    string[] checked = [];
    foreach observe:Metric metric in observe:getAllMetrics() {
        if !metric.name.startsWith("event_") {
            continue;
        }
        string[]? expected = OBS_TAG_KEYS[metric.name];
        if expected is () {
            test:assertFail("unexpected metric " + metric.name);
        }
        test:assertEquals(metric.tags.keys().sort(), expected.clone().sort(), "tags of " + metric.name);
        if checked.indexOf(metric.name) is () {
            checked.push(metric.name);
        }
    }
    test:assertEquals(checked.sort(), OBS_TAG_KEYS.keys().sort(), "a metric is not reported");
}
