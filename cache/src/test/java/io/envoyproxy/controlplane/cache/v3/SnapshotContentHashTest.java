package io.envoyproxy.controlplane.cache.v3;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.ENDPOINT_TYPE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.hash.Hashing;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Duration;
import com.google.protobuf.Struct;
import com.google.protobuf.UInt32Value;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.Value;
import io.envoyproxy.controlplane.cache.DeltaResponse;
import io.envoyproxy.controlplane.cache.DeltaXdsRequest;
import io.envoyproxy.controlplane.cache.Resources.ResourceType;
import io.envoyproxy.controlplane.cache.Response;
import io.envoyproxy.controlplane.cache.VersionedResource;
import io.envoyproxy.controlplane.cache.XdsRequest;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.Metadata;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.Secret;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class SnapshotContentHashTest {
  private static final Cluster FOO = Cluster.newBuilder().setName("foo").build();
  private static final Cluster BAR = Cluster.newBuilder().setName("bar").build();
  private static final List<Cluster> CLUSTERS = ImmutableList.of(FOO);
  private static final List<ClusterLoadAssignment> ENDPOINTS = ImmutableList.of(
      ClusterLoadAssignment.newBuilder().setClusterName("foo").build());
  private static final List<Listener> LISTENERS = ImmutableList.of(Listener.newBuilder().setName("listener").build());
  private static final List<RouteConfiguration> ROUTES = ImmutableList.of(
      RouteConfiguration.newBuilder().setName("routes").build());
  private static final List<Secret> SECRETS = ImmutableList.of(Secret.newBuilder().setName("secret").build());
  private static final List<TypedExtensionConfig> EXTENSIONS = ImmutableList.of(
      TypedExtensionConfig.newBuilder().setName("extension").build());

  // Every resource type must survive snapshot creation and receive a content-based version.
  @Test
  public void snapshotPreservesAllResourceTypesAndHashesTheirContent() {
    final Snapshot snapshot = Snapshot.createWithContentHash(
        CLUSTERS, ENDPOINTS, LISTENERS, ROUTES, SECRETS, EXTENSIONS);
    assertThat(snapshot.clusters().resources()).containsExactlyEntriesOf(ImmutableMap.of("foo", FOO));
    assertThat(snapshot.endpoints().resources()).containsExactlyEntriesOf(ImmutableMap.of("foo", ENDPOINTS.get(0)));
    assertThat(snapshot.listeners().resources())
        .containsExactlyEntriesOf(ImmutableMap.of("listener", LISTENERS.get(0)));
    assertThat(snapshot.routes().resources()).containsExactlyEntriesOf(ImmutableMap.of("routes", ROUTES.get(0)));
    assertThat(snapshot.secrets().resources()).containsExactlyEntriesOf(ImmutableMap.of("secret", SECRETS.get(0)));
    assertThat(snapshot.extensionConfigs().resources())
        .containsExactlyEntriesOf(ImmutableMap.of("extension", EXTENSIONS.get(0)));
    for (final ResourceType type : ResourceType.values()) {
      for (final VersionedResource<?> resource : snapshot.versionedResources(type).values()) {
        assertThat(resource.version())
            .isEqualTo(Hashing.sha256().hashBytes(resource.resource().toByteArray()).toString());
      }
    }
  }

  // Omitting extension configs must leave the other resource types and their versions unchanged.
  @Test
  public void overloadWithoutExtensionsPreservesOtherResourceTypes() {
    final Snapshot withoutExtensions = snapshot(CLUSTERS, ENDPOINTS);
    final Snapshot withExtensions = Snapshot.createWithContentHash(
        CLUSTERS, ENDPOINTS, LISTENERS, ROUTES, SECRETS, EXTENSIONS);
    assertThat(withoutExtensions.extensionConfigs().resources()).isEmpty();
    for (final ResourceType type : ResourceType.values()) {
      if (type != ResourceType.EXTENSION_CONFIG) {
        assertThat(withoutExtensions.versionedResources(type)).isEqualTo(withExtensions.versionedResources(type));
        assertThat(withoutExtensions.version(type)).isEqualTo(withExtensions.version(type));
      }
    }
  }

  // Adding the same metadata map entries in a different order must not change either version.
  @Test
  public void mapInsertionOrderDoesNotChangeVersions() {
    final Snapshot first = snapshotWithClusters(FOO.toBuilder().setMetadata(metadata("a", "b")).build());
    final Snapshot second = snapshotWithClusters(FOO.toBuilder().setMetadata(metadata("b", "a")).build());
    assertThat(first.clusters().versionedResources()).isEqualTo(second.clusters().versionedResources());
    assertThat(first.clusters().version()).isEqualTo(second.clusters().version());
  }

  // Repeated fields retain their order, so reversing transport socket matches changes the version.
  @Test
  public void repeatedFieldOrderChangesIndividualVersion() {
    final Cluster.TransportSocketMatch first = Cluster.TransportSocketMatch.newBuilder().setName("first").build();
    final Cluster.TransportSocketMatch second = Cluster.TransportSocketMatch.newBuilder().setName("second").build();
    assertThat(clusterVersion(
        FOO.toBuilder().addTransportSocketMatches(first).addTransportSocketMatches(second).build()))
        .isNotEqualTo(clusterVersion(
            FOO.toBuilder().addTransportSocketMatches(second).addTransportSocketMatches(first).build()));
  }

  // An explicitly set empty message field has different content from an absent field.
  @Test
  public void explicitlySettingEmptyFieldChangesIndividualVersion() {
    final Cluster changed = FOO.toBuilder().setConnectTimeout(Duration.getDefaultInstance()).build();
    assertThat(clusterVersion(changed)).isNotEqualTo(clusterVersion(FOO));
  }

  // Fields unknown to the current schema still contribute to the resource's version.
  @Test
  public void unknownFieldsChangeIndividualVersion() {
    final UnknownFieldSet unknown = UnknownFieldSet.newBuilder().addField(50000,
        UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
    assertThat(clusterVersion(FOO.toBuilder().setUnknownFields(unknown).build())).isNotEqualTo(clusterVersion(FOO));
  }

  // Equivalent Any payloads can change the version unless their stored bytes are packed deterministically.
  @Test
  public void individualVersionUsesStoredAnyPayloadBytes() throws IOException {
    // Concatenating single-entry messages gives two valid encodings of the same map.
    final ByteString a = Struct.newBuilder().putFields("a", Value.newBuilder().setStringValue("one").build())
        .build().toByteString();
    final ByteString b = Struct.newBuilder().putFields("b", Value.newBuilder().setStringValue("two").build())
        .build().toByteString();
    final Any first = Any.pack(Struct.getDefaultInstance()).toBuilder().setValue(a.concat(b)).build();
    final Any second = first.toBuilder().setValue(b.concat(a)).build();
    final Struct firstMap = first.unpack(Struct.class);
    final Struct secondMap = second.unpack(Struct.class);
    assertThat(firstMap).isEqualTo(secondMap);
    assertThat(clusterVersion(clusterWithConfig(first))).isNotEqualTo(clusterVersion(clusterWithConfig(second)));
    assertThat(clusterVersion(clusterWithConfig(packDeterministically(firstMap))))
        .isEqualTo(clusterVersion(clusterWithConfig(packDeterministically(secondMap))));
  }

  // Reordering resources must not change their individual versions or their collection version.
  @Test
  public void resourceIterationOrderDoesNotChangeVersions() {
    final Snapshot first = snapshotWithClusters(FOO, BAR);
    final Snapshot second = snapshotWithClusters(BAR, FOO);
    assertThat(first.clusters().versionedResources()).isEqualTo(second.clusters().versionedResources());
    assertThat(first.clusters().version()).isEqualTo(second.clusters().version());
  }

  // The collection version must detect additions, updates to a named resource, and removals.
  @Test
  public void collectionVersionChangesWhenResourcesAreAddedUpdatedOrRemoved() {
    final String original = snapshotWithClusters(FOO).clusters().version();
    final Cluster changed = FOO.toBuilder().setType(Cluster.DiscoveryType.EDS).build();
    assertThat(snapshotWithClusters(FOO, BAR).clusters().version()).isNotEqualTo(original);
    assertThat(snapshotWithClusters(changed).clusters().version()).isNotEqualTo(original);
    assertThat(snapshotWithClusters().clusters().version()).isNotEqualTo(original);
  }

  // Fixed expected hashes catch accidental changes to the collection version encoding, including empty collections.
  @Test
  public void collectionVersionsMatchExpectedHashes() {
    assertThat(snapshotWithClusters(FOO).clusters().version())
        .isEqualTo("978462041baccdbf7cd293befd626f14c9ccea42dee5c4063b05bbcdc3ac4fd1");
    assertThat(snapshotWithClusters().clusters().version())
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  }

  // Changing cluster content must leave every other resource type's collection version unchanged.
  @Test
  public void changingClusterOnlyChangesClusterCollectionVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final Cluster changed = FOO.toBuilder().setConnectTimeout(Duration.newBuilder().setSeconds(5)).build();
    final Snapshot updated = snapshot(ImmutableList.of(changed), ENDPOINTS);
    for (final ResourceType type : ResourceType.values()) {
      if (type == ResourceType.CLUSTER) {
        assertThat(updated.version(type)).isNotEqualTo(original.version(type));
      } else {
        assertThat(updated.version(type)).isEqualTo(original.version(type));
      }
    }
  }

  // A reconnecting Delta client must not receive clusters whose content has not changed.
  @Test
  public void deltaReconnectDoesNotResendUnchangedClusters() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final String retainedVersion = original.clusters().versionedResources().get("foo").version();
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    final List<DeltaResponse> responses = new ArrayList<>();
    cache.createDeltaWatch(clusterRequest(retainedVersion), "", Collections.singletonMap("foo", retainedVersion),
        Collections.emptySet(), true, responses::add, false);
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    assertThat(responses).isEmpty();
  }

  // Updating one cluster must not resend an unchanged cluster alongside it.
  @Test
  public void deltaUpdateSendsOnlyChangedCluster() {
    final Snapshot original = snapshot(ImmutableList.of(FOO, BAR), ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final ImmutableMap<String, String> retained = ImmutableMap.of(
        "foo", original.clusters().versionedResources().get("foo").version(),
        "bar", original.clusters().versionedResources().get("bar").version());
    final List<DeltaResponse> responses = new ArrayList<>();
    cache.createDeltaWatch(clusterRequest(retained.get("foo")), original.clusters().version(), retained,
        Collections.emptySet(), true, responses::add, false);
    final Cluster changed = FOO.toBuilder().setType(Cluster.DiscoveryType.EDS).build();
    cache.setSnapshot("group", snapshot(ImmutableList.of(changed, BAR), ENDPOINTS));
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).containsOnlyKeys("foo");
    assertThat(responses.get(0).resources().get("foo").resource()).isEqualTo(changed);
    assertThat(responses.get(0).removedResources()).isEmpty();
  }

  // Removing a cluster must produce a Delta removal rather than silently leaving stale client state.
  @Test
  public void deltaUpdateReportsRemovedCluster() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final String retainedVersion = original.clusters().versionedResources().get("foo").version();
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<DeltaResponse> responses = new ArrayList<>();
    cache.createDeltaWatch(clusterRequest(retainedVersion), original.clusters().version(),
        Collections.singletonMap("foo", retainedVersion), Collections.emptySet(), true, responses::add, false);
    cache.setSnapshot("group", snapshot(ImmutableList.of(), ENDPOINTS));
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).isEmpty();
    assertThat(responses.get(0).removedResources()).containsExactly("foo");
  }

  // An EDS watch must stay open for identical content and respond when endpoint content changes.
  @Test
  public void sotwEdsOnlyRespondsWhenEndpointContentChanges() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final XdsRequest request = endpointRequest(original);
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(true, request, Collections.singleton("foo"), responses::add);
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    assertThat(responses).isEmpty();
    final ClusterLoadAssignment changed = ENDPOINTS.get(0).toBuilder()
        .setPolicy(ClusterLoadAssignment.Policy.newBuilder().setOverprovisioningFactor(UInt32Value.of(150))).build();
    final Snapshot updated = snapshot(CLUSTERS, ImmutableList.of(changed));
    cache.setSnapshot("group", updated);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).version()).isEqualTo(updated.endpoints().version());
    assertThat(responses.get(0).resources().toArray()).containsExactly(changed);
  }

  // Removing the last cluster must send an empty collection with the new collection version.
  @Test
  public void sotwClusterRemovalSendsEmptyCollection() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final XdsRequest request = XdsRequest.create(DiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(CLUSTER_TYPE_URL)
        .setVersionInfo(original.clusters().version()).build());
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(false, request, Collections.emptySet(), responses::add);
    final Snapshot removed = snapshot(ImmutableList.of(), ENDPOINTS);
    cache.setSnapshot("group", removed);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).isEmpty();
    assertThat(responses.get(0).version()).isEqualTo(removed.clusters().version());
  }

  // A new Delta subscription must receive the cluster even when the collection version is already known.
  @Test
  public void deltaNewSubscriptionReceivesClusterAtCurrentVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<DeltaResponse> responses = new ArrayList<>();
    final DeltaXdsRequest request = DeltaXdsRequest.create(DeltaDiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(CLUSTER_TYPE_URL)
        .addResourceNamesSubscribe("foo").build());
    cache.createDeltaWatch(request, original.clusters().version(), Collections.emptyMap(),
        Collections.singleton("foo"), false, responses::add, false);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).containsOnlyKeys("foo");
  }

  // A new SotW subscription must receive endpoints even when the collection version is already known.
  @Test
  public void sotwNewSubscriptionReceivesEndpointsAtCurrentVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(true, endpointRequest(original), Collections.emptySet(), responses::add);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources().toArray()).containsExactly(ENDPOINTS.get(0));
  }

  // Cluster warming must still receive EDS even when the endpoint content has not changed.
  @Test
  public void sotwWarmingReceivesEndpointsAtCurrentVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(true, endpointRequest(original), Collections.singleton("foo"), responses::add, true, false);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources().toArray()).containsExactly(ENDPOINTS.get(0));
  }

  private static Snapshot snapshotWithClusters(final Cluster... clusters) {
    return Snapshot.createWithContentHash(ImmutableList.copyOf(clusters), Collections.emptyList(),
        Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
  }

  private static String clusterVersion(final Cluster cluster) {
    return snapshotWithClusters(cluster).clusters().versionedResources().get(cluster.getName()).version();
  }

  private static Cluster clusterWithConfig(final Any config) {
    return FOO.toBuilder().setClusterType(Cluster.CustomClusterType.newBuilder().setTypedConfig(config)).build();
  }

  private static Metadata metadata(final String first, final String second) {
    final Value value = Value.newBuilder().setStringValue("value").build();
    return Metadata.newBuilder().putFilterMetadata("test", Struct.newBuilder()
        .putFields(first, value).putFields(second, value).build()).build();
  }

  private static Any packDeterministically(final Struct message) throws IOException {
    final byte[] bytes = new byte[message.getSerializedSize()];
    final CodedOutputStream output = CodedOutputStream.newInstance(bytes);
    output.useDeterministicSerialization();
    message.writeTo(output);
    output.checkNoSpaceLeft();
    return Any.pack(message).toBuilder().setValue(ByteString.copyFrom(bytes)).build();
  }

  private static DeltaXdsRequest clusterRequest(final String retainedVersion) {
    return DeltaXdsRequest.create(DeltaDiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(CLUSTER_TYPE_URL)
        .putInitialResourceVersions("foo", retainedVersion).build());
  }

  private static XdsRequest endpointRequest(final Snapshot snapshot) {
    return XdsRequest.create(DiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(ENDPOINT_TYPE_URL)
        .addResourceNames("foo").setVersionInfo(snapshot.endpoints().version()).build());
  }

  private static Snapshot snapshot(final List<Cluster> clusters, final List<ClusterLoadAssignment> endpoints) {
    return Snapshot.createWithContentHash(clusters, endpoints, LISTENERS, ROUTES, SECRETS);
  }
}
