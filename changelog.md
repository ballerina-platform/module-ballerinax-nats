# Change Log
This file contains all the notable changes done to the Ballerina NATS package through the releases.

## [Unreleased]

### Changed

- [[#6282] Remove the definition and the usages of the deprecated `nats:Message` record](https://github.com/ballerina-platform/ballerina-library/issues/6282)

### Fixed

- [[#9426] Depend on `ballerina/constraint` so that constraint validation works in programs that do not import it](https://github.com/ballerina-platform/ballerina-library/issues/9426)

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
