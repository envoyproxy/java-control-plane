package io.envoyproxy.controlplane.server;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.LISTENER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.ROUTE_TYPE_URL;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.envoyproxy.controlplane.cache.v3.SimpleCache;
import io.envoyproxy.controlplane.cache.v3.Snapshot;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class V3DiscoveryServerDeltaReconnectIT {

  // Keep Envoy running across server restarts: skip unchanged wildcard resources, but apply real changes.
  @Test
  public void envoyRetainsUnchangedResourcesAndAppliesChangesOnReconnect() throws Exception {
    final Snapshot initial = snapshot("old", "1");
    final RecordingCallbacks first = new RecordingCallbacks();
    Server server = startServer(0, initial, first);
    final int port = server.getPort();
    try (EnvoyContainer envoy = new EnvoyContainer("envoy/ads.v3.delta.config.yaml", () -> port)) {
      envoy.start();
      final String admin = "http://" + envoy.getHost() + ":" + envoy.getMappedPort(EnvoyContainer.ADMIN_PORT);
      await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
        assertThat(first.hasAck(CLUSTER_TYPE_URL)).isTrue();
        assertThat(first.hasAck(LISTENER_TYPE_URL)).isTrue();
        assertThat(first.hasAck(ROUTE_TYPE_URL)).isTrue();
        assertResourceNames(admin, "old");
      });

      // A fresh cache and discovery server have no knowledge of the previous stream.
      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
      final RecordingCallbacks unchanged = new RecordingCallbacks();
      server = startServer(port, initial, unchanged);
      await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
        assertThat(unchanged.requests).anySatisfy(request -> {
          assertThat(request.getTypeUrl()).isEqualTo(CLUSTER_TYPE_URL);
          assertThat(request.getInitialResourceVersionsMap())
              .containsEntry("old", initial.clusters().versionedResources().get("old").version());
        });
        assertThat(unchanged.requests).anySatisfy(request -> {
          assertThat(request.getTypeUrl()).isEqualTo(LISTENER_TYPE_URL);
          assertThat(request.getInitialResourceVersionsMap())
              .containsEntry("old", initial.listeners().versionedResources().get("old").version());
        });
        // Named RDS subscriptions still require a response on reconnect.
        assertThat(unchanged.hasAck(ROUTE_TYPE_URL)).isTrue();
      });
      await().pollDelay(2, TimeUnit.SECONDS).atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
        assertThat(unchanged.responses).noneMatch(response ->
            response.getTypeUrl().equals(CLUSTER_TYPE_URL) || response.getTypeUrl().equals(LISTENER_TYPE_URL));
        assertResourceNames(admin, "old");
        assertThat(unchanged.requests).noneMatch(DeltaDiscoveryRequest::hasErrorDetail);
      });

      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
      final RecordingCallbacks changed = new RecordingCallbacks();
      server = startServer(port, snapshot("new", "2"), changed);
      await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
        assertResourceNames(admin, "new");
        assertThat(changed.responses).anySatisfy(response -> {
          assertThat(response.getTypeUrl()).isEqualTo(CLUSTER_TYPE_URL);
          assertThat(response.getRemovedResourcesList()).containsExactly("old");
        });
        assertThat(changed.responses).anySatisfy(response -> {
          assertThat(response.getTypeUrl()).isEqualTo(LISTENER_TYPE_URL);
          assertThat(response.getRemovedResourcesList()).containsExactly("old");
        });
        assertThat(changed.hasAck(CLUSTER_TYPE_URL)).isTrue();
        assertThat(changed.hasAck(LISTENER_TYPE_URL)).isTrue();
        assertThat(changed.requests).noneMatch(DeltaDiscoveryRequest::hasErrorDetail);
      });
    } finally {
      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static Snapshot snapshot(final String name, final String version) {
    return V3TestSnapshots.createSnapshotNoEds(true, true, name, "127.0.0.1", 8080,
        name, 10000, "route", version);
  }

  private static Server startServer(final int port, final Snapshot snapshot, final RecordingCallbacks callbacks)
      throws IOException {
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", snapshot);
    final V3DiscoveryServer discovery = new V3DiscoveryServer(callbacks, cache);
    return NettyServerBuilder.forPort(port).addService(discovery.getAggregatedDiscoveryServiceImpl()).build().start();
  }

  private static void assertResourceNames(final String admin, final String name) {
    assertThat(given().baseUri(admin).get("/clusters?format=json").jsonPath()
        .<String>getList("cluster_statuses.name")).contains(name).doesNotContain(name.equals("old") ? "new" : "old");
    assertThat(given().baseUri(admin).get("/listeners?format=json").jsonPath()
        .<String>getList("listener_statuses.name")).containsExactly(name);
  }

  private static final class RecordingCallbacks implements DiscoveryServerCallbacks {
    private final List<DeltaDiscoveryRequest> requests = new CopyOnWriteArrayList<>();
    private final List<DeltaDiscoveryResponse> responses = new CopyOnWriteArrayList<>();

    @Override
    public void onV3StreamRequest(final long streamId, final DiscoveryRequest request) {
      throw new AssertionError("Expected Delta xDS");
    }

    @Override
    public void onV3StreamDeltaRequest(final long streamId, final DeltaDiscoveryRequest request) {
      requests.add(request);
    }

    @Override
    public void onV3StreamDeltaResponse(final long streamId, final DeltaDiscoveryRequest request,
        final DeltaDiscoveryResponse response) {
      responses.add(response);
    }

    private boolean hasAck(final String type) {
      return requests.stream().anyMatch(request -> request.getTypeUrl().equals(type)
          && !request.getResponseNonce().isEmpty() && !request.hasErrorDetail());
    }
  }
}
