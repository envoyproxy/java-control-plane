package io.envoyproxy.controlplane.server;

import static io.envoyproxy.envoy.config.core.v3.ApiVersion.V3;
import static java.lang.String.format;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.google.common.base.Strings;
import com.google.common.collect.HashBasedTable;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableTable;
import com.google.common.collect.Table;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import io.envoyproxy.controlplane.cache.ConfigWatcher;
import io.envoyproxy.controlplane.cache.DeltaResponse;
import io.envoyproxy.controlplane.cache.DeltaWatch;
import io.envoyproxy.controlplane.cache.DeltaXdsRequest;
import io.envoyproxy.controlplane.cache.Resources;
import io.envoyproxy.controlplane.cache.Response;
import io.envoyproxy.controlplane.cache.TestResources;
import io.envoyproxy.controlplane.cache.Watch;
import io.envoyproxy.controlplane.cache.WatchCancelledException;
import io.envoyproxy.controlplane.cache.XdsRequest;
import io.envoyproxy.controlplane.cache.v3.SimpleCache;
import io.envoyproxy.controlplane.cache.v3.Snapshot;
import io.envoyproxy.controlplane.server.exception.RequestException;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.Node;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.Secret;
import io.envoyproxy.envoy.service.cluster.v3.ClusterDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.cluster.v3.ClusterDiscoveryServiceGrpc.ClusterDiscoveryServiceStub;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.discovery.v3.AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceStub;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DeltaDiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.DiscoveryRequest;
import io.envoyproxy.envoy.service.discovery.v3.DiscoveryResponse;
import io.envoyproxy.envoy.service.discovery.v3.Resource;
import io.envoyproxy.envoy.service.endpoint.v3.EndpointDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.endpoint.v3.EndpointDiscoveryServiceGrpc.EndpointDiscoveryServiceStub;
import io.envoyproxy.envoy.service.extension.v3.ExtensionConfigDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.extension.v3.ExtensionConfigDiscoveryServiceGrpc.ExtensionConfigDiscoveryServiceStub;
import io.envoyproxy.envoy.service.listener.v3.ListenerDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.listener.v3.ListenerDiscoveryServiceGrpc.ListenerDiscoveryServiceStub;
import io.envoyproxy.envoy.service.route.v3.RouteDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.route.v3.RouteDiscoveryServiceGrpc.RouteDiscoveryServiceStub;
import io.envoyproxy.envoy.service.secret.v3.SecretDiscoveryServiceGrpc;
import io.envoyproxy.envoy.service.secret.v3.SecretDiscoveryServiceGrpc.SecretDiscoveryServiceStub;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcServerRule;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.assertj.core.api.Condition;
import org.junit.Rule;
import org.junit.Test;

public class V3DiscoveryServerTest {

  private static final boolean ADS = ThreadLocalRandom.current().nextBoolean();

  private static final String CLUSTER_NAME  = "cluster0";
  private static final String LISTENER_NAME = "listener0";
  private static final String ROUTE_NAME    = "route0";
  private static final String SECRET_NAME   = "secret0";
  private static final String EXTENSION_CONFIG_NAME = "extensionConfig0";
  private static final String CUSTOM_TYPE_URL = Any.pack(StringValue.getDefaultInstance()).getTypeUrl();

  private static final int ENDPOINT_PORT = Ports.getAvailablePort();
  private static final int LISTENER_PORT = Ports.getAvailablePort();

  private static final Node NODE = Node.newBuilder()
      .setId("test-id")
      .setCluster("test-cluster")
      .build();

  private static final String VERSION = Integer.toString(ThreadLocalRandom.current().nextInt(1, 1000));

  private static final Cluster CLUSTER = TestResources.createCluster(CLUSTER_NAME);
  private static final ClusterLoadAssignment
      ENDPOINT = TestResources.createEndpoint(CLUSTER_NAME, ENDPOINT_PORT);
  private static final Listener
      LISTENER = TestResources.createListener(ADS, false, V3, V3, LISTENER_NAME, LISTENER_PORT,
      ROUTE_NAME);
  private static final RouteConfiguration ROUTE = TestResources.createRoute(ROUTE_NAME,
      CLUSTER_NAME);
  private static final Secret SECRET = TestResources.createSecret(SECRET_NAME);
  private static final TypedExtensionConfig
      EXTENSION_CONFIG = TestResources.createExtensionConfig(EXTENSION_CONFIG_NAME);

  @Rule
  public final GrpcServerRule grpcServer = new GrpcServerRule().directExecutor();

