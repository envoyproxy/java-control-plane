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

public class V3DiscoveryServerAdsDeltaReconnectIT {

  // Keep Envoy running across xDS server restarts.
  @Test
  public void envoyRetainsUnchangedResourcesAndAppliesChangesOnReconnect() throws Exception {
    // Load the initial configuration into Envoy.
    final Snapshot initialState = snapshot("initial", "1");
    final XdsTrafficRecorder discoveryServerCallbacks_1 = new XdsTrafficRecorder();
    Server xdsServer = startXdsServer(0, initialState, discoveryServerCallbacks_1);
    final int port = xdsServer.getPort();

    try (EnvoyContainer envoy = new EnvoyContainer("envoy/ads.v3.delta.config.yaml", () -> port)) {
      envoy.start();
      final String adminEndpoint =
          "http://" + envoy.getHost() + ":" + envoy.getMappedPort(EnvoyContainer.ADMIN_PORT);
      await()
          .atMost(10, TimeUnit.SECONDS)
          .untilAsserted(
              () -> {
                assertThat(discoveryServerCallbacks_1.hasAck(CLUSTER_TYPE_URL)).isTrue();
                assertThat(discoveryServerCallbacks_1.hasAck(LISTENER_TYPE_URL)).isTrue();
                assertThat(discoveryServerCallbacks_1.hasAck(ROUTE_TYPE_URL)).isTrue();
                assertResourceNames(adminEndpoint, "initialCluster", "initialListener");
              });

      // Restart with the same configuration.
      assertThat(xdsServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      final XdsTrafficRecorder discoveryServerCallbacks_2 = new XdsTrafficRecorder();
      xdsServer = startXdsServer(port, initialState, discoveryServerCallbacks_2);
      // The RDS ACK confirms reconnection.
      await()
          .atMost(10, TimeUnit.SECONDS)
          .untilAsserted(
              () -> assertThat(discoveryServerCallbacks_2.hasAck(ROUTE_TYPE_URL)).isTrue());
      await()
          .pollDelay(2, TimeUnit.SECONDS)
          .atMost(5, TimeUnit.SECONDS)
          .untilAsserted(
              () -> {
                // Unchanged wildcard resources should not be resent.
                assertThat(discoveryServerCallbacks_2.responses)
                    .noneMatch(
                        response ->
                            response.getTypeUrl().equals(CLUSTER_TYPE_URL)
                                || response.getTypeUrl().equals(LISTENER_TYPE_URL));
                assertResourceNames(adminEndpoint, "initialCluster", "initialListener");
                assertThat(discoveryServerCallbacks_2.requests)
                    .noneMatch(DeltaDiscoveryRequest::hasErrorDetail);
              });

      // Restart with changed configuration.
      assertThat(xdsServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      final XdsTrafficRecorder discoveryServerCallbacks_3 = new XdsTrafficRecorder();
      xdsServer = startXdsServer(port, snapshot("new", "2"), discoveryServerCallbacks_3);
      await()
          .atMost(10, TimeUnit.SECONDS)
          .untilAsserted(
              () -> {
                // Envoy accepts the replacement resources.
                assertThat(discoveryServerCallbacks_3.hasAck(CLUSTER_TYPE_URL)).isTrue();
                assertThat(discoveryServerCallbacks_3.hasAck(LISTENER_TYPE_URL)).isTrue();
                assertResourceNames(adminEndpoint, "newCluster", "newListener");
                // The server must report resources deleted while Envoy was disconnected.
                assertThat(discoveryServerCallbacks_3.responses)
                    .anySatisfy(
                        response -> {
                          assertThat(response.getTypeUrl()).isEqualTo(CLUSTER_TYPE_URL);
                          assertThat(response.getRemovedResourcesList())
                              .containsExactly("initialCluster");
                        });
                assertThat(discoveryServerCallbacks_3.responses)
                    .anySatisfy(
                        response -> {
                          assertThat(response.getTypeUrl()).isEqualTo(LISTENER_TYPE_URL);
                          assertThat(response.getRemovedResourcesList())
                              .containsExactly("initialListener");
                        });
                assertThat(discoveryServerCallbacks_3.requests)
                    .noneMatch(DeltaDiscoveryRequest::hasErrorDetail);
              });
    } finally {
      xdsServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private Snapshot snapshot(final String prefix, final String version) {
    return V3TestSnapshots.createSnapshotNoEds(
        true,
        true,
        prefix + "Cluster",
        "127.0.0.1",
        8080,
        prefix + "Listener",
        10000,
        prefix + "Route",
        version);
  }

  private Server startXdsServer(
      final int port, final Snapshot snapshot, final XdsTrafficRecorder callbacks)
      throws IOException {
    final SimpleCache<String> cache = new SimpleCache<>(node -> "group");
    cache.setSnapshot("group", snapshot);
    final V3DiscoveryServer discovery = new V3DiscoveryServer(callbacks, cache);
    return NettyServerBuilder.forPort(port)
        .addService(discovery.getAggregatedDiscoveryServiceImpl())
        .build()
        .start();
  }

  private void assertResourceNames(
      final String admin, final String clusterName, final String listenerName) {
    assertThat(
            given()
                .baseUri(admin)
                .get("/clusters?format=json")
                .jsonPath()
                .<String>getList("cluster_statuses.name"))
        .containsExactlyInAnyOrder("ads_cluster", clusterName);
    assertThat(
            given()
                .baseUri(admin)
                .get("/listeners?format=json")
                .jsonPath()
                .<String>getList("listener_statuses.name"))
        .containsExactly(listenerName);
  }

  private static final class XdsTrafficRecorder implements DiscoveryServerCallbacks {
    private final List<DeltaDiscoveryRequest> requests = new CopyOnWriteArrayList<>();
    private final List<DeltaDiscoveryResponse> responses = new CopyOnWriteArrayList<>();

    @Override
    public void onV3StreamRequest(final long streamId, final DiscoveryRequest request) {
      throw new AssertionError("Expected Delta xDS!");
    }

    @Override
    public void onV3StreamDeltaRequest(final long streamId, final DeltaDiscoveryRequest request) {
      requests.add(request);
    }

    @Override
    public void onV3StreamDeltaResponse(
        final long streamId,
        final DeltaDiscoveryRequest request,
        final DeltaDiscoveryResponse response) {
      responses.add(response);
    }

    private boolean hasAck(final String type) {
      return requests.stream()
          .anyMatch(
              request ->
                  request.getTypeUrl().equals(type)
                      && !request.getResponseNonce().isEmpty()
                      && !request.hasErrorDetail());
    }
  }
}
