package io.envoyproxy.controlplane.cache.v3;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.ENDPOINT_TYPE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.protobuf.Duration;
import com.google.protobuf.UInt32Value;
import io.envoyproxy.controlplane.cache.DeltaResponse;
import io.envoyproxy.controlplane.cache.DeltaXdsRequest;
import io.envoyproxy.controlplane.cache.Resources.ResourceType;
import io.envoyproxy.controlplane.cache.Response;
import io.envoyproxy.controlplane.cache.SnapshotResources;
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
    Snapshot first = snapshot(CLUSTERS, ENDPOINTS);
    Snapshot second = Snapshot.createWithContentHash(CLUSTERS, ENDPOINTS, LISTENERS, ROUTES, SECRETS, EXTENSIONS);
    for (ResourceType type : ResourceType.values()) {
      if (type != ResourceType.EXTENSION_CONFIG) {
        assertThat(first.version(type)).isEqualTo(second.version(type));
      }
      assertThat(second.version(type)).matches("[0-9a-f]{64}");
      for (VersionedResource<?> actual : second.versionedResources(type).values()) {
        assertThat(actual.version()).isEqualTo(
            VersionedResource.createWithContentHash(actual.resource()).version());
      }
    }
    assertThat(first.extensionConfigs().resources()).isEmpty();
    assertThat(second.extensionConfigs().resources()).containsEntry("extension", EXTENSIONS.get(0));
  }

  @Test
  public void changesOnlyVersionTheAffectedResourceType() {
    Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    Cluster changed = CLUSTERS.get(0).toBuilder().setConnectTimeout(Duration.newBuilder().setSeconds(5)).build();
    Snapshot updated = snapshot(ImmutableList.of(changed), ENDPOINTS);
    for (ResourceType type : ResourceType.values()) {
      if (type == ResourceType.CLUSTER) {
        assertThat(updated.version(type)).isNotEqualTo(original.version(type));
      } else {
        assertThat(updated.version(type)).isEqualTo(original.version(type));
      }
    }
  }

  @Test
  public void preparedCollectionsAllowMigrationOneResourceTypeAtATime() {
    SnapshotResources<Cluster> clusters = SnapshotResources.createWithContentHash(CLUSTERS);
    SnapshotResources<ClusterLoadAssignment> endpoints = SnapshotResources.create(ENDPOINTS, "legacy-eds");
    SnapshotResources<Listener> listeners = SnapshotResources.create(LISTENERS, "legacy-lds");
    SnapshotResources<RouteConfiguration> routes = SnapshotResources.create(ROUTES, "legacy-rds");
    SnapshotResources<Secret> secrets = SnapshotResources.create(SECRETS, "legacy-sds");
    Snapshot withoutExtensions = Snapshot.create(clusters, endpoints, listeners, routes, secrets);
    SnapshotResources<TypedExtensionConfig> extensions = SnapshotResources.create(EXTENSIONS, "legacy-ecds");
    Snapshot withExtensions = Snapshot.create(clusters, endpoints, listeners, routes, secrets, extensions);
    for (Snapshot result : ImmutableList.of(withoutExtensions, withExtensions)) {
      assertThat(result.clusters()).isSameAs(clusters);
      assertThat(result.endpoints()).isSameAs(endpoints);
      assertThat(result.listeners()).isSameAs(listeners);
      assertThat(result.routes()).isSameAs(routes);
      assertThat(result.secrets()).isSameAs(secrets);
      assertThat(result.endpoints().version()).isEqualTo("legacy-eds");
      assertThat(result.endpoints().versionedResources().get("foo").version())
          .isEqualTo(VersionedResource.create(ENDPOINTS.get(0)).version());
    }
    assertThat(withoutExtensions.extensionConfigs().resources()).isEmpty();
    assertThat(withExtensions.extensionConfigs()).isSameAs(extensions);
  }

  @Test
  public void deltaReconnectSuppressesUnchangedResourcesAndDeliversChanges() {
    Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    String retainedVersion = original.clusters().versionedResources().get("foo").version();
    SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    DeltaXdsRequest request = DeltaXdsRequest.create(DeltaDiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test"))
        .setTypeUrl(CLUSTER_TYPE_URL).putInitialResourceVersions("foo", retainedVersion).build());
    List<DeltaResponse> responses = new ArrayList<>();
    cache.createDeltaWatch(request, "", Collections.singletonMap("foo", retainedVersion),
        Collections.emptySet(), true, responses::add, false);
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    assertThat(responses).isEmpty();

    Cluster changed = CLUSTERS.get(0).toBuilder().setType(Cluster.DiscoveryType.EDS).build();
    Snapshot updated = snapshot(ImmutableList.of(changed), ENDPOINTS);
    cache.setSnapshot("group", updated);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources().get("foo").resource()).isEqualTo(changed);

    String changedVersion = responses.get(0).resources().get("foo").version();
    responses.clear();
    cache.createDeltaWatch(request, updated.clusters().version(), Collections.singletonMap("foo", changedVersion),
        Collections.emptySet(), true, responses::add, false);
    cache.setSnapshot("group", snapshot(ImmutableList.of(), ENDPOINTS));
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).removedResources()).containsExactly("foo");
  }

  @Test
  public void sotwEdsSuppressesUnchangedSnapshotAndDeliversChanges() {
    Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    XdsRequest request = XdsRequest.create(DiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test"))
        .setTypeUrl(ENDPOINT_TYPE_URL).addResourceNames("foo")
        .setVersionInfo(original.endpoints().version()).build());
    List<Response> responses = new ArrayList<>();
    cache.createWatch(true, request, Collections.singleton("foo"), responses::add);
    cache.setSnapshot("group", snapshot(CLUSTERS, ENDPOINTS));
    assertThat(responses).isEmpty();
    ClusterLoadAssignment changed = ENDPOINTS.get(0).toBuilder()
        .setPolicy(ClusterLoadAssignment.Policy.newBuilder().setOverprovisioningFactor(UInt32Value.of(150))).build();
    Snapshot updated = snapshot(CLUSTERS, ImmutableList.of(changed));
    cache.setSnapshot("group", updated);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).version()).isEqualTo(updated.endpoints().version());
    assertThat(responses.get(0).resources().toArray()).containsExactly(changed);
  }

  @Test
  public void sotwClusterRemovalDeliversEmptySnapshot() {
    Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    XdsRequest request = XdsRequest.create(DiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(CLUSTER_TYPE_URL)
        .setVersionInfo(original.clusters().version()).build());
    List<Response> responses = new ArrayList<>();
    cache.createWatch(false, request, Collections.emptySet(), responses::add);
    Snapshot removed = snapshot(ImmutableList.of(), ENDPOINTS);
    cache.setSnapshot("group", removed);
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).resources()).isEmpty();
    assertThat(responses.get(0).version()).isEqualTo(removed.clusters().version());
  }

  @Test
  public void unchangedVersionsStillAllowSubscriptionsAndEdsWarming() {
    Snapshot original = snapshot(CLUSTERS, ENDPOINTS);
    SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", original);
    List<DeltaResponse> delta = new ArrayList<>();
    DeltaXdsRequest deltaRequest = DeltaXdsRequest.create(DeltaDiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(CLUSTER_TYPE_URL)
        .addResourceNamesSubscribe("foo").build());
    cache.createDeltaWatch(deltaRequest, original.clusters().version(), Collections.emptyMap(),
        Collections.singleton("foo"), false, delta::add, false);
    assertThat(delta).hasSize(1);

    XdsRequest edsRequest = XdsRequest.create(DiscoveryRequest.newBuilder()
        .setNode(Node.newBuilder().setId("test")).setTypeUrl(ENDPOINT_TYPE_URL)
        .addResourceNames("foo").setVersionInfo(original.endpoints().version()).build());
    List<Response> sotw = new ArrayList<>();
    cache.createWatch(true, edsRequest, Collections.emptySet(), sotw::add);
    assertThat(sotw).hasSize(1);
    sotw.clear();
    cache.createWatch(true, edsRequest, Collections.singleton("foo"), sotw::add, true, false);
    assertThat(sotw).hasSize(1);
  }

  private static Snapshot snapshot(List<Cluster> clusters, List<ClusterLoadAssignment> endpoints) {
    return Snapshot.createWithContentHash(clusters, endpoints, LISTENERS, ROUTES, SECRETS);
  }
}
