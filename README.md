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

### Content-based resource versions

Content-based versioning is opt-in. The existing `create` factories keep their current behavior.
To derive both individual resource versions (used by Delta xDS) and collection versions (used by
state-of-the-world xDS and snapshot cache change detection) from content:

```java
Snapshot snapshot = Snapshot.createWithContentHash(
    clusters, endpoints, listeners, routes, secrets);
```

An overload also accepts ECDS extension configs. Each resource is deterministically serialized and
hashed with SHA-256. The collection version hashes the resource names and individual versions in
name order using length-prefixed UTF-8 strings. Additions, modifications, and removals change the
collection version; changing the input collection's iteration order does not. Empty collections
also have a nonempty version. Each input iterable is consumed once, and resources are hashed once
when the snapshot is built. The full-collection version is used for all subscriptions.

To adopt content versioning one resource type at a time, prepare collections separately:

```java
Snapshot snapshot = Snapshot.create(
    SnapshotResources.createWithContentHash(clusters),
    SnapshotResources.create(endpoints, endpointsVersion),
    SnapshotResources.create(listeners, listenersVersion),
    SnapshotResources.create(routes, routesVersion),
    SnapshotResources.create(secrets, secretsVersion));
```

The lower-level `VersionedResource.createWithContentHash(resource)` factory is also available.
There is no shared version state or counter. Hashing preserves repeated-field order, field presence,
and unknown fields; it does not normalize semantically equivalent configurations. Protobuf's
deterministic serialization is repeatable across processes using the same implementation, but is
not canonical across arbitrary protobuf runtime or schema changes. Embedded `Any` payloads are
already serialized bytes: pack them deterministically before hashing when stable payload encoding
is required, including any nested `Any` payloads.

Adopting this strategy changes existing versions and can cause a one-time resend. Rolling back can
also cause a resend. Independently generated snapshots need identical resource content and stable
construction of ordered fields to produce the same versions. Hashing adds serialization and
SHA-256 work when building snapshots; measure that cost for large or frequently rebuilt resources.
The cache's existing subscription, removal, and dependency-warming behavior is unchanged.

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
To release and publish a new version, do the following:
1. create a personal API token in CircleCI by following the instructions listed [here](https://circleci.com/docs/2.0/managing-api-tokens/#creating-a-personal-api-token)
2. from terminal, curl the CircleCI API as follows

```
 curl -X POST \
    -H "Content-Type: application/json" \
    -d '{ "build_parameters": { "RELEASE": "<e.g. 0.1.29>", "NEXT": "<e.g. 0.1.30-SNAPSHOT>" } }' \
    "https://circleci.com/api/v1.1/project/github/envoyproxy/java-control-plane/tree/main?circle-token=<API token>"
```
