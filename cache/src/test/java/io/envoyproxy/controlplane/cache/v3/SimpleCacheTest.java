package io.envoyproxy.controlplane.cache.v3;

import static io.envoyproxy.controlplane.cache.Resources.V3.CLUSTER_TYPE_URL;
import static io.envoyproxy.controlplane.cache.Resources.V3.ROUTE_TYPE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Sets;
import com.google.protobuf.BoolValue;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import io.envoyproxy.controlplane.cache.DeltaResponse;
import io.envoyproxy.controlplane.cache.DeltaXdsRequest;
import io.envoyproxy.controlplane.cache.NodeGroup;
import io.envoyproxy.controlplane.cache.Resources;
import io.envoyproxy.controlplane.cache.Response;
import io.envoyproxy.controlplane.cache.StatusInfo;
import io.envoyproxy.controlplane.cache.VersionedResource;
import io.envoyproxy.controlplane.cache.Watch;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.assertj.core.api.Assertions;
import org.junit.Test;

public class SimpleCacheTest {

  private static final boolean ADS = ThreadLocalRandom.current().nextBoolean();
  private static final String CLUSTER_NAME = "cluster0";
  private static final String SECONDARY_CLUSTER_NAME = "cluster1";
  private static final String LISTENER_NAME = "listener0";
  private static final String ROUTE_NAME = "route0";
  private static final String SECRET_NAME = "secret0";
  private static final String EXTENSION_CONFIG_NAME = "extensionConfig0";
  private static final String STRING_TYPE_URL = "type.googleapis.com/google.protobuf.StringValue";
  private static final String BOOL_TYPE_URL = "type.googleapis.com/google.protobuf.BoolValue";

  private static final String VERSION1 = UUID.randomUUID().toString();
  private static final String VERSION2 = UUID.randomUUID().toString();

  private static final Snapshot SNAPSHOT1 = Snapshot.create(
      ImmutableList.of(Cluster.newBuilder().setName(CLUSTER_NAME).build()),
      ImmutableList.of(ClusterLoadAssignment.getDefaultInstance()),
      ImmutableList.of(Listener.newBuilder().setName(LISTENER_NAME).build()),
      ImmutableList.of(RouteConfiguration.newBuilder().setName(ROUTE_NAME).build()),
      ImmutableList.of(Secret.newBuilder().setName(SECRET_NAME).build()),
      ImmutableList.of(TypedExtensionConfig.newBuilder().setName(EXTENSION_CONFIG_NAME).build()),
      VERSION1);

  private static final Snapshot SNAPSHOT2 = Snapshot.create(
      ImmutableList.of(Cluster.newBuilder().setName(CLUSTER_NAME).build()),
      ImmutableList.of(ClusterLoadAssignment.getDefaultInstance()),
      ImmutableList.of(Listener.newBuilder().setName(LISTENER_NAME).build()),
      ImmutableList.of(RouteConfiguration.newBuilder().setName(ROUTE_NAME).build()),
      ImmutableList.of(Secret.newBuilder().setName(SECRET_NAME).build()),
      ImmutableList.of(TypedExtensionConfig.newBuilder().setName(EXTENSION_CONFIG_NAME).build()),
      VERSION2);

  private static final Snapshot MULTIPLE_RESOURCES_SNAPSHOT2 = Snapshot.create(
      ImmutableList.of(Cluster.newBuilder().setName(CLUSTER_NAME).build(),
          Cluster.newBuilder().setName(SECONDARY_CLUSTER_NAME).build()),
      ImmutableList.of(ClusterLoadAssignment.newBuilder().setClusterName(CLUSTER_NAME).build(),
          ClusterLoadAssignment.newBuilder().setClusterName(SECONDARY_CLUSTER_NAME).build()),
      ImmutableList.of(Listener.newBuilder().setName(LISTENER_NAME).build()),
      ImmutableList.of(RouteConfiguration.newBuilder().setName(ROUTE_NAME).build()),
      ImmutableList.of(Secret.newBuilder().setName(SECRET_NAME).build()),
      ImmutableList.of(TypedExtensionConfig.newBuilder().setName(EXTENSION_CONFIG_NAME).build()),
      VERSION2);

  private static void assertThatWatchIsOpenWithNoResponses(WatchAndTracker watchAndTracker) {
    assertThat(watchAndTracker.watch.isCancelled()).isFalse();
    Assertions.assertThat(watchAndTracker.tracker.responses).isEmpty();
  }