  @Test
  public void customResourceNamesSurviveAdsAcknowledgements() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    RecordingObserver<DiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DiscoveryRequest> requests = adsStub(cache).streamAggregatedResources(responses);
    DiscoveryRequest request = DiscoveryRequest.newBuilder().setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL)
        .addResourceNames("a").build();
    requests.onNext(request);
    requests.onNext(DiscoveryRequest.newBuilder().setNode(NODE).setTypeUrl(Resources.V3.CLUSTER_TYPE_URL).build());

    Snapshot snapshot = Snapshot.create(ImmutableList.of(CLUSTER), ImmutableList.of(ENDPOINT), ImmutableList.of(),
        ImmutableList.of(), ImmutableList.of(), "c1");
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("other")), "v1"));
    assertThat(responses.values).extracting(DiscoveryResponse::getTypeUrl)
        .containsExactly(Resources.V3.CLUSTER_TYPE_URL, CUSTOM_TYPE_URL);
    DiscoveryResponse first = responses.values.get(1);
    assertThat(first.getVersionInfo()).isEqualTo("v1");
    assertThat(first.getResourcesList()).containsExactly(Any.pack(StringValue.of("first")));

    // The message has no name field. An ACK must use its snapshot key to avoid replaying it.
    requests.onNext(request.toBuilder().setResponseNonce(first.getNonce()).setVersionInfo("v1").build());
    assertThat(responses.values).hasSize(2);
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("second"), "b", StringValue.of("other")), "v2"));
    DiscoveryResponse second = responses.values.get(2);
    assertThat(second.getResourcesList()).containsExactly(Any.pack(StringValue.of("second")));

    // Expanding to a wildcard returns the full state even at the same version.
    requests.onNext(request.toBuilder().clearResourceNames().addResourceNames("*")
        .setResponseNonce(second.getNonce()).setVersionInfo("v2").build());
    assertThat(responses.values).hasSize(4);
    DiscoveryResponse expanded = responses.values.get(3);
    assertThat(expanded.getResourcesList()).containsExactlyInAnyOrder(
        Any.pack(StringValue.of("second")), Any.pack(StringValue.of("other")));

    // Rejecting the expansion must not immediately send the same response again.
    requests.onNext(request.toBuilder().clearResourceNames().addResourceNames("*")
        .setResponseNonce(expanded.getNonce()).setVersionInfo("v2")
        .setErrorDetail(com.google.rpc.Status.newBuilder().setMessage("rejected")).build());
    assertThat(responses.values).hasSize(4);

    // Narrowing and re-expanding with the same nonce must replay the dropped resource.
    DiscoveryRequest narrowed = request.toBuilder().setResponseNonce(expanded.getNonce()).setVersionInfo("v2").build();
    requests.onNext(narrowed);
    assertThat(responses.values).hasSize(4);
    requests.onNext(narrowed.toBuilder().addResourceNames("b").build());
    assertThat(responses.values).hasSize(5);
    assertThat(responses.values.get(4).getResourcesList()).containsExactlyElementsOf(expanded.getResourcesList());

    // Clearing an explicit subscription unsubscribes from this type.
    requests.onNext(narrowed.toBuilder().clearResourceNames().setResponseNonce(responses.values.get(4).getNonce())
        .build());
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("third")), "v3"));
    assertThat(responses.error).isNull();
    assertThat(responses.values).hasSize(5);
    requests.onCompleted();
  }

  @Test
  public void customDeltaSubscriptionStaysNamedAfterAck() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    Snapshot snapshot = Snapshot.createEmpty("1");
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("other")), "v1"));
    RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DeltaDiscoveryRequest> requests = adsStub(cache).deltaAggregatedResources(responses);
    DeltaDiscoveryRequest request = DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build();
    requests.onNext(request.toBuilder().addResourceNamesSubscribe("a").build());

    DeltaDiscoveryResponse first = responses.values.get(0);
    assertThat(first.getTypeUrl()).isEqualTo(CUSTOM_TYPE_URL);
    assertThat(first.getResourcesList()).extracting(Resource::getName).containsExactly("a");
    assertThat(first.getResources(0).getResource()).isEqualTo(Any.pack(StringValue.of("first")));

    // An explicit resubscription requests a replay even when the client just ACKed the resource.
    requests.onNext(request.toBuilder().setResponseNonce(first.getNonce()).addResourceNamesSubscribe("a").build());
    assertThat(responses.values).hasSize(2);
    DeltaDiscoveryResponse replay = responses.values.get(1);
    assertThat(replay.getResourcesList()).containsExactlyElementsOf(first.getResourcesList());
    // A replay requested before the ACK must survive it, too.
    requests.onNext(request.toBuilder().addResourceNamesSubscribe("a").build());
    requests.onNext(request.toBuilder().setResponseNonce(replay.getNonce()).build());
    assertThat(responses.values).hasSize(3);
    assertThat(responses.values.get(2).getResourcesList()).containsExactlyElementsOf(first.getResourcesList());
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(2).getNonce()).build());
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("b", StringValue.of("changed")), "v2"));
    assertThat(responses.values).hasSize(4);
    assertThat(responses.values.get(3).getResourcesList()).isEmpty();
    assertThat(responses.values.get(3).getRemovedResourcesList()).containsExactly("a");
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(3).getNonce()).build());
    assertThat(responses.values).hasSize(4);
    requests.onNext(request.toBuilder().addResourceNamesUnsubscribe("a").build());
    assertThat(responses.error).isNull();
    assertThat(cache.clearSnapshot(NODE.getId())).isTrue();
    requests.onCompleted();
  }

  @Test
  public void customDeltaWildcardAddedBeforeAckStillCoversUnsubscribedNames() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    Snapshot snapshot = Snapshot.createEmpty("1");
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("other")), "v1"));
    RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DeltaDiscoveryRequest> requests = adsStub(cache).deltaAggregatedResources(responses);
    DeltaDiscoveryRequest request = DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build();
    requests.onNext(request.toBuilder().addResourceNamesSubscribe("a").build());
    DeltaDiscoveryResponse first = responses.values.get(0);
    assertThat(first.getResourcesList()).extracting(Resource::getName).containsExactly("a");

    requests.onNext(request.toBuilder().addResourceNamesSubscribe("*").build());
    assertThat(responses.values).hasSize(1);
    requests.onNext(request.toBuilder().setResponseNonce(first.getNonce()).build());
    assertThat(responses.values).hasSize(2);
    DeltaDiscoveryResponse expanded = responses.values.get(1);
    assertThat(expanded.getResourcesList()).extracting(Resource::getName).containsExactly("b");

    // Dropping the explicit subscription must confirm that the wildcard still includes a.
    requests.onNext(request.toBuilder().setResponseNonce(expanded.getNonce()).addResourceNamesUnsubscribe("a").build());
    assertThat(responses.values).hasSize(3);
    DeltaDiscoveryResponse confirmed = responses.values.get(2);
    assertThat(confirmed.getResourcesList()).containsExactlyElementsOf(first.getResourcesList());
    requests.onNext(request.toBuilder().setResponseNonce(confirmed.getNonce()).build());
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("b", StringValue.of("other")), "v2"));
    assertThat(responses.values).hasSize(4);
    assertThat(responses.values.get(3).getRemovedResourcesList()).containsExactly("a");
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(3).getNonce())
        .addResourceNamesUnsubscribe("*").addResourceNamesSubscribe("b").build());
    assertThat(responses.values).hasSize(5);
    // Drop b before acknowledging it, then request it again via the wildcard.
    requests.onNext(request.toBuilder().addResourceNamesUnsubscribe("b").build());
    requests.onNext(request.toBuilder().addResourceNamesSubscribe("*").build());
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(4).getNonce()).build());
    assertThat(responses.values).hasSize(6);
    assertThat(responses.values.get(5).getResourcesList()).extracting(Resource::getName).containsExactly("b");
    assertThat(responses.values.get(5).getRemovedResourcesList()).isEmpty();
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(5).getNonce())
        .addResourceNamesUnsubscribe("*").build());
    assertThat(responses.error).isNull();
    assertThat(cache.clearSnapshot(NODE.getId())).isTrue();
    requests.onCompleted();
  }

  @Test
  public void customDeltaNackStillProcessesNewSubscriptions() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    cache.setSnapshot(NODE.getId(), Snapshot.createEmpty("1").withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("other")), "v1"));
    RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DeltaDiscoveryRequest> requests = adsStub(cache).deltaAggregatedResources(responses);
    DeltaDiscoveryRequest request = DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build();
    requests.onNext(request.toBuilder().addResourceNamesSubscribe("a").build());
    DeltaDiscoveryRequest.Builder nack = request.toBuilder()
        .setErrorDetail(com.google.rpc.Status.newBuilder().setMessage("rejected"));
    requests.onNext(nack.clone().setResponseNonce(responses.values.get(0).getNonce())
        .addResourceNamesSubscribe("b").build());
    assertThat(responses.values).hasSize(2);
    assertThat(responses.values.get(1).getResourcesList()).extracting(Resource::getName).containsExactly("b");
    requests.onNext(nack.setResponseNonce(responses.values.get(1).getNonce()).build());
    assertThat(responses.values).hasSize(2);
    assertThat(responses.error).isNull();
    requests.onCompleted();
  }

  @Test
  public void customDeltaNackRetriesTheEntireRejectedBatchOnTheNextVersion() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    Snapshot snapshot = Snapshot.createEmpty("1");
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("bad")), "v1"));
    RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DeltaDiscoveryRequest> requests = adsStub(cache).deltaAggregatedResources(responses);
    DeltaDiscoveryRequest request = DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build();
    requests.onNext(request);
    requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(0).getNonce())
        .setErrorDetail(com.google.rpc.Status.newBuilder().setMessage("rejected")).build());
    assertThat(responses.values).hasSize(1);
    cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
        ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("fixed")), "v2"));
    assertThat(responses.values).hasSize(2);
    assertThat(responses.values.get(1).getResourcesList()).extracting(Resource::getName)
        .containsExactlyInAnyOrder("a", "b");
    assertThat(responses.error).isNull();
    requests.onCompleted();
  }

  @Test
  public void customDeltaReconnectRemovesRetainedResourcesWhenTypeIsAbsent() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    cache.setSnapshot(NODE.getId(), Snapshot.createEmpty("1"));
    RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
    StreamObserver<DeltaDiscoveryRequest> requests = adsStub(cache).deltaAggregatedResources(responses);
    requests.onNext(DeltaDiscoveryRequest.newBuilder().setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL)
        .addResourceNamesSubscribe("a").putInitialResourceVersions("a", "retained").build());
    assertThat(responses.error).isNull();
    assertThat(responses.values).hasSize(1);
    assertThat(responses.values.get(0).getResourcesList()).isEmpty();
    assertThat(responses.values.get(0).getRemovedResourcesList()).containsExactly("a");
    requests.onCompleted();
  }

  @Test
  public void customDeltaWildcardCanBeReplacedByNamedSubscription() {
    SimpleCache<String> cache = new SimpleCache<>(Node::getId);
    AggregatedDiscoveryServiceStub stub = adsStub(cache);
    Snapshot snapshot = Snapshot.createEmpty("1");
    DeltaDiscoveryRequest request = DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build();
    for (DeltaDiscoveryRequest initial : ImmutableList.of(request,
        request.toBuilder().addResourceNamesSubscribe("*").build())) {
      cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
          ImmutableMap.of("a", StringValue.of("first"), "b", StringValue.of("other")), "v1"));
      RecordingObserver<DeltaDiscoveryResponse> responses = new RecordingObserver<>();
      StreamObserver<DeltaDiscoveryRequest> requests = stub.deltaAggregatedResources(responses);
      requests.onNext(initial);
      DeltaDiscoveryResponse first = responses.values.get(0);
      assertThat(first.getResourcesList()).extracting(Resource::getName).containsExactlyInAnyOrder("a", "b");

      requests.onNext(request.toBuilder().setResponseNonce(first.getNonce())
          .addResourceNamesUnsubscribe("*").addResourceNamesSubscribe("c").build());
      assertThat(responses.values.get(1).getRemovedResourcesList()).containsExactly("c");
      requests.onNext(request.toBuilder().setResponseNonce(responses.values.get(1).getNonce()).build());
      assertThat(responses.values).hasSize(2);
      cache.setSnapshot(NODE.getId(), snapshot.withCustomResources(CUSTOM_TYPE_URL,
          ImmutableMap.of("a", StringValue.of("changed"), "c", StringValue.of("new")), "v2"));
      assertThat(responses.error).isNull();
      assertThat(responses.values).hasSize(3);
      DeltaDiscoveryResponse second = responses.values.get(2);
      assertThat(second.getResourcesList()).extracting(Resource::getName).containsExactly("c");
      assertThat(second.getRemovedResourcesList()).isEmpty();

      // Expanding the subscription must deliver newly visible resources at the same version.
      requests.onNext(request.toBuilder().setResponseNonce(second.getNonce())
          .addResourceNamesSubscribe("*").build());
      assertThat(responses.error).isNull();
      assertThat(responses.values).hasSize(4);
      assertThat(responses.values.get(3).getResourcesList()).extracting(Resource::getName).containsExactly("a");
      assertThat(responses.values.get(3).getRemovedResourcesList()).isEmpty();
      requests.onCompleted();
    }
  }

  @Test
  public void dedicatedServicesRejectCustomTypes() {
    V3DiscoveryServer server = new V3DiscoveryServer(new SimpleCache<>(Node::getId));
    grpcServer.getServiceRegistry().addService(server.getClusterDiscoveryServiceImpl());
    ClusterDiscoveryServiceStub stub = ClusterDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    RecordingObserver<DiscoveryResponse> sotw = new RecordingObserver<>();
    stub.streamClusters(sotw).onNext(DiscoveryRequest.newBuilder().setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build());
    assertThat(Status.fromThrowable(sotw.error).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);

    RecordingObserver<DeltaDiscoveryResponse> delta = new RecordingObserver<>();
    stub.deltaClusters(delta).onNext(DeltaDiscoveryRequest.newBuilder()
        .setNode(NODE).setTypeUrl(CUSTOM_TYPE_URL).build());
    assertThat(Status.fromThrowable(delta.error).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
  }

  private AggregatedDiscoveryServiceStub adsStub(SimpleCache<String> cache) {
    grpcServer.getServiceRegistry().addService(new V3DiscoveryServer(cache).getAggregatedDiscoveryServiceImpl());
    return AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
  }

  private static final class RecordingObserver<T> implements StreamObserver<T> {
    private final List<T> values = new ArrayList<>();
    private Throwable error;

    @Override
    public void onNext(T value) {
      values.add(value);
    }

    @Override
    public void onError(Throwable t) {
      error = t;
    }

    @Override
    public void onCompleted() {}
  }

  @Test
  public void testAggregatedHandler() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.CLUSTER_TYPE_URL)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
        .addResourceNames(CLUSTER_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.ROUTE_TYPE_URL)
        .addResourceNames(ROUTE_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.SECRET_TYPE_URL)
        .addResourceNames(SECRET_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.EXTENSION_CONFIG_TYPE_URL)
        .addResourceNames(EXTENSION_CONFIG_NAME)
        .build());

    requestObserver.onCompleted();

    if (!responseObserver.completedLatch.await(1, TimeUnit.SECONDS) || responseObserver.error.get()) {
      fail(format("failed to complete request before timeout, error = %b", responseObserver.error.get()));
    }

    responseObserver.assertThatNoErrors();

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThat(configWatcher.counts).containsEntry(typeUrl, 1);
    }

    assertThat(configWatcher.counts).hasSize(Resources.V3.TYPE_URLS.size());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      assertThat(responseObserver.responses).haveAtLeastOne(new Condition<>(
          r -> r.getTypeUrl().equals(typeUrl) && r.getVersionInfo().equals(VERSION),
          "missing expected response of type %s", typeUrl));
    }
  }

  @Test
  public void testSeparateHandlers() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getClusterDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getEndpointDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getListenerDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getRouteDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getSecretDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getExtensionConfigDiscoveryServiceImpl());

    ClusterDiscoveryServiceStub clusterStub  = ClusterDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    EndpointDiscoveryServiceStub endpointStub = EndpointDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ListenerDiscoveryServiceStub listenerStub = ListenerDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    RouteDiscoveryServiceStub routeStub    = RouteDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    SecretDiscoveryServiceStub secretStub   = SecretDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ExtensionConfigDiscoveryServiceStub extensionConfigStub =
        ExtensionConfigDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

      StreamObserver<DiscoveryRequest> requestObserver = null;
      DiscoveryRequest.Builder discoveryRequestBuilder = DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .setTypeUrl(typeUrl);

      switch (typeUrl) {
        case Resources.V3.CLUSTER_TYPE_URL:
          requestObserver = clusterStub.streamClusters(responseObserver);
          break;
        case Resources.V3.ENDPOINT_TYPE_URL:
          requestObserver = endpointStub.streamEndpoints(responseObserver);
          discoveryRequestBuilder.addResourceNames(CLUSTER_NAME);
          break;
        case Resources.V3.LISTENER_TYPE_URL:
          requestObserver = listenerStub.streamListeners(responseObserver);
          break;
        case Resources.V3.ROUTE_TYPE_URL:
          requestObserver = routeStub.streamRoutes(responseObserver);
          discoveryRequestBuilder.addResourceNames(ROUTE_NAME);
          break;
        case Resources.V3.SECRET_TYPE_URL:
          requestObserver = secretStub.streamSecrets(responseObserver);
          discoveryRequestBuilder.addResourceNames(SECRET_NAME);
          break;
        case Resources.V3.EXTENSION_CONFIG_TYPE_URL:
          requestObserver = extensionConfigStub.streamExtensionConfigs(responseObserver);
          discoveryRequestBuilder.addResourceNames(EXTENSION_CONFIG_NAME);
          break;
        default:
          fail("Unsupported resource type: " + typeUrl);
      }

      requestObserver.onNext(discoveryRequestBuilder.build());
      requestObserver.onCompleted();

      if (!responseObserver.completedLatch.await(1, TimeUnit.SECONDS) || responseObserver.error.get()) {
        fail(format("failed to complete request before timeout, error = %b", responseObserver.error.get()));
      }

      responseObserver.assertThatNoErrors();

      assertThat(configWatcher.counts).containsEntry(typeUrl, 1);
      assertThat(responseObserver.responses).haveAtLeastOne(new Condition<>(
          r -> r.getTypeUrl().equals(typeUrl) && r.getVersionInfo().equals(VERSION),
          "missing expected response of type %s", typeUrl));
    }

    assertThat(configWatcher.counts).hasSize(Resources.V3.TYPE_URLS.size());
  }

  @Test
  public void testWatchClosed() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(true, ImmutableTable.of());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {

      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

      StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

      requestObserver.onNext(DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .setTypeUrl(typeUrl)
          .build());

      requestObserver.onError(new RuntimeException("send error"));

      if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS)
          || responseObserver.completed.get()
          || !responseObserver.responses.isEmpty()) {
        fail(format("failed to error before timeout, completed = %b, responses.count = %d",
            responseObserver.completed.get(),
            responseObserver.responses.size()));
      }

      responseObserver.assertThatNoErrors();
    }
  }

  @Test
  public void testSendError() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
      responseObserver.sendError = true;

      StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

      requestObserver.onNext(DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .setTypeUrl(typeUrl)
          .build());

      if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS) || responseObserver.completed.get()) {
        fail(format("failed to error before timeout, completed = %b", responseObserver.completed.get()));
      }

      responseObserver.assertThatNoErrors();
    }
  }

  @Test
  public void testStaleNonce() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

      StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

      requestObserver.onNext(DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .setTypeUrl(typeUrl)
          .build());

      // Stale request, should not create a new watch.
      requestObserver.onNext(
          DiscoveryRequest.newBuilder()
              .setNode(NODE)
              .setTypeUrl(typeUrl)
              .setResponseNonce("xyz")
              .build());

      // Fresh request, should create a new watch.
      requestObserver.onNext(
          DiscoveryRequest.newBuilder()
              .setNode(NODE)
              .setTypeUrl(typeUrl)
              .setResponseNonce("0")
              .setVersionInfo("0")
              .build());

      requestObserver.onCompleted();

      if (!responseObserver.completedLatch.await(1, TimeUnit.SECONDS) || responseObserver.error.get()) {
        fail(format("failed to complete request before timeout, error = %b", responseObserver.error.get()));
      }

      // Assert that 2 watches have been created for this resource type.
      assertThat(configWatcher.counts.get(typeUrl)).isEqualTo(2);
    }
  }

  @Test
  public void testAggregateHandlerDefaultRequestType() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(true, ImmutableTable.of());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    // Leave off the type URL. For ADS requests it should fail because the type URL is required.
    requestObserver.onNext(
        DiscoveryRequest.newBuilder()
            .setNode(NODE)
            .build());

    requestObserver.onCompleted();

    if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS) || responseObserver.completed.get()) {
      fail(format("failed to error before timeout, completed = %b", responseObserver.completed.get()));
    }
  }

  @Test
  public void testSeparateHandlersDefaultRequestType() throws InterruptedException {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    grpcServer.getServiceRegistry().addService(server.getClusterDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getEndpointDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getListenerDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getRouteDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getSecretDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getExtensionConfigDiscoveryServiceImpl());

    ClusterDiscoveryServiceStub  clusterStub  = ClusterDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    EndpointDiscoveryServiceStub endpointStub = EndpointDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ListenerDiscoveryServiceStub listenerStub = ListenerDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    RouteDiscoveryServiceStub    routeStub    = RouteDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    SecretDiscoveryServiceStub   secretStub   = SecretDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ExtensionConfigDiscoveryServiceStub extensionConfigStub =
        ExtensionConfigDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

      StreamObserver<DiscoveryRequest> requestObserver = null;

      switch (typeUrl) {
        case Resources.V3.CLUSTER_TYPE_URL:
          requestObserver = clusterStub.streamClusters(responseObserver);
          break;
        case Resources.V3.ENDPOINT_TYPE_URL:
          requestObserver = endpointStub.streamEndpoints(responseObserver);
          break;
        case Resources.V3.LISTENER_TYPE_URL:
          requestObserver = listenerStub.streamListeners(responseObserver);
          break;
        case Resources.V3.ROUTE_TYPE_URL:
          requestObserver = routeStub.streamRoutes(responseObserver);
          break;
        case Resources.V3.SECRET_TYPE_URL:
          requestObserver = secretStub.streamSecrets(responseObserver);
          break;
        case Resources.V3.EXTENSION_CONFIG_TYPE_URL:
          requestObserver = extensionConfigStub.streamExtensionConfigs(responseObserver);
          break;
        default:
          fail("Unsupported resource type: " + typeUrl);
      }

      // Leave off the type URL. For xDS requests it should default to the value for that handler's type.
      DiscoveryRequest discoveryRequest = DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .build();

      requestObserver.onNext(discoveryRequest);
      requestObserver.onCompleted();

      if (!responseObserver.completedLatch.await(1, TimeUnit.SECONDS) || responseObserver.error.get()) {
        fail(format("failed to complete request before timeout, error = %b", responseObserver.error.get()));
      }

      responseObserver.assertThatNoErrors();
    }
  }

  @Test
  public void testCallbacksAggregateHandler() throws InterruptedException {
    final CountDownLatch streamCloseLatch = new CountDownLatch(1);
    final CountDownLatch streamOpenLatch = new CountDownLatch(1);
    final AtomicReference<CountDownLatch> streamRequestLatch =
        new AtomicReference<>(new CountDownLatch(Resources.V3.TYPE_URLS.size()));
    final AtomicReference<CountDownLatch> streamResponseLatch =
        new AtomicReference<>(new CountDownLatch(Resources.V3.TYPE_URLS.size()));

    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onStreamClose(long streamId, String typeUrl) {
        super.onStreamClose(streamId, typeUrl);

        if (!typeUrl.equals(DiscoveryServer.ANY_TYPE_URL)) {
          this.assertionErrors.add(format(
              "onStreamClose#typeUrl => expected %s, got %s",
              DiscoveryServer.ANY_TYPE_URL,
              typeUrl));
        }

        streamCloseLatch.countDown();
      }

      @Override
      public void onStreamOpen(long streamId, String typeUrl) throws RequestException {
        super.onStreamOpen(streamId, typeUrl);

        if (!typeUrl.equals(DiscoveryServer.ANY_TYPE_URL)) {
          this.assertionErrors.add(format(
              "onStreamOpen#typeUrl => expected %s, got %s",
              DiscoveryServer.ANY_TYPE_URL,
              typeUrl));
        }

        streamOpenLatch.countDown();
      }

      @Override
      public void onV3StreamRequest(long streamId, DiscoveryRequest request)
          throws RequestException {
        super.onV3StreamRequest(streamId, request);
        streamRequestLatch.get().countDown();
      }

      @Override
      public void onV3StreamResponse(long streamId, DiscoveryRequest request,
          DiscoveryResponse response) {
        super.onV3StreamResponse(streamId, request, response);

        streamResponseLatch.get().countDown();
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    if (!streamOpenLatch.await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamOpen callback before timeout");
    }

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.CLUSTER_TYPE_URL)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
        .addResourceNames(CLUSTER_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.ROUTE_TYPE_URL)
        .addResourceNames(ROUTE_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.SECRET_TYPE_URL)
        .addResourceNames(SECRET_NAME)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.EXTENSION_CONFIG_TYPE_URL)
        .addResourceNames(EXTENSION_CONFIG_NAME)
        .build());

    if (!streamRequestLatch.get().await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamRequest callback before timeout");
    }

    if (!streamResponseLatch.get().await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamResponse callback before timeout");
    }

    // Send another round of requests. These should not trigger any responses.
    streamResponseLatch.set(new CountDownLatch(1));
    streamRequestLatch.set(new CountDownLatch(Resources.V3.TYPE_URLS.size()));

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("0")
        .setVersionInfo(VERSION)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("1")
        .setTypeUrl(Resources.V3.CLUSTER_TYPE_URL)
        .setVersionInfo(VERSION)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("2")
        .setTypeUrl(Resources.V3.ENDPOINT_TYPE_URL)
        .addResourceNames(CLUSTER_NAME)
        .setVersionInfo(VERSION)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("3")
        .setTypeUrl(Resources.V3.ROUTE_TYPE_URL)
        .addResourceNames(ROUTE_NAME)
        .setVersionInfo(VERSION)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("4")
        .setTypeUrl(Resources.V3.SECRET_TYPE_URL)
        .addResourceNames(SECRET_NAME)
        .setVersionInfo(VERSION)
        .build());

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("5")
        .setTypeUrl(Resources.V3.EXTENSION_CONFIG_TYPE_URL)
        .addResourceNames(EXTENSION_CONFIG_NAME)
        .setVersionInfo(VERSION)
        .build());

    if (!streamRequestLatch.get().await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamRequest callback before timeout");
    }

    if (streamResponseLatch.get().await(1, TimeUnit.SECONDS)) {
      fail("unexpected onStreamResponse callback");
    }

    requestObserver.onCompleted();

    if (!streamCloseLatch.await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamClose callback before timeout");
    }

    callbacks.assertThatNoErrors();

    assertThat(callbacks.streamCloseCount).hasValue(1);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(0);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(Resources.V3.TYPE_URLS.size() * 2);
    assertThat(callbacks.streamResponseCount).hasValue(Resources.V3.TYPE_URLS.size());
  }

  @Test
  public void testCallbacksSeparateHandlers() throws InterruptedException {
    final Map<String, CountDownLatch> streamCloseLatches = new ConcurrentHashMap<>();
    final Map<String, CountDownLatch> streamOpenLatches = new ConcurrentHashMap<>();
    final Map<String, CountDownLatch> streamRequestLatches = new ConcurrentHashMap<>();
    final Map<String, CountDownLatch> streamResponseLatches = new ConcurrentHashMap<>();

    Resources.V3.TYPE_URLS.forEach(typeUrl -> {
      streamCloseLatches.put(typeUrl, new CountDownLatch(1));
      streamOpenLatches.put(typeUrl, new CountDownLatch(1));
      streamRequestLatches.put(typeUrl, new CountDownLatch(1));
      streamResponseLatches.put(typeUrl, new CountDownLatch(1));
    });

    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {

      @Override
      public void onStreamClose(long streamId, String typeUrl) {
        super.onStreamClose(streamId, typeUrl);

        if (!Resources.V3.TYPE_URLS.contains(typeUrl)) {
          this.assertionErrors.add(format(
              "onStreamClose#typeUrl => expected one of [%s], got %s",
              String.join(",", Resources.V3.TYPE_URLS),
              typeUrl));
        }

        streamCloseLatches.get(typeUrl).countDown();
      }

      @Override
      public void onStreamOpen(long streamId, String typeUrl) throws RequestException {
        super.onStreamOpen(streamId, typeUrl);

        if (!Resources.V3.TYPE_URLS.contains(typeUrl)) {
          this.assertionErrors.add(format(
              "onStreamOpen#typeUrl => expected one of [%s], got %s",
              String.join(",", Resources.V3.TYPE_URLS),
              typeUrl));
        }

        streamOpenLatches.get(typeUrl).countDown();
      }

      @Override
      public void onV3StreamRequest(long streamId, DiscoveryRequest request)
          throws RequestException {
        super.onV3StreamRequest(streamId, request);

        streamRequestLatches.get(request.getTypeUrl()).countDown();
      }

      @Override
      public void onV3StreamResponse(long streamId, DiscoveryRequest request,
          DiscoveryResponse response) {
        super.onV3StreamResponse(streamId, request, response);

        streamResponseLatches.get(request.getTypeUrl()).countDown();
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getClusterDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getEndpointDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getListenerDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getRouteDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getSecretDiscoveryServiceImpl());
    grpcServer.getServiceRegistry().addService(server.getExtensionConfigDiscoveryServiceImpl());

    ClusterDiscoveryServiceStub  clusterStub  = ClusterDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    EndpointDiscoveryServiceStub endpointStub = EndpointDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ListenerDiscoveryServiceStub listenerStub = ListenerDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    RouteDiscoveryServiceStub    routeStub    = RouteDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    SecretDiscoveryServiceStub   secretStub    = SecretDiscoveryServiceGrpc.newStub(grpcServer.getChannel());
    ExtensionConfigDiscoveryServiceStub extensionConfigStub =
        ExtensionConfigDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    for (String typeUrl : Resources.V3.TYPE_URLS) {
      MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

      StreamObserver<DiscoveryRequest> requestObserver = null;

      switch (typeUrl) {
        case Resources.V3.CLUSTER_TYPE_URL:
          requestObserver = clusterStub.streamClusters(responseObserver);
          break;
        case Resources.V3.ENDPOINT_TYPE_URL:
          requestObserver = endpointStub.streamEndpoints(responseObserver);
          break;
        case Resources.V3.LISTENER_TYPE_URL:
          requestObserver = listenerStub.streamListeners(responseObserver);
          break;
        case Resources.V3.ROUTE_TYPE_URL:
          requestObserver = routeStub.streamRoutes(responseObserver);
          break;
        case Resources.V3.SECRET_TYPE_URL:
          requestObserver = secretStub.streamSecrets(responseObserver);
          break;
        case Resources.V3.EXTENSION_CONFIG_TYPE_URL:
          requestObserver = extensionConfigStub.streamExtensionConfigs(responseObserver);
          break;
        default:
          fail("Unsupported resource type: " + typeUrl);
      }

      DiscoveryRequest discoveryRequest = DiscoveryRequest.newBuilder()
          .setNode(NODE)
          .setTypeUrl(typeUrl)
          .build();

      requestObserver.onNext(discoveryRequest);

      if (!streamOpenLatches.get(typeUrl).await(1, TimeUnit.SECONDS)) {
        fail(format("failed to execute onStreamOpen callback for typeUrl %s before timeout", typeUrl));
      }

      if (!streamRequestLatches.get(typeUrl).await(1, TimeUnit.SECONDS)) {
        fail(format("failed to execute onStreamOpen callback for typeUrl %s before timeout", typeUrl));
      }

      requestObserver.onCompleted();

      if (!streamResponseLatches.get(typeUrl).await(1, TimeUnit.SECONDS)) {
        fail(format("failed to execute onStreamResponse callback for typeUrl %s before timeout", typeUrl));
      }

      if (!streamCloseLatches.get(typeUrl).await(1, TimeUnit.SECONDS)) {
        fail(format("failed to execute onStreamClose callback for typeUrl %s before timeout", typeUrl));
      }
    }

    callbacks.assertThatNoErrors();

    assertThat(callbacks.streamCloseCount).hasValue(Resources.V3.TYPE_URLS.size());
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(0);
    assertThat(callbacks.streamOpenCount).hasValue(Resources.V3.TYPE_URLS.size());
    assertThat(callbacks.streamRequestCount).hasValue(Resources.V3.TYPE_URLS.size());
    assertThat(callbacks.streamResponseCount).hasValue(Resources.V3.TYPE_URLS.size());
  }

  @Test
  public void testCallbacksOnError() throws InterruptedException {
    final CountDownLatch streamCloseWithErrorLatch = new CountDownLatch(1);

    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onStreamCloseWithError(long streamId, String typeUrl, Throwable error) {
        super.onStreamCloseWithError(streamId, typeUrl, error);

        streamCloseWithErrorLatch.countDown();
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());

    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onError(new RuntimeException("send error"));

    if (!streamCloseWithErrorLatch.await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamCloseWithError callback before timeout");
    }

    callbacks.assertThatNoErrors();

    assertThat(callbacks.streamCloseCount).hasValue(0);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(1);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(0);
    assertThat(callbacks.streamResponseCount).hasValue(0);
  }

  @Test
  public void callbackOnError_logsError_onException() {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase service =
        server.getAggregatedDiscoveryServiceImpl();

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
    StreamObserver<DiscoveryRequest> requestObserver = service.streamAggregatedResources(responseObserver);

    try {
      ByteArrayOutputStream stdErr = new ByteArrayOutputStream();
      System.setErr(new PrintStream(stdErr));

      requestObserver.onError(new StatusRuntimeException(Status.INTERNAL
          .withDescription("internal error")
          .withCause(new RuntimeException("some error"))));

      assertThat(stdErr.toString()).contains("ERROR ");
      assertThat(stdErr.toString()).contains("io.grpc.StatusRuntimeException: INTERNAL: internal error");
    } finally {
      System.setErr(System.err);
    }
  }

  @Test
  public void callbackOnError_doesNotLogError_whenCancelled() {
    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(configWatcher);

    AggregatedDiscoveryServiceGrpc.AggregatedDiscoveryServiceImplBase service =
        server.getAggregatedDiscoveryServiceImpl();

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
    StreamObserver<DiscoveryRequest> requestObserver = service.streamAggregatedResources(responseObserver);

    try {
      ByteArrayOutputStream stdErr = new ByteArrayOutputStream();
      System.setErr(new PrintStream(stdErr));

      requestObserver.onError(new StatusRuntimeException(Status.CANCELLED
          .withDescription("internal error")
          .withCause(new RuntimeException("some error"))));

      assertThat(stdErr.toString()).doesNotContain("ERROR ");
      assertThat(stdErr.toString()).doesNotContain("io.grpc.StatusRuntimeException: CANCELLED:");
    } finally {
      System.setErr(System.err);
    }
  }

  @Test
  public void testCallbacksOnCancelled() throws InterruptedException, ClassNotFoundException {
    final CountDownLatch streamCloseWithErrorLatch = new CountDownLatch(1);
    final CountDownLatch watchCreated = new CountDownLatch(1);
    AtomicReference<Watch> watch = new AtomicReference<>();

    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onStreamCloseWithError(long streamId, String typeUrl, Throwable error) {
        // watch should already be closed by the time we report a stream close error
        assertThat(watch.get().isCancelled()).isTrue();
        super.onStreamCloseWithError(streamId, typeUrl, error);
        streamCloseWithErrorLatch.countDown();
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses()) {
      @Override
      public Watch createWatch(boolean ads, XdsRequest request, Set<String> knownResources,
                               Consumer<Response> responseConsumer, boolean hasClusterChanged,
                               boolean allowDefaultEmptyEdsUpdate) {
        watchCreated.countDown();
        watch.set(super.createWatch(ads, request, knownResources, responseConsumer, false, false));
        return watch.get();
      }
    };
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getClusterDiscoveryServiceImpl());

    ClusterDiscoveryServiceStub stub = ClusterDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();

    StreamObserver<DiscoveryRequest> requestObserver = stub.streamClusters(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setResponseNonce("1")
        .setTypeUrl(Resources.V3.CLUSTER_TYPE_URL)
        .setVersionInfo(VERSION)
        .build());

    if (!watchCreated.await(1, TimeUnit.SECONDS)) {
      fail("failed to execute watchCreated callback before timeout");
    }

    requestObserver.onError(Status.CANCELLED.asException());

    if (!streamCloseWithErrorLatch.await(1, TimeUnit.SECONDS)) {
      fail("failed to execute onStreamCloseWithError callback before timeout");
    }

    callbacks.assertThatNoErrors();

    assertThat(callbacks.streamCloseCount).hasValue(0);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(1);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(1);
    assertThat(callbacks.streamResponseCount).hasValue(1);
  }

  @Test
  public void testCallbacksRequestException() throws InterruptedException {
    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onV3StreamRequest(long streamId, DiscoveryRequest request) throws RequestException {
        super.onV3StreamRequest(streamId, request);
        throw new RequestException(Status.INVALID_ARGUMENT.withDescription("request not valid"));
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());
    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS) || responseObserver.completed.get()) {
      fail(format("failed to error before timeout, completed = %b", responseObserver.completed.get()));
    }

    callbacks.assertThatNoErrors();

    assertThat(responseObserver.errorException).isInstanceOfSatisfying(StatusRuntimeException.class, ex -> {
      assertThat(ex.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
      assertThat(ex.getStatus().getDescription()).isEqualTo("request not valid");
    });

    assertThat(callbacks.streamCloseCount).hasValue(0);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(1);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(1);
    assertThat(callbacks.streamResponseCount).hasValue(0);
  }

  @Test
  public void testCallbacksOpenException() throws InterruptedException {
    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onStreamOpen(long streamId, String typeUrl) throws RequestException {
        super.onStreamOpen(streamId, typeUrl);
        throw new RequestException(Status.INVALID_ARGUMENT.withDescription("request not valid"));
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());
    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS) || responseObserver.completed.get()) {
      fail(format("failed to error before timeout, completed = %b", responseObserver.completed.get()));
    }

    callbacks.assertThatNoErrors();

    assertThat(responseObserver.errorException).isInstanceOfSatisfying(StatusRuntimeException.class, ex -> {
      assertThat(ex.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
      assertThat(ex.getStatus().getDescription()).isEqualTo("request not valid");
    });

    assertThat(callbacks.streamCloseCount).hasValue(0);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(1);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(0);
    assertThat(callbacks.streamResponseCount).hasValue(0);
  }

  @Test
  public void testCallbacksOtherStatusException() throws InterruptedException {
    MockDiscoveryServerCallbacks callbacks = new MockDiscoveryServerCallbacks() {
      @Override
      public void onV3StreamRequest(long streamId, DiscoveryRequest request) throws RequestException {
        super.onV3StreamRequest(streamId, request);
        throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("request not valid"));
      }
    };

    MockConfigWatcher configWatcher = new MockConfigWatcher(false, createResponses());
    V3DiscoveryServer server = new V3DiscoveryServer(callbacks, configWatcher);

    grpcServer.getServiceRegistry().addService(server.getAggregatedDiscoveryServiceImpl());
    AggregatedDiscoveryServiceStub stub = AggregatedDiscoveryServiceGrpc.newStub(grpcServer.getChannel());

    MockDiscoveryResponseObserver responseObserver = new MockDiscoveryResponseObserver();
    StreamObserver<DiscoveryRequest> requestObserver = stub.streamAggregatedResources(responseObserver);

    requestObserver.onNext(DiscoveryRequest.newBuilder()
        .setNode(NODE)
        .setTypeUrl(Resources.V3.LISTENER_TYPE_URL)
        .build());

    if (!responseObserver.errorLatch.await(1, TimeUnit.SECONDS) || responseObserver.completed.get()) {
      fail(format("failed to error before timeout, completed = %b", responseObserver.completed.get()));
    }

    callbacks.assertThatNoErrors();

    assertThat(responseObserver.errorException).isInstanceOfSatisfying(StatusRuntimeException.class, ex -> {
      assertThat(ex.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN);
      assertThat(ex.getStatus().getDescription()).isEqualTo("Application error processing RPC");
    });

    assertThat(callbacks.streamCloseCount).hasValue(0);
    assertThat(callbacks.streamCloseWithErrorCount).hasValue(0);
    assertThat(callbacks.streamOpenCount).hasValue(1);
    assertThat(callbacks.streamRequestCount).hasValue(1);
    assertThat(callbacks.streamResponseCount).hasValue(0);
  }

  private static Table<String, String, Collection<? extends Message>> createResponses() {
    return ImmutableTable.<String, String, Collection<? extends Message>>builder()
        .put(Resources.V3.CLUSTER_TYPE_URL, VERSION, ImmutableList.of(CLUSTER))
        .put(Resources.V3.ENDPOINT_TYPE_URL, VERSION, ImmutableList.of(ENDPOINT))
        .put(Resources.V3.LISTENER_TYPE_URL, VERSION, ImmutableList.of(LISTENER))
        .put(Resources.V3.ROUTE_TYPE_URL, VERSION, ImmutableList.of(ROUTE))
        .put(Resources.V3.SECRET_TYPE_URL, VERSION, ImmutableList.of(SECRET))
        .put(Resources.V3.EXTENSION_CONFIG_TYPE_URL, VERSION, ImmutableList.of(EXTENSION_CONFIG))
        .build();
  }

  private static class MockConfigWatcher implements ConfigWatcher {

    private final boolean closeWatch;
    private final Map<String, Integer> counts;
    private final Table<String, String, Collection<? extends Message>> responses;
    private final Map<String, Set<String>> expectedKnownResources = new ConcurrentHashMap<>();

    MockConfigWatcher(boolean closeWatch, Table<String, String, Collection<? extends Message>> responses) {
      this.closeWatch = closeWatch;
      this.counts = new HashMap<>();
      this.responses = HashBasedTable.create(responses);
    }

    @Override
    public Watch createWatch(
        boolean ads,
        XdsRequest request,
        Set<String> knownResourceNames,
        Consumer<Response> responseConsumer,
        boolean hasClusterChanged,
        boolean allowDefaultEmptyEdsUpdate) {

      counts.put(request.getTypeUrl(), counts.getOrDefault(request.getTypeUrl(), 0) + 1);

      Watch watch = new Watch(ads, allowDefaultEmptyEdsUpdate, request, responseConsumer);

      if (responses.row(request.getTypeUrl()).size() > 0) {
        final Response response;

        synchronized (responses) {
          String version = responses.row(request.getTypeUrl()).keySet().iterator().next();
          Collection<? extends Message> resources = responses.row(request.getTypeUrl()).remove(version);
          response = Response.create(request, resources, version);
        }

        expectedKnownResources.put(
            request.getTypeUrl(),
            response.resources().stream()
                .map(Resources::getResourceName)
                .collect(Collectors.toSet()));

        try {
          watch.respond(response);
        } catch (WatchCancelledException e) {
          fail("watch should not be cancelled", e);
        }
      } else if (closeWatch) {
        watch.cancel();
      } else {
        Set<String> expectedKnown = expectedKnownResources.get(request.getTypeUrl());
        if (expectedKnown != null && !expectedKnown.equals(knownResourceNames)) {
          fail("unexpected known resources after sending all responses");
        }
      }

      return watch;
    }

    @Override
    public DeltaWatch createDeltaWatch(DeltaXdsRequest request, String requesterVersion,
                                       Map<String, String> resourceVersions,
                                       Set<String> pendingResources,
                                       boolean isWildcard,
                                       Consumer<DeltaResponse> responseConsumer,
                                       boolean hasClusterChanged) {
      throw new IllegalStateException("not implemented");
    }
  }

  private static class MockDiscoveryServerCallbacks
      implements DiscoveryServerCallbacks {

    private final AtomicInteger streamCloseCount = new AtomicInteger();
    private final AtomicInteger streamCloseWithErrorCount = new AtomicInteger();
    private final AtomicInteger streamOpenCount = new AtomicInteger();
    private final AtomicInteger streamRequestCount = new AtomicInteger();
    private final AtomicInteger streamResponseCount = new AtomicInteger();

    final Collection<String> assertionErrors = new LinkedList<>();

    @Override
    public void onStreamClose(long streamId, String typeUrl) {
      streamCloseCount.getAndIncrement();
    }

    @Override
    public void onStreamCloseWithError(long streamId, String typeUrl, Throwable error) {
      streamCloseWithErrorCount.getAndIncrement();
    }

    @Override
    public void onStreamOpen(long streamId, String typeUrl) throws RequestException {
      streamOpenCount.getAndIncrement();
    }

    @Override
    public void onV3StreamRequest(long streamId, DiscoveryRequest request) throws RequestException {
      streamRequestCount.getAndIncrement();

      if (request == null) {
        this.assertionErrors.add("onStreamRequest#request => expected not null");
      } else if (!request.getNode().equals(NODE)) {
        this.assertionErrors.add(format(
            "onStreamRequest#request => expected node = %s, got %s",
            NODE,
            request.getNode()));
      }
    }

    @Override
    public void onV3StreamDeltaRequest(long streamId,
                                       DeltaDiscoveryRequest request) throws RequestException {
      throw new IllegalStateException("Unexpected delta request");
    }

    @Override
    public void onV3StreamResponse(long streamId, DiscoveryRequest request,
        DiscoveryResponse response) {
      streamResponseCount.getAndIncrement();

      if (request == null) {
        this.assertionErrors.add("onStreamResponse#request => expected not null");
      } else if (!request.getNode().equals(NODE)) {
        this.assertionErrors.add(format(
            "onStreamResponse#request => expected node = %s, got %s",
            NODE,
            request.getNode()));
      }

      if (response == null) {
        this.assertionErrors.add("onStreamResponse#response => expected not null");
      }
    }

    void assertThatNoErrors() {
      if (!assertionErrors.isEmpty()) {
        throw new AssertionError(String.join(", ", assertionErrors));
      }
    }
  }

  private static class MockDiscoveryResponseObserver implements StreamObserver<DiscoveryResponse> {

    private final Collection<String> assertionErrors = new LinkedList<>();
    private final AtomicBoolean completed = new AtomicBoolean();
    private final CountDownLatch completedLatch = new CountDownLatch(1);
    private final AtomicBoolean error = new AtomicBoolean();
    private final CountDownLatch errorLatch = new CountDownLatch(1);
    private final AtomicInteger nonce = new AtomicInteger();
    private final Collection<DiscoveryResponse> responses = new LinkedList<>();

    private Throwable errorException;
    private boolean sendError = false;

    void assertThatNoErrors() {
      if (!assertionErrors.isEmpty()) {
        throw new AssertionError(String.join(", ", assertionErrors));
      }
    }

    @Override
    public void onNext(DiscoveryResponse value) {
      // Assert that the nonce is monotonically increasing.
      String nonce = Integer.toString(this.nonce.getAndIncrement());

      if (!nonce.equals(value.getNonce())) {
        assertionErrors.add(String.format("Nonce => got %s, wanted %s", value.getNonce(), nonce));
      }

      // Assert that the version is set.
      if (Strings.isNullOrEmpty(value.getVersionInfo())) {
        assertionErrors.add("VersionInfo => got none, wanted non-empty");
      }

      // Assert that resources are non-empty.
      if (value.getResourcesList().isEmpty()) {
        assertionErrors.add("Resources => got none, wanted non-empty");
      }

      if (Strings.isNullOrEmpty(value.getTypeUrl())) {
        assertionErrors.add("TypeUrl => got none, wanted non-empty");
      }

      value.getResourcesList().forEach(r -> {
        if (!value.getTypeUrl().equals(r.getTypeUrl())) {
          assertionErrors.add(String.format("TypeUrl => got %s, wanted %s", r.getTypeUrl(), value.getTypeUrl()));
        }
      });

      responses.add(value);

      if (sendError) {
        throw Status.INTERNAL
            .withDescription("send error")
            .asRuntimeException();
      }
    }

    @Override
    public void onError(Throwable t) {
      error.set(true);
      errorException = t;
      errorLatch.countDown();
    }

    @Override
    public void onCompleted() {
      completed.set(true);
      completedLatch.countDown();
    }
  }
}
