package io.envoyproxy.controlplane.cache.v3;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.ENDPOINT_TYPE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.envoyproxy.controlplane.cache.DeltaResponse;
import io.envoyproxy.controlplane.cache.DeltaXdsRequest;
import io.envoyproxy.controlplane.cache.Resources.ResourceType;
import io.envoyproxy.controlplane.cache.Response;
import io.envoyproxy.controlplane.cache.VersionedResource;
import io.envoyproxy.controlplane.cache.XdsRequest;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.Secret;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class SnapshotContentHashTest {
  private static final List<Cluster> CLUSTERS = ImmutableList.of(Cluster.newBuilder().setName("foo").build());
  private static final List<ClusterLoadAssignment> ENDPOINTS = ImmutableList.of(
      ClusterLoadAssignment.newBuilder().setClusterName("foo").build());
  private static final List<Listener> LISTENERS = ImmutableList.of(Listener.newBuilder().setName("listener").build());
  private static final List<RouteConfiguration> ROUTES = ImmutableList.of(
      RouteConfiguration.newBuilder().setName("routes").build());
  private static final List<Secret> SECRETS = ImmutableList.of(Secret.newBuilder().setName("secret").build());
  private static final List<TypedExtensionConfig> EXTENSIONS = ImmutableList.of(
      TypedExtensionConfig.newBuilder().setName("extension").build());

  @Test
  public void derivesAllVersionsFromContent() {
    final Snapshot first = snapshot(CLUSTERS, ENDPOINTS);
    final Snapshot second = Snapshot.createWithContentHash(CLUSTERS, ENDPOINTS, LISTENERS, ROUTES, SECRETS, EXTENSIONS);
    for (final ResourceType type : ResourceType.values()) {
      if (type != ResourceType.EXTENSION_CONFIG) {
        assertThat(first.version(type)).isEqualTo(second.version(type));
      }
      assertThat(second.version(type)).matches("[0-9a-f]{64}");
      for (final VersionedResource<?> actual : second.versionedResources(type).values()) {
        assertThat(actual.version()).isEqualTo(
            VersionedResource.createWithContentHash(actual.resource()).version());
      }
    }
    assertThat(first.extensionConfigs().resources()).isEmpty();
    assertThat(second.clusters().resources()).containsExactlyEntriesOf(ImmutableMap.of("foo", CLUSTERS.get(0)));
    assertThat(second.endpoints().resources()).containsExactlyEntriesOf(ImmutableMap.of("foo", ENDPOINTS.get(0)));
    assertThat(second.listeners().resources()).containsExactlyEntriesOf(ImmutableMap.of("listener", LISTENERS.get(0)));
    assertThat(second.routes().resources()).containsExactlyEntriesOf(ImmutableMap.of("routes", ROUTES.get(0)));
    assertThat(second.secrets().resources()).containsExactlyEntriesOf(ImmutableMap.of("secret", SECRETS.get(0)));
    assertThat(second.extensionConfigs().resources())
        .containsExactlyEntriesOf(ImmutableMap.of("extension", EXTENSIONS.get(0)));
  }

  @Test
  public void changesOnlyVersionTheAffectedResourceType() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final Cluster changed = CLUSTERS.get(0).toBuilder().setConnectTimeout(Duration.newBuilder().setSeconds(5)).build();
    final Snapshot updated = snapshot(ImmutableList.of(changed), ENDPOINTS);
    for (final ResourceType type : ResourceType.values()) {
      if (type == ResourceType.CLUSTER) {
        assertThat(updated.version(type)).isNotEqualTo(original.version(type));
      } else {
        assertThat(updated.version(type)).isEqualTo(original.version(type));
      }
    }
  }

  @Test
  public void deltaReconnectSuppressesUnchangedResources() {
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

  @Test
  public void deltaSendsOnlyChangedResource() {
    final Cluster bar = Cluster.newBuilder().setName("bar").build();
    final Snapshot original = snapshot(ImmutableList.of(CLUSTERS.get(0), bar), ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final ImmutableMap<String, String> retained = ImmutableMap.of(
        "foo", original.clusters().versionedResources().get("foo").version(),
        "bar", original.clusters().versionedResources().get("bar").version());
    final List<DeltaResponse> responses = new ArrayList<>();
    cache.createDeltaWatch(clusterRequest(retained.get("foo")), original.clusters().version(), retained,
        Collections.emptySet(), true, responses::add, false);
    final Cluster changed = CLUSTERS.get(0).toBuilder().setType(Cluster.DiscoveryType.EDS).build();
    cache.setSnapshot("group", snapshot(ImmutableList.of(changed, bar), ENDPOINTS));
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).containsOnlyKeys("foo");
    assertThat(responses.get(0).resources().get("foo").resource()).isEqualTo(changed);
    assertThat(responses.get(0).removedResources()).isEmpty();
  }

  @Test
  public void deltaReportsRemovedResource() {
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

  @Test
  public void sotwEdsSuppressesUnchangedSnapshotAndDeliversChanges() {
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

  @Test
  public void sotwClusterRemovalDeliversEmptySnapshot() {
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

  @Test
  public void deltaSubscriptionWorksWithUnchangedCollectionVersion() {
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

  @Test
  public void sotwSubscriptionWorksWithUnchangedCollectionVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(true, endpointRequest(original), Collections.emptySet(), responses::add);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources().toArray()).containsExactly(ENDPOINTS.get(0));
  }

  @Test
  public void sotwEdsWarmingWorksWithUnchangedCollectionVersion() {
    final Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    final List<Response> responses = new ArrayList<>();
    cache.createWatch(true, endpointRequest(original), Collections.singleton("foo"), responses::add, true, false);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources().toArray()).containsExactly(ENDPOINTS.get(0));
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
