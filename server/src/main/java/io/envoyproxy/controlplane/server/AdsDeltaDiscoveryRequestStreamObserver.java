package io.envoyproxy.controlplane.server;

import static io.envoyproxy.controlplane.server.DiscoveryServer.ANY_TYPE_URL;

import io.envoyproxy.controlplane.cache.DeltaWatch;
import io.envoyproxy.controlplane.cache.Resources;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * {@code AdsDeltaDiscoveryRequestStreamObserver} is an implementation of {@link DeltaDiscoveryRequestStreamObserver}
 * tailored for ADS streams, which handle multiple watches for all TYPE_URLS.
 */

public class AdsDeltaDiscoveryRequestStreamObserver<V, X, Y> extends DeltaDiscoveryRequestStreamObserver<V, X, Y> {
  private final ConcurrentMap<String, DeltaWatch> watches;
  private final ConcurrentMap<String, String> latestVersion;
  private final ConcurrentMap<String, ConcurrentHashMap<String, LatestDeltaDiscoveryResponse>> responses;
  // tracked and pending resources are always accessed in the observer
  // so they are safe from race, no need for concurrent map
  private final Map<String, Map<String, String>> trackedResourceMap;
  private final Map<String, Set<String>> pendingResourceMap;
  // A named subscription can outlive a removal or an overlapping wildcard subscription.
  private final Map<String, Set<String>> customSubscriptions = new HashMap<>();

  AdsDeltaDiscoveryRequestStreamObserver(StreamObserver<X> responseObserver,
                                         long streamId,
                                         Executor executor,
                                         DiscoveryServer<?, ?, V, X, Y> discoveryServer) {
    super(ANY_TYPE_URL, responseObserver, streamId, executor, discoveryServer);

    this.watches = new ConcurrentHashMap<>(Resources.V3.TYPE_URLS.size());
    this.latestVersion = new ConcurrentHashMap<>(Resources.V3.TYPE_URLS.size());
    this.responses = new ConcurrentHashMap<>(Resources.V3.TYPE_URLS.size());
    this.trackedResourceMap = new HashMap<>(Resources.V3.TYPE_URLS.size());
    this.pendingResourceMap = new HashMap<>(Resources.V3.TYPE_URLS.size());
  }

  @Override
  public void onNext(V request) {
    if (discoveryServer.wrapDeltaXdsRequest(request).getTypeUrl().isEmpty()) {
      closeWithError(
          Status.UNKNOWN
              .withDescription(String.format("[%d] type URL is required for ADS", streamId))
              .asRuntimeException());

      return;
    }

    super.onNext(request);
  }

  @Override
  void cancel() {
    watches.values().forEach(DeltaWatch::cancel);
  }

  @Override
  boolean ads() {
    return true;
  }

  @Override
  void setLatestVersion(String typeUrl, String version) {
    latestVersion.put(typeUrl, version);
    if (typeUrl.equals(Resources.V3.CLUSTER_TYPE_URL)) {
      hasClusterChanged = true;
    } else if (typeUrl.equals(Resources.V3.ENDPOINT_TYPE_URL)) {
      hasClusterChanged = false;
    }
  }

  @Override
  String latestVersion(String typeUrl) {
    return latestVersion.get(typeUrl);
  }

  @Override
  void setResponse(String typeUrl, String nonce, LatestDeltaDiscoveryResponse response) {
    responses.computeIfAbsent(typeUrl, s -> new ConcurrentHashMap<>())
        .put(nonce, response);
  }

  @Override
  LatestDeltaDiscoveryResponse clearResponse(String typeUrl, String nonce) {
    return responses.computeIfAbsent(typeUrl, s -> new ConcurrentHashMap<>())
        .remove(nonce);
  }

  @Override
  int responseCount(String typeUrl) {
    return responses.computeIfAbsent(typeUrl, s -> new ConcurrentHashMap<>())
        .size();
  }

