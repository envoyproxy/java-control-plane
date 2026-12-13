# java-control-plane

[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/envoyproxy/java-control-plane/badge)](https://securityscorecards.dev/viewer/?uri=github.com/envoyproxy/java-control-plane)
[![CircleCI](https://circleci.com/gh/envoyproxy/java-control-plane.svg?style=svg)](https://circleci.com/gh/envoyproxy/java-control-plane) [![codecov](https://codecov.io/gh/envoyproxy/java-control-plane/branch/main/graph/badge.svg)](https://codecov.io/gh/envoyproxy/java-control-plane) [![Maven Central](https://maven-badges.herokuapp.com/maven-central/io.envoyproxy.controlplane/java-control-plane/badge.svg)](https://maven-badges.herokuapp.com/maven-central/io.envoyproxy.controlplane/java-control-plane)

This repository contains a Java-based implementation of an API server that implements the discovery service APIs defined
in [data-plane-api](https://github.com/envoyproxy/data-plane-api). It started life as a port of
[go-control-plane](https://github.com/envoyproxy/go-control-plane), but building an idiomatic Java implementation is
prioritized over exact interface parity with the Go implementation.

Only v3 resources as well as transport versions are now supported. Migrating
to v3 is necessary as Envoy dropped v2 support at EOY 2020 (see
[API_VERSIONING.md](https://github.com/envoyproxy/envoy/blob/4c6206865061591155d18b55972b4d626e1703dd/api/API_VERSIONING.md))

See the [v2-to-v3 migration guide](https://github.com/envoyproxy/java-control-plane/blob/main/V2_TO_V3_GUIDE.md) for an explanation of migration paths.

### Requirements

1. Java 8+
2. Maven

### Build & Test

```bash
mvn clean package
```

More thorough usage examples are still TODO, but there is a basic test implementation in
[TestMain](server/src/test/java/io/envoyproxy/controlplane/server/TestMain.java).

[CanaryRolloutExample](server/src/test/java/io/envoyproxy/controlplane/server/example/CanaryRolloutExample.java)
shows a staged rollout: one snapshot per group of Envoys (keyed by `node.cluster`), a new version
pushed to a canary group first, and promoted only after every canary Envoy has applied it.
[AckTracker](server/src/test/java/io/envoyproxy/controlplane/server/example/AckTracker.java), a
`DiscoveryServerCallbacks`, learns from the ACKs and NACKs in the xDS stream which version each
Envoy has applied, so the control plane can wait for "applied" rather than "pushed".

### Envoy API
There is automation built into this repo to keep the Envoy API (i.e. protobuf files)
up to date with the latest available Envoy release.

This automation uses Github Workflows and works as follows: a scheduled workflow runs with
weekly cadence, and calls a reusable workflow that fetches the latest available Envoy release
and compares it with the version currently used in the repo.

If the latest available Envoy release doesn't match the version currently used, another
reusable workflow is called which creates a PR that upgrades the Envoy API to the latest
available release.

### Releasing a new version

Set `CIRCLE_TOKEN` to a [personal CircleCI API token](https://circleci.com/docs/managing-api-tokens/).
Trigger a pipeline on `main` with the release version and the next development version.
For example, to publish `1.0.56` to Maven Central and advance development to `1.0.57-SNAPSHOT`, run

```sh
curl --fail-with-body --silent --show-error \
  -H "Circle-Token: ${CIRCLE_TOKEN:?Set CIRCLE_TOKEN to your personal CircleCI API token}" \
  -H 'Content-Type: application/json' \
  -d '{"branch":"main","parameters":{"release":"1.0.56","next":"1.0.57-SNAPSHOT"}}' \
  https://circleci.com/api/v2/project/gh/envoyproxy/java-control-plane/pipeline
```
