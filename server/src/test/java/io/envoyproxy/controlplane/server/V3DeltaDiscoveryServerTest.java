package io.envoyproxy.controlplane.server;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.LISTENER_TYPE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import io.envoyproxy.controlplane.cache.v3.SimpleCache;
import io.envoyproxy.controlplane.cache.v3.Snapshot;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class V3DeltaDiscoveryServerTest {
  private static final Cluster FOO = Cluster.newBuilder().setName("foo").build();
  private static final Cluster BAR = Cluster.newBuilder().setName("bar").build();
  private static final Node NODE = Node.newBuilder().setId("client").build();

  @Parameterized.Parameters(name = "ADS={0}")
  public static Iterable<Object[]> transports() {
    return Arrays.asList(new Object[][] {{true}, {false}});
  }

  private final boolean ads;
  private final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
  private final V3DiscoveryServer server = new V3DiscoveryServer(cache);
  private final List<DeltaDiscoveryResponse> responses = new ArrayList<>();

  public V3DeltaDiscoveryServerTest(final boolean ads) {
    this.ads = ads;
  }

  // Each resource type restores its own retained versions, even when resource names overlap.
  @Test
  public void unchangedResourcesAreNotResentOnReconnect() {
    final Listener listener = Listener.newBuilder().setName("foo").build();
    final Snapshot current = Snapshot.create(ImmutableList.of(FOO), Collections.emptyList(),
        ImmutableList.of(listener), Collections.emptyList(), Collections.emptyList(), "snapshot");
    cache.setSnapshot("group", current);
    final StreamObserver<DeltaDiscoveryRequest> clusters = stream(CLUSTER_TYPE_URL);
    clusters.onNext(request(CLUSTER_TYPE_URL)
        .putInitialResourceVersions("foo", version(current, "foo")).build());
    final StreamObserver<DeltaDiscoveryRequest> listeners = ads ? clusters : stream(LISTENER_TYPE_URL);
    listeners.onNext(request(LISTENER_TYPE_URL).putInitialResourceVersions("foo",
        current.listeners().versionedResources().get("foo").version()).build());
    assertThat(responses).isEmpty();
  }

  // Reconcile retained resources with the snapshot, including deletions while the server was unavailable.
  @Test
  public void reconnectSendsChangesAndRemovalsOnly() {
    final Cluster removed = Cluster.newBuilder().setName("removed").build();
    final Snapshot previous = snapshot(FOO, BAR, removed);
    final Cluster changed = FOO.toBuilder().setAltStatName("updated").build();
    final Cluster added = Cluster.newBuilder().setName("added").build();
    cache.setSnapshot("group", snapshot(changed, BAR, added));
    stream(CLUSTER_TYPE_URL).onNext(request(CLUSTER_TYPE_URL)
        .putInitialResourceVersions("foo", version(previous, "foo"))
        .putInitialResourceVersions("bar", version(previous, "bar"))
        .putInitialResourceVersions("removed", version(previous, "removed")).build());
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).getResourcesList()).extracting(Resource::getName)
        .containsExactlyInAnyOrder("foo", "added");
    assertThat(responses.get(0).getRemovedResourcesList()).containsExactly("removed");
  }

  // Explicit subscriptions still require a reply; unsubscribed resources must not produce removals.
  @Test
  public void reconnectHonorsSubscriptionChanges() {
    final Snapshot current = snapshot(BAR);
    cache.setSnapshot("group", current);
    stream(CLUSTER_TYPE_URL).onNext(request(CLUSTER_TYPE_URL)
        .putInitialResourceVersions("foo", "retained")
        .putInitialResourceVersions("bar", version(current, "bar"))
        .addResourceNamesUnsubscribe("foo").addResourceNamesSubscribe("bar").build());
    assertThat(responses).hasSize(1);
    assertThat(responses.get(0).getResourcesList()).extracting(Resource::getName).containsExactly("bar");
    assertThat(responses.get(0).getRemovedResourcesList()).isEmpty();
  }

  private StreamObserver<DeltaDiscoveryRequest> stream(final String type) {
    final StreamObserver<DeltaDiscoveryResponse> observer = new StreamObserver<DeltaDiscoveryResponse>() {
      @Override
      public void onNext(final DeltaDiscoveryResponse response) {
        responses.add(response);
      }

      @Override
      public void onError(final Throwable error) {
        throw new AssertionError(error);
      }

      @Override
      public void onCompleted() {
      }
    };
    if (ads) {
      return server.getAggregatedDiscoveryServiceImpl().deltaAggregatedResources(observer);
    }
    return type.equals(CLUSTER_TYPE_URL)
        ? server.getClusterDiscoveryServiceImpl().deltaClusters(observer)
        : server.getListenerDiscoveryServiceImpl().deltaListeners(observer);
  }

  private static Snapshot snapshot(final Cluster... clusters) {
    return Snapshot.create(ImmutableList.copyOf(clusters), Collections.emptyList(),
        Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), "snapshot");
  }

  private static String version(final Snapshot snapshot, final String name) {
    return snapshot.clusters().versionedResources().get(name).version();
  }

  private static DeltaDiscoveryRequest.Builder request(final String type) {
    return DeltaDiscoveryRequest.newBuilder().setNode(NODE).setTypeUrl(type);
  }
}