  @Override
  Map<String, String> resourceVersions(String typeUrl) {
    Map<String, String> tracked = trackedResourceMap.getOrDefault(typeUrl, Collections.emptyMap());
    Set<String> subscriptions = customSubscriptions.get(typeUrl);
    if (subscriptions == null) {
      return tracked;
    }
    // Keep named interest after a removal or a NACK, without claiming an accepted content hash.
    Map<String, String> versions = new HashMap<>(tracked);
    subscriptions.stream().filter(name -> !name.equals("*")).forEach(name -> versions.putIfAbsent(name, ""));
    return versions;
  }

  @Override
  Set<String> pendingResources(String typeUrl) {
    return pendingResourceMap.getOrDefault(typeUrl, Collections.emptySet());
  }

  @Override
  boolean isWildcard(String typeUrl) {
    Resources.ResourceType resourceType = Resources.TYPE_URLS_TO_RESOURCE_TYPE.get(typeUrl);
    return customSubscriptions.getOrDefault(typeUrl, Collections.emptySet()).contains("*")
        || Resources.ResourceType.CLUSTER.equals(resourceType)
        || Resources.ResourceType.LISTENER.equals(resourceType);
  }

  @Override
  void updateTrackedResources(String typeUrl,
                              Map<String, String> resourcesVersions,
                              List<String> removedResources) {

    Map<String, String> trackedResources = trackedResourceMap.computeIfAbsent(typeUrl, s -> new HashMap<>());
    Set<String> pendingResources = pendingResourceMap.computeIfAbsent(typeUrl, s -> new HashSet<>());
    Set<String> subscriptions = customSubscriptions.get(typeUrl);
    resourcesVersions.forEach((k, v) -> {
      // A wildcard added while this response was in flight may cover previously dropped names.
      if (subscriptions == null || subscriptions.contains(k)
          || (subscriptions.contains("*") && !pendingResources.contains("*"))) {
        trackedResources.put(k, v);
        if (subscriptions == null) {
          pendingResources.remove(k);
        }
      }
    });
    removedResources.forEach(trackedResources::remove);
  }

  @Override
  void updateSubscriptions(String typeUrl,
                           List<String> resourceNamesSubscribe,
                           List<String> resourceNamesUnsubscribe) {

    Map<String, String> trackedResources = trackedResourceMap.computeIfAbsent(typeUrl, s -> new HashMap<>());
    Set<String> pendingResources = pendingResourceMap.computeIfAbsent(typeUrl, s -> new HashSet<>());
    if (Resources.TYPE_URLS_TO_RESOURCE_TYPE.containsKey(typeUrl)) {
      resourceNamesUnsubscribe.forEach(s -> {
        trackedResources.remove(s);
        pendingResources.remove(s);
      });
      pendingResources.addAll(resourceNamesSubscribe);
      return;
    }

    Set<String> subscriptions = customSubscriptions.computeIfAbsent(typeUrl, s -> {
      Set<String> initial = new HashSet<>();
      // Only an initial empty request implies a wildcard. Empty ACKs leave interest unchanged.
      if (resourceNamesSubscribe.isEmpty() && resourceNamesUnsubscribe.isEmpty()) {
        initial.add("*");
      }
      return initial;
    });
    for (String name : resourceNamesUnsubscribe) {
      if (subscriptions.remove(name)) {
        // If a wildcard still covers this name, the client needs confirmation that it can keep it.
        pendingResources.add(name);
      }
    }
    subscriptions.addAll(resourceNamesSubscribe);
    pendingResources.addAll(resourceNamesSubscribe);
    if (!subscriptions.contains("*")) {
      trackedResources.keySet().retainAll(subscriptions);
      pendingResources.retainAll(subscriptions);
    }
  }

  @Override
  void computeWatch(String typeUrl, Supplier<DeltaWatch> watchCreator) {
    watches.compute(typeUrl, (s, watch) -> {
      if (watch != null) {
        watch.cancel();
      }

      DeltaWatch next = watchCreator.get();
      if (customSubscriptions.containsKey(typeUrl)) {
        // Each watch consumes the current replay requests. New requests arriving before the ACK
        // belong to the next watch and must survive that ACK.
        pendingResourceMap.remove(typeUrl);
      }
      return next;
    });
  }
}