  private static void assertThatWatchReceivesSnapshot(WatchAndTracker watchAndTracker, Snapshot snapshot) {
    Assertions.assertThat(watchAndTracker.tracker.responses).isNotEmpty();

    Response response = watchAndTracker.tracker.responses.getFirst();

    assertThat(response).isNotNull();
    assertThat(response.version()).isEqualTo(snapshot.version(watchAndTracker.watch.request().getTypeUrl()));
    assertThat(response.resources().toArray(new Message[0]))
        .containsExactlyElementsOf(snapshot.resources(watchAndTracker.watch.request().getTypeUrl()).values()
            .stream().map(VersionedResource::resource).collect(Collectors.toList()));
  }

  @Test
  public void invalidNamesListShouldReturnWatcherWithNoResponseInAdsMode() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    ResponseTracker responseTracker = new ResponseTracker();

    Watch watch = cache.createWatch(
        true,
        XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
            .addResourceNames("none")
            .build()),
        Collections.emptySet(),
        responseTracker);

    assertThatWatchIsOpenWithNoResponses(new WatchAndTracker(watch, responseTracker));
  }

  @Test
  public void invalidNamesListShouldReturnWatcherWithDefaultEmptyResponseInAdsModeAndAllowDefaultEmptyEdsUpdate() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    ResponseTracker responseTracker = new ResponseTracker();

    Watch watch = cache.createWatch(
        true,
        XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
            .addResourceNames("none")
            .build()),
        Collections.emptySet(),
        responseTracker,
        false,
        true);

    assertThat(watch.isCancelled()).isFalse();
    Assertions.assertThat(responseTracker.responses).isNotEmpty();
    Assertions.assertThat(responseTracker.responses.size()).isEqualTo(1);
    Message[] messages = responseTracker.responses.getFirst().resources().toArray(new Message[0]);

    assertThat(messages).containsExactlyElementsOf(
        Collections.singleton(ClusterLoadAssignment.newBuilder()
            .setClusterName("none").build()));
  }

  @Test
  public void invalidNamesListShouldReturnWatcherWithResponseInXdsMode() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    ResponseTracker responseTracker = new ResponseTracker();

    Watch watch = cache.createWatch(
        false,
        XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
            .addResourceNames("none")
            .build()),
        Collections.emptySet(),
        responseTracker);

    assertThat(watch.isCancelled()).isFalse();
    Assertions.assertThat(responseTracker.responses).isNotEmpty();
  }

  @Test
  public void successfullyWatchAllResourceTypesWithSetBeforeWatch() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      ResponseTracker responseTracker = new ResponseTracker();

      Watch watch = cache.createWatch(
          ADS,
          XdsRequest.create(DiscoveryRequest.newBuilder()
              .setNode(Node.getDefaultInstance())
              .setTypeUrl(typeUrl)
              .addAllResourceNames(SNAPSHOT1.resources(typeUrl).keySet())
              .build()),
          Collections.emptySet(),
          responseTracker);

      assertThat(watch.request().getTypeUrl()).isEqualTo(typeUrl);
      assertThat(watch.request().getResourceNamesList()).containsExactlyElementsOf(
          SNAPSHOT1.resources(typeUrl).keySet());

      assertThatWatchReceivesSnapshot(new WatchAndTracker(watch, responseTracker), SNAPSHOT1);
    }
  }

  @Test
  public void shouldSendEdsWhenClusterChangedButEdsVersionDidnt() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    ResponseTracker responseTracker = new ResponseTracker();

    Watch watch = cache.createWatch(
        ADS,
        XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setVersionInfo(VERSION1)
            .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
            .addAllResourceNames(SNAPSHOT1.resources(Resources.V3.ENDPOINT_TYPE_URL).keySet())
            .build()),
        Sets.newHashSet(""),
        responseTracker,
        true,
        false);

    assertThat(watch.request().getTypeUrl()).isEqualTo(Resources.V3.ENDPOINT_TYPE_URL);
    assertThat(watch.request().getResourceNamesList()).containsExactlyElementsOf(
        SNAPSHOT1.resources(Resources.V3.ENDPOINT_TYPE_URL).keySet());

    assertThatWatchReceivesSnapshot(new WatchAndTracker(watch, responseTracker), SNAPSHOT1);
  }

  @Test
  public void successfullyWatchAllResourceTypesWithSetAfterWatch() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    Map<String, WatchAndTracker> watches = Resources.V3.TYPE_URLS.stream()
        .collect(Collectors.toMap(
            typeUrl -> typeUrl,
            typeUrl -> {
              ResponseTracker responseTracker = new ResponseTracker();

              Watch watch = cache.createWatch(
                  ADS,
                  XdsRequest.create(DiscoveryRequest.newBuilder()
                      .setNode(Node.getDefaultInstance())
                      .setTypeUrl(typeUrl)
                      .addAllResourceNames(SNAPSHOT1.resources(typeUrl).keySet())
                      .build()),
                  Collections.emptySet(),
                  responseTracker);

              return new WatchAndTracker(watch, responseTracker);
            }));

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThatWatchReceivesSnapshot(watches.get(typeUrl), SNAPSHOT1);
    }
  }

  @Test
  public void customWatchesAreIsolatedByTypeUrlAndFollowBuiltIns() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());
    ResponseTracker tracker = new ResponseTracker();
    for (String typeUrl : ImmutableList.of(STRING_TYPE_URL, BOOL_TYPE_URL, CLUSTER_TYPE_URL)) {
      cache.createWatch(true, XdsRequest.create(DiscoveryRequest.newBuilder()
          .setTypeUrl(typeUrl).addResourceNames(CLUSTER_NAME).build()), Collections.emptySet(), tracker);
    }

    Snapshot snapshot = SNAPSHOT1
        .withCustomResources(STRING_TYPE_URL, ImmutableMap.of(
            CLUSTER_NAME, StringValue.of("value"), "other", StringValue.of("ignored")), VERSION1)
        .withCustomResources(BOOL_TYPE_URL, ImmutableMap.of(CLUSTER_NAME, BoolValue.of(true)), VERSION1);
    cache.setSnapshot(SingleNodeGroup.GROUP, snapshot);

    assertThat(tracker.responses.getFirst().request().getTypeUrl()).isEqualTo(CLUSTER_TYPE_URL);
    assertThat(tracker.responses).extracting(r -> r.request().getTypeUrl())
        .containsExactlyInAnyOrder(CLUSTER_TYPE_URL, STRING_TYPE_URL, BOOL_TYPE_URL);
    for (Response response : tracker.responses) {
      assertThat(response.resourceNames()).containsExactly(CLUSTER_NAME);
      assertThat(response.resources().toArray())
          .containsExactly(snapshot.resources(response.request().getTypeUrl()).get(CLUSTER_NAME).resource());
    }
    assertThat(cache.statusInfo(SingleNodeGroup.GROUP).numWatches()).isZero();
  }

  @Test
  public void customDeltaWatchReportsChangesAndRemovalsByExplicitName() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());
    DeltaXdsRequest request = DeltaXdsRequest.create(DeltaDiscoveryRequest.newBuilder()
        .setTypeUrl(STRING_TYPE_URL).build());
    LinkedList<DeltaResponse> responses = new LinkedList<>();
    cache.createDeltaWatch(request, "", Collections.emptyMap(), Collections.emptySet(), true, responses::add, false);
    assertThat(cache.clearSnapshot(SingleNodeGroup.GROUP)).isFalse();

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1.withCustomResources(STRING_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("one"), "b", StringValue.of("two")), VERSION1));
    DeltaResponse first = responses.removeFirst();
    assertThat(first.resources()).containsOnlyKeys("a", "b");
    Map<String, String> retained = ImmutableMap.of(
        "a", first.resources().get("a").version(), "b", first.resources().get("b").version());
    cache.createDeltaWatch(request, first.version(), retained, Collections.emptySet(), true, responses::add, false);

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1.withCustomResources(STRING_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("updated")), VERSION2));
    assertThat(responses).hasSize(1);
    DeltaResponse update = responses.getFirst();
    assertThat(update.version()).isEqualTo(VERSION2);
    assertThat(update.resources()).containsOnlyKeys("a");
    assertThat(update.resources().get("a").resource()).isEqualTo(StringValue.of("updated"));
    assertThat(update.removedResources()).containsExactly("b");

    // A reconnect that retains the latest content has no system version. Dropping the type must
    // still send a removal even though the next snapshot also reports an empty system version.
    cache.createDeltaWatch(request, "", ImmutableMap.of("a", update.resources().get("a").version()),
        Collections.emptySet(), true, responses::add, false);
    assertThat(responses).hasSize(1);
    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);
    assertThat(responses).hasSize(2);
    assertThat(responses.getLast().removedResources()).containsExactly("a");
    assertThat(cache.clearSnapshot(SingleNodeGroup.GROUP)).isTrue();
    assertThat(cache.statusInfo(SingleNodeGroup.GROUP)).isNull();
  }

  @Test
  public void successfullyWatchAllResourceTypesWithSetBeforeWatchWithRequestVersion() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    ResponseOrderTracker responseOrderTracker = new ResponseOrderTracker();

    HashMap<String, WatchAndTracker> watches = new HashMap<>();

    for (int i = 0; i < 2; ++i) {
      watches.putAll(Resources.V3.TYPE_URLS.stream()
          .collect(Collectors.toMap(
              typeUrl -> typeUrl,
              typeUrl -> {
                ResponseTracker responseTracker = new ResponseTracker();

                Watch watch = cache.createWatch(
                    ADS,
                    XdsRequest.create(DiscoveryRequest.newBuilder()
                        .setNode(Node.getDefaultInstance())
                        .setTypeUrl(typeUrl)
                        .setVersionInfo(SNAPSHOT1.version(typeUrl))
                        .addAllResourceNames(SNAPSHOT1.resources(typeUrl).keySet())
                        .build()),
                    SNAPSHOT2.resources(typeUrl).keySet(),
                    r -> {
                      responseTracker.accept(r);
                      responseOrderTracker.accept(r);
                    });

                return new WatchAndTracker(watch, responseTracker);
              }))
      );
    }

    // The request version matches the current snapshot version, so the watches shouldn't receive any responses.
    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThatWatchIsOpenWithNoResponses(watches.get(typeUrl));
    }

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT2);

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThatWatchReceivesSnapshot(watches.get(typeUrl), SNAPSHOT2);
    }

    // Verify that CDS and LDS always get triggered before EDS and RDS respectively.
    assertThat(responseOrderTracker.responseTypes).containsExactly(Resources.V3.CLUSTER_TYPE_URL,
        Resources.V3.CLUSTER_TYPE_URL, Resources.V3.ENDPOINT_TYPE_URL,
        Resources.V3.ENDPOINT_TYPE_URL, Resources.V3.LISTENER_TYPE_URL,
        Resources.V3.LISTENER_TYPE_URL, ROUTE_TYPE_URL, ROUTE_TYPE_URL,
        Resources.V3.SECRET_TYPE_URL, Resources.V3.SECRET_TYPE_URL,
        Resources.V3.EXTENSION_CONFIG_TYPE_URL, Resources.V3.EXTENSION_CONFIG_TYPE_URL);
  }

  @Test
  public void successfullyWatchAllResourceTypesWithSetBeforeWatchWithSameRequestVersionNewResourceHints() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, MULTIPLE_RESOURCES_SNAPSHOT2);

    // Set a watch for the current snapshot with the same version but with resource hints present
    // in the snapshot that the watch creator does not currently know about.
    //
    // Note how we're requesting the resources from MULTIPLE_RESOURCE_SNAPSHOT2 while claiming we
    // only know about the ones from SNAPSHOT2
    Map<String, WatchAndTracker> watches = Resources.V3.TYPE_URLS.stream()
        .collect(Collectors.toMap(
            typeUrl -> typeUrl,
            typeUrl -> {
              ResponseTracker responseTracker = new ResponseTracker();

              Watch watch = cache.createWatch(
                  ADS,
                  XdsRequest.create(DiscoveryRequest.newBuilder()
                      .setNode(Node.getDefaultInstance())
                      .setTypeUrl(typeUrl)
                      .setVersionInfo(MULTIPLE_RESOURCES_SNAPSHOT2.version(typeUrl))
                      .addAllResourceNames(MULTIPLE_RESOURCES_SNAPSHOT2.resources(typeUrl).keySet())
                      .build()),
                  SNAPSHOT2.resources(typeUrl).keySet(),
                  responseTracker);

              return new WatchAndTracker(watch, responseTracker);
            }));

    // The snapshot version matches for all resources, but for eds and cds there are new resources present
    // for the same version, so we expect the watches to trigger.
    assertThatWatchReceivesSnapshot(watches.remove(Resources.V3.CLUSTER_TYPE_URL),
        MULTIPLE_RESOURCES_SNAPSHOT2);
    assertThatWatchReceivesSnapshot(watches.remove(Resources.V3.ENDPOINT_TYPE_URL),
        MULTIPLE_RESOURCES_SNAPSHOT2);

    // Remaining watches should not trigger
    for (WatchAndTracker watchAndTracker : watches.values()) {
      assertThatWatchIsOpenWithNoResponses(watchAndTracker);
    }
  }

  @Test
  public void successfullyWatchAllResourceTypesWithSetBeforeWatchWithSameRequestVersionNewResourceHintsNoChange() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT2);

    // Set a watch for the current snapshot for the same version but with new resource hints not
    // present in the snapshot that the watch creator does not know about.
    //
    // Note that we're requesting the additional resources found in MULTIPLE_RESOURCE_SNAPSHOT2
    // while we only know about the resources found in SNAPSHOT2. Since SNAPSHOT2 is the current
    // snapshot, we have nothing to respond with for the new resources so we should not trigger
    // the watch.
    Map<String, WatchAndTracker> watches = Resources.V3.TYPE_URLS.stream()
        .collect(Collectors.toMap(
            typeUrl -> typeUrl,
            typeUrl -> {
              ResponseTracker responseTracker = new ResponseTracker();

              Watch watch = cache.createWatch(
                  ADS,
                  XdsRequest.create(DiscoveryRequest.newBuilder()
                      .setNode(Node.getDefaultInstance())
                      .setTypeUrl(typeUrl)
                      .setVersionInfo(SNAPSHOT2.version(typeUrl))
                      .addAllResourceNames(MULTIPLE_RESOURCES_SNAPSHOT2.resources(typeUrl).keySet())
                      .build()),
                  SNAPSHOT2.resources(typeUrl).keySet(),
                  responseTracker);

              return new WatchAndTracker(watch, responseTracker);
            }));

    // No watches should trigger since no new information will be returned
    for (WatchAndTracker watchAndTracker : watches.values()) {
      assertThatWatchIsOpenWithNoResponses(watchAndTracker);
    }
  }

  @Test
  public void setSnapshotWithVersionMatchingRequestShouldLeaveWatchOpenWithoutAdditionalResponse() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    Map<String, WatchAndTracker> watches = Resources.V3.TYPE_URLS.stream()
        .collect(Collectors.toMap(
            typeUrl -> typeUrl,
            typeUrl -> {
              ResponseTracker responseTracker = new ResponseTracker();

              Watch watch = cache.createWatch(
                  ADS,
                  XdsRequest.create(DiscoveryRequest.newBuilder()
                      .setNode(Node.getDefaultInstance())
                      .setTypeUrl(typeUrl)
                      .setVersionInfo(SNAPSHOT1.version(typeUrl))
                      .addAllResourceNames(SNAPSHOT1.resources(typeUrl).keySet())
                      .build()),
                  SNAPSHOT1.resources(typeUrl).keySet(),
                  responseTracker);

              return new WatchAndTracker(watch, responseTracker);
            }));

    // The request version matches the current snapshot version, so the watches shouldn't receive any responses.
    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThatWatchIsOpenWithNoResponses(watches.get(typeUrl));
    }

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    // The request version still matches the current snapshot version, so the watches shouldn't receive any responses.
    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThatWatchIsOpenWithNoResponses(watches.get(typeUrl));
    }
  }

  @Test
  public void watchesAreReleasedAfterCancel() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    Map<String, WatchAndTracker> watches = Resources.V3.TYPE_URLS.stream()
        .collect(Collectors.toMap(
            typeUrl -> typeUrl,
            typeUrl -> {
              ResponseTracker responseTracker = new ResponseTracker();

              Watch watch = cache.createWatch(
                  ADS,
                  XdsRequest.create(DiscoveryRequest.newBuilder()
                      .setNode(Node.getDefaultInstance())
                      .setTypeUrl(typeUrl)
                      .addAllResourceNames(SNAPSHOT1.resources(typeUrl).keySet())
                      .build()),
                  Collections.emptySet(),
                  responseTracker);

              return new WatchAndTracker(watch, responseTracker);
            }));

    StatusInfo statusInfo = cache.statusInfo(SingleNodeGroup.GROUP);

    assertThat(statusInfo.numWatches()).isEqualTo(watches.size());

    watches.values().forEach(w -> w.watch.cancel());

    assertThat(statusInfo.numWatches()).isZero();

    watches.values().forEach(w -> assertThat(w.watch.isCancelled()).isTrue());
  }

  @Test
  public void watchIsLeftOpenIfNotRespondedImmediately() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());
    cache.setSnapshot(SingleNodeGroup.GROUP, Snapshot.create(
        ImmutableList.of(), ImmutableList.of(), ImmutableList.of(), ImmutableList.of(), ImmutableList.of(), VERSION1));

    ResponseTracker responseTracker = new ResponseTracker();
    Watch watch = cache.createWatch(
        true,
        XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(ROUTE_TYPE_URL)
            .addAllResourceNames(Collections.singleton(ROUTE_NAME))
            .build()),
        Collections.singleton(ROUTE_NAME),
        responseTracker);

    assertThatWatchIsOpenWithNoResponses(new WatchAndTracker(watch, responseTracker));
  }

  @Test
  public void getSnapshot() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    assertThat(cache.getSnapshot(SingleNodeGroup.GROUP)).isEqualTo(SNAPSHOT1);
  }

  @Test
  public void clearSnapshot() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    assertThat(cache.clearSnapshot(SingleNodeGroup.GROUP)).isTrue();

    assertThat(cache.getSnapshot(SingleNodeGroup.GROUP)).isNull();
  }

  @Test
  public void clearSnapshotWithWatches() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    cache.setSnapshot(SingleNodeGroup.GROUP, SNAPSHOT1);

    // Create a watch with an arbitrary type URL and a versionInfo that matches the saved
    // snapshot, so the watch doesn't immediately close.
    final Watch watch = cache.createWatch(ADS, XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(CLUSTER_TYPE_URL)
            .setVersionInfo(SNAPSHOT1.version(CLUSTER_TYPE_URL))
            .build()),
        Collections.emptySet(),
        r -> {
        });

    // clearSnapshot should fail and the snapshot should be left untouched
    assertThat(cache.clearSnapshot(SingleNodeGroup.GROUP)).isFalse();
    assertThat(cache.getSnapshot(SingleNodeGroup.GROUP)).isEqualTo(SNAPSHOT1);
    assertThat(cache.statusInfo(SingleNodeGroup.GROUP)).isNotNull();

    watch.cancel();

    // now that the watch is gone we should be able to clear it
    assertThat(cache.clearSnapshot(SingleNodeGroup.GROUP)).isTrue();
    assertThat(cache.getSnapshot(SingleNodeGroup.GROUP)).isNull();
    assertThat(cache.statusInfo(SingleNodeGroup.GROUP)).isNull();
  }

  @Test
  public void groups() {
    SimpleCache<String> cache = new SimpleCache<>(new SingleNodeGroup());

    assertThat(cache.groups()).isEmpty();

    cache.createWatch(ADS, XdsRequest.create(DiscoveryRequest.newBuilder()
            .setNode(Node.getDefaultInstance())
            .setTypeUrl(CLUSTER_TYPE_URL)
            .build()),
        Collections.emptySet(),
        r -> {
        });

    assertThat(cache.groups()).containsExactly(SingleNodeGroup.GROUP);
  }

  private static class ResponseTracker implements Consumer<Response> {

    private final LinkedList<Response> responses = new LinkedList<>();

    @Override
    public void accept(Response response) {
      responses.add(response);
    }

  }

  private static class ResponseOrderTracker implements Consumer<Response> {

    private final LinkedList<String> responseTypes = new LinkedList<>();

    @Override
    public void accept(Response response) {
      responseTypes.add(response.request().getTypeUrl());
    }
  }

  private static class SingleNodeGroup implements NodeGroup<String> {

    private static final String GROUP = "node";

    @Override
    public String hash(Node node) {
      if (node == null) {
        throw new IllegalArgumentException("node");
      }

      return GROUP;
    }
  }

  private static class WatchAndTracker {

    final Watch watch;
    final ResponseTracker tracker;

    WatchAndTracker(Watch watch, ResponseTracker tracker) {
      this.watch = watch;
      this.tracker = tracker;
    }
  }
}
