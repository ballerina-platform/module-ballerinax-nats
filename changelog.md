# Change Log
This file contains all the notable changes done to the Ballerina NATS package through the releases.

## [Unreleased]

### Added

- Metrics shared by all event connectors, for the clients and the listeners of core NATS and JetStream: `event_total`, `event_bytes_transferred_total`, `event_databinding_duration_seconds`, `event_inprogress` and `event_links_active`. The `nats_*` metrics are still reported.
- Distributed tracing. A published message carries the trace context in its headers (`traceparent`, `tracestate`, `baggage`), and the span of the `onMessage`, `onRequest` or `onError` method is a child of the span that published the message. The spans of `requestMessage`, `consumeMessage`, `ack`, `nak` and `inProgress` link to the message they concern. The reply to a request has a span of its own. The headers are left out when the server does not support them, or when the message would be larger than the server allows with them. When a JetStream stream rejects a message as too large with the headers, the message is published once more without them.
- Published messages are counted by their full subject, and received messages by the subject subscribed to. A subject with an id in it, such as `orders.12345`, is a series of its own when it is published to. The replies of a listener are counted as `_INBOX.*` or `reply`, because the requesters choose their subjects.
- `event_inprogress` counts the JetStream messages received over a connection. A message that the server delivers again to another member of a queue group stays counted for the first member until its connection is closed.
- The tags `module`, `protocol`, `type`, `destination.template` and `host` on the metrics that the runtime reports for the client calls and the service methods.

### Changed

- The connector is built with Ballerina 2201.14.2 and needs Java 25
- Each run of a JetStream `onMessage` method, and of an `onError` method, has a new virtual thread. Messages are still handled one after the other.
- [[#6282] Remove the definition and the usages of the deprecated `nats:Message` record](https://github.com/ballerina-platform/ballerina-library/issues/6282)

### Fixed

- The user name, password or token of a server URL is no longer in the `url` tag of metrics and spans
- The `nats_publishers` metric goes down, once, when a client is closed or a listener is stopped
- The span of an `onMessage` method has the subject of the message in its `subject` tag

## [2.10.0] - 2023-09-18

### Changed

- [[#4733] Changed disallowing service level annotations in the compiler plugin](https://github.com/ballerina-platform/ballerina-standard-library/issues/4733)

## [2.7.0] - 2023-04-10

### Changed
- [[#4237] Exit the Listener When Panic Occurred](https://github.com/ballerina-platform/ballerina-standard-library/issues/4237)

## [2.6.0] - 2023-02-20

### Added
- [Introduce JetStream support to Ballerina NATS module.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3550)

## [2.5.0] - 2022-11-29

### Changed
- [API docs updated](https://github.com/ballerina-platform/ballerina-standard-library/issues/3463)

## [2.4.0] - 2022-09-08

### Added
- [Add data binding support for NATS client and services.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2781)
- [Add code-actions to generate nats:Service template.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2687)
- [Add constraint validation support.](https://github.com/ballerina-platform/ballerina-standard-library/issues/3056)

## [2.2.1] - 2022-03-01

### Changed
- [Mark NATS service type as distinct.](https://github.com/ballerina-platform/ballerina-standard-library/issues/2398)

### Added
- [Add public cert and private key support for NATS secure socket.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1468)

## [1.1.0-alpha8] - 2021-04-22

### Added

- [Add compiler plugin validations for NATS services.](https://github.com/ballerina-platform/ballerina-standard-library/issues/1036)

## [1.1.0-alpha6]  - 2021-04-02

### Changed
- [Change the configurations required to initialize the client and the listener.](https://github.com/ballerina-platform/module-ballerinax-nats/pull/120)
- [Change all the time value arguments to Ballerina type `decimal`.](https://github.com/ballerina-platform/module-ballerinax-nats/pull/120)
