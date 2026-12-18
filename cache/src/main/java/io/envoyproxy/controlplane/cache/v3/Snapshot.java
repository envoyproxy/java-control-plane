package io.envoyproxy.controlplane.cache.v3;

import static com.google.common.base.Preconditions.checkArgument;
import static io.envoyproxy.controlplane.cache.Resources.TYPE_URLS_TO_RESOURCE_TYPE;

import com.google.auto.value.AutoValue;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.protobuf.Message;
import io.envoyproxy.controlplane.cache.Resources;
import io.envoyproxy.controlplane.cache.Resources.ResourceType;
import io.envoyproxy.controlplane.cache.SnapshotConsistencyException;
import io.envoyproxy.controlplane.cache.SnapshotResources;
import io.envoyproxy.controlplane.cache.VersionedResource;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.TypedExtensionConfig;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.Secret;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code Snapshot} is a data class that contains an internally consistent snapshot of v3 xDS resources. Snapshots
 * should have distinct versions per node group.
 */
public abstract class Snapshot extends io.envoyproxy.controlplane.cache.Snapshot {

  // Keep the new property off the abstract API implemented by existing Snapshot subclasses.
  @AutoValue
  abstract static class Value extends Snapshot {
    @Override
    abstract Map<String, CustomResources> customResources();
  }

  @AutoValue
  abstract static class CustomResources {
    abstract Map<String, VersionedResource<?>> resources();

    abstract String version();
  }

  /**
   * Returns a new {@link io.envoyproxy.controlplane.cache.v3.Snapshot} instance that is versioned uniformly across all
   * resources.
   *
   * @param clusters  the cluster resources in this snapshot
   * @param endpoints the endpoint resources in this snapshot
   * @param listeners the listener resources in this snapshot
   * @param routes    the route resources in this snapshot
   * @param version   the version associated with all resources in this snapshot
   */
  public static Snapshot create(
      Iterable<Cluster> clusters,
      Iterable<ClusterLoadAssignment> endpoints,
      Iterable<Listener> listeners,
      Iterable<RouteConfiguration> routes,
      Iterable<Secret> secrets,
      String version) {

    return create(clusters, endpoints, listeners, routes, secrets, Collections.emptySet(), version);
  }

  /**
   * Returns a new {@link io.envoyproxy.controlplane.cache.v3.Snapshot} instance that is versioned uniformly across all
   * resources, including ECDS extension configs.
   *
   * @param clusters         the cluster resources in this snapshot
   * @param endpoints        the endpoint resources in this snapshot
   * @param listeners        the listener resources in this snapshot
   * @param routes           the route resources in this snapshot
   * @param secrets          the secret resources in this snapshot
   * @param extensionConfigs the ECDS extension config resources in this snapshot
   * @param version          the version associated with all resources in this snapshot
   */
  public static Snapshot create(
      Iterable<Cluster> clusters,
      Iterable<ClusterLoadAssignment> endpoints,
      Iterable<Listener> listeners,
      Iterable<RouteConfiguration> routes,
      Iterable<Secret> secrets,
      Iterable<TypedExtensionConfig> extensionConfigs,
      String version) {

    return new AutoValue_Snapshot_Value(
        SnapshotResources
            .create(generateSnapshotResourceIterable(clusters), version),
        SnapshotResources
            .create(generateSnapshotResourceIterable(endpoints), version),
        SnapshotResources
            .create(generateSnapshotResourceIterable(listeners), version),
        SnapshotResources
            .create(generateSnapshotResourceIterable(routes), version),
        SnapshotResources
            .create(generateSnapshotResourceIterable(secrets), version),
        SnapshotResources
            .create(generateSnapshotResourceIterable(extensionConfigs), version),
        ImmutableMap.of());
  }

  /**
   * Returns a new {@link io.envoyproxy.controlplane.cache.v3.Snapshot} instance that has separate versions for each
   * resource type.
   *
   * @param clusters         the cluster resources in this snapshot
   * @param clustersVersion  the version of the cluster resources
   * @param endpoints        the endpoint resources in this snapshot
   * @param endpointsVersion the version of the endpoint resources
   * @param listeners        the listener resources in this snapshot
   * @param listenersVersion the version of the listener resources
   * @param routes           the route resources in this snapshot
   * @param routesVersion    the version of the route resources
   */
  public static Snapshot create(
      Iterable<Cluster> clusters,
      String clustersVersion,
      Iterable<ClusterLoadAssignment> endpoints,
      String endpointsVersion,
      Iterable<Listener> listeners,
      String listenersVersion,
      Iterable<RouteConfiguration> routes,
      String routesVersion,
      Iterable<Secret> secrets,
      String secretsVersion) {

    return create(clusters, clustersVersion, endpoints, endpointsVersion, listeners, listenersVersion,
        routes, routesVersion, secrets, secretsVersion, Collections.emptySet(), "");
  }

  /**
   * Returns a new {@link io.envoyproxy.controlplane.cache.v3.Snapshot} instance that has separate versions for each
   * resource type, including ECDS extension configs.
   *
   * @param clusters                the cluster resources in this snapshot
   * @param clustersVersion         the version of the cluster resources
   * @param endpoints               the endpoint resources in this snapshot
   * @param endpointsVersion        the version of the endpoint resources
   * @param listeners               the listener resources in this snapshot
   * @param listenersVersion        the version of the listener resources
   * @param routes                  the route resources in this snapshot
   * @param routesVersion           the version of the route resources
   * @param secrets                 the secret resources in this snapshot
   * @param secretsVersion          the version of the secret resources
   * @param extensionConfigs        the ECDS extension config resources in this snapshot
   * @param extensionConfigsVersion the version of the ECDS extension config resources
   */
  public static Snapshot create(
      Iterable<Cluster> clusters,
      String clustersVersion,
      Iterable<ClusterLoadAssignment> endpoints,
      String endpointsVersion,
      Iterable<Listener> listeners,
      String listenersVersion,
      Iterable<RouteConfiguration> routes,
      String routesVersion,
      Iterable<Secret> secrets,
      String secretsVersion,
      Iterable<TypedExtensionConfig> extensionConfigs,
      String extensionConfigsVersion) {

    // TODO(snowp): add a builder alternative
    return new AutoValue_Snapshot_Value(
        SnapshotResources.create(generateSnapshotResourceIterable(clusters),
            clustersVersion),
        SnapshotResources.create(generateSnapshotResourceIterable(endpoints),
            endpointsVersion),
        SnapshotResources.create(generateSnapshotResourceIterable(listeners),
            listenersVersion),
        SnapshotResources
            .create(generateSnapshotResourceIterable(routes), routesVersion),
        SnapshotResources.create(generateSnapshotResourceIterable(secrets),
            secretsVersion),
        SnapshotResources.create(generateSnapshotResourceIterable(extensionConfigs),
            extensionConfigsVersion),
        ImmutableMap.of());
  }

  /**
   * Creates a snapshot with all individual and collection versions derived from content.
   *
   * <p>Both Delta and state-of-the-world xDS use content-based versions. See
   * {@link SnapshotResources#createWithContentHash(Iterable)} for collection versioning and
   * {@link VersionedResource#createWithContentHash(Message)} for serialization guarantees.
   *
   * @param clusters the cluster resources
   * @param endpoints the endpoint resources
   * @param listeners the listener resources
   * @param routes the route resources
   * @param secrets the secret resources
   * @return the snapshot
   */
  public static Snapshot createWithContentHash(
      final Iterable<Cluster> clusters,
      final Iterable<ClusterLoadAssignment> endpoints,
      final Iterable<Listener> listeners,
      final Iterable<RouteConfiguration> routes,
      final Iterable<Secret> secrets) {

    return createWithContentHash(clusters, endpoints, listeners, routes, secrets, Collections.emptySet());
  }

  /**
   * Creates a snapshot with all individual and collection versions derived from content.
   *
   * <p>Both Delta and state-of-the-world xDS use content-based versions. See
   * {@link SnapshotResources#createWithContentHash(Iterable)} for collection versioning and
   * {@link VersionedResource#createWithContentHash(Message)} for serialization guarantees.
   *
   * @param clusters the cluster resources
   * @param endpoints the endpoint resources
   * @param listeners the listener resources
   * @param routes the route resources
   * @param secrets the secret resources
   * @param extensionConfigs the ECDS extension config resources
   * @return the snapshot
   */
  public static Snapshot createWithContentHash(
      final Iterable<Cluster> clusters,
      final Iterable<ClusterLoadAssignment> endpoints,
      final Iterable<Listener> listeners,
      final Iterable<RouteConfiguration> routes,
      final Iterable<Secret> secrets,
      final Iterable<TypedExtensionConfig> extensionConfigs) {

    return new AutoValue_Snapshot_Value(
        SnapshotResources.createWithContentHash(clusters),
        SnapshotResources.createWithContentHash(endpoints),
        SnapshotResources.createWithContentHash(listeners),
        SnapshotResources.createWithContentHash(routes),
        SnapshotResources.createWithContentHash(secrets),
        SnapshotResources.createWithContentHash(extensionConfigs),
        ImmutableMap.of());
  }

  /**
   * Creates an empty snapshot with the given version.
   *
   * @param version the version of the snapshot resources
   */
  public static Snapshot createEmpty(String version) {
    return create(Collections.emptySet(), Collections.emptySet(),
            Collections.emptySet(), Collections.emptySet(), Collections.emptySet(), version);
  }

  /**
   * Returns a new snapshot replacing all resources of this custom type. Each message must have
   * a unique, nonempty string field named {@code name}. For other messages, use the map overload.
   *
   * @param typeUrl the canonical protobuf type URL, e.g. {@code type.googleapis.com/example.Policy}
   * @param resources the complete collection of resources for this type
   * @param version the new nonempty collection version
   */
  public Snapshot withCustomResources(String typeUrl, Iterable<? extends Message> resources, String version) {
    ImmutableMap.Builder<String, Message> named = ImmutableMap.builder();
    for (Message resource : resources) {
      String name = Resources.getResourceName(resource);
      checkArgument(!name.isEmpty(), "Resource of type %s needs an explicit name. Use the map overload.", typeUrl);
      named.put(name, resource);
    }
    return withCustomResources(typeUrl, named.buildOrThrow(), version);
  }

  /**
   * Returns a new snapshot replacing all resources of this custom type, indexed by explicit name.
   * Delta sends the name in each resource envelope and derives the version from message contents.
   * SotW clients must identify resources from their payload. An empty map clears the type.
   *
   * @param typeUrl the canonical protobuf type URL, e.g. {@code type.googleapis.com/example.Policy}
   * @param resources messages keyed by nonempty names matching any name in the message
   * @param version the new nonempty collection version
   */
  public Snapshot withCustomResources(String typeUrl, Map<String, ? extends Message> resources, String version) {
    checkArgument(Resources.isV3TypeUrl(typeUrl) && !TYPE_URLS_TO_RESOURCE_TYPE.containsKey(typeUrl),
        "Expected a custom xDS type URL, got %s", typeUrl);
    checkArgument(!Strings.isNullOrEmpty(version), "Empty version for %s", typeUrl);
    String typeName = typeUrl.substring(typeUrl.indexOf('/') + 1);
    ImmutableMap.Builder<String, VersionedResource<?>> versioned = ImmutableMap.builder();
    resources.forEach((name, message) -> {
      checkArgument(!Strings.isNullOrEmpty(name) && !name.equals("*"), "Invalid resource name for %s", typeUrl);
      checkArgument(typeName.equals(message.getDescriptorForType().getFullName()),
          "Resource %s does not match type URL %s", name, typeUrl);
      String messageName = Resources.getResourceName(message);
      checkArgument(messageName.isEmpty() || messageName.equals(name),
          "Resource name %s does not match key %s", messageName, name);
      versioned.put(name, VersionedResource.createWithContentHash(message));
    });

    Map<String, CustomResources> updated = ImmutableMap.<String, CustomResources>builder()
        .putAll(customResources())
        .put(typeUrl, new AutoValue_Snapshot_CustomResources(versioned.buildOrThrow(), version))
        .buildKeepingLast();
    return new AutoValue_Snapshot_Value(clusters(), endpoints(), listeners(), routes(), secrets(),
        extensionConfigs(), updated);
  }

  /**
   * Returns all v3 cluster items in the CDS payload.
   */
  public abstract SnapshotResources<Cluster> clusters();

  /**
   * Returns all v3 endpoint items in the EDS payload.
   */
  public abstract SnapshotResources<ClusterLoadAssignment> endpoints();

  /**
   * Returns all listener items in the LDS payload.
   */
  public abstract SnapshotResources<Listener> listeners();

  /**
   * Returns all route items in the RDS payload.
   */
  public abstract SnapshotResources<RouteConfiguration> routes();

  /**
   * Returns all secret items in the SDS payload.
   */
  public abstract SnapshotResources<Secret> secrets();

  /**
   * Returns all extension config items in the ECDS payload.
   */
  public abstract SnapshotResources<TypedExtensionConfig> extensionConfigs();

  Map<String, CustomResources> customResources() {
    return ImmutableMap.of();
  }

  /**
   * Asserts that all dependent resources are included in the snapshot. All EDS resources are listed by name in CDS
   * resources, and all RDS resources are listed by name in LDS resources.
   *
   * <p>Note that clusters and listeners are requested without name references, so Envoy will accept the snapshot list
   * of clusters as-is, even if it does not match all references found in xDS.
   *
   * @throws SnapshotConsistencyException if the snapshot is not consistent
   */
  public void ensureConsistent() throws SnapshotConsistencyException {
    Set<String> clusterEndpointRefs =
        Resources.getResourceReferences(clusters().versionedResources().values());

    ensureAllResourceNamesExist(Resources.V3.CLUSTER_TYPE_URL, Resources.V3.ENDPOINT_TYPE_URL,
        clusterEndpointRefs, endpoints().versionedResources());

    Set<String> listenerRouteRefs =
        Resources.getResourceReferences(listeners().versionedResources().values());

    ensureAllResourceNamesExist(Resources.V3.LISTENER_TYPE_URL, Resources.V3.ROUTE_TYPE_URL,
        listenerRouteRefs, routes().versionedResources());
  }

  /**
   * Returns the resources with the given type.
   *
   * @param typeUrl the type URL of the requested resource type
   */
  @Override
  public Map<String, VersionedResource<?>> resources(String typeUrl) {
    CustomResources custom = customResources().get(typeUrl);
    return custom == null ? super.resources(typeUrl) : custom.resources();
  }

  /**
   * Returns the resources with the given type.
   *
   * @param resourceType the requested resource type
   */
  public Map<String, ? extends Message> resources(ResourceType resourceType) {
    switch (resourceType) {
      case CLUSTER:
        return (Map) clusters().resources();
      case ENDPOINT:
        return (Map) endpoints().resources();
      case LISTENER:
        return (Map) listeners().resources();
      case ROUTE:
        return (Map) routes().resources();
      case SECRET:
        return (Map) secrets().resources();
      case EXTENSION_CONFIG:
        return (Map) extensionConfigs().resources();
      default:
        return ImmutableMap.of();
    }
  }

  /**
   * Returns the resources with the given type.
   *
   * @param resourceType the requested resource type
   */
  public Map<String, VersionedResource<?>> versionedResources(ResourceType resourceType) {
    switch (resourceType) {
      case CLUSTER:
        return (Map) clusters().versionedResources();
      case ENDPOINT:
        return (Map) endpoints().versionedResources();
      case LISTENER:
        return (Map) listeners().versionedResources();
      case ROUTE:
        return (Map) routes().versionedResources();
      case SECRET:
        return (Map) secrets().versionedResources();
      case EXTENSION_CONFIG:
        return (Map) extensionConfigs().versionedResources();
      default:
        return ImmutableMap.of();
    }
  }

  /**
   * Returns the version in this snapshot for the given resource type.
   *
   * @param typeUrl the type URL of the requested resource type
   */
  public String version(String typeUrl) {
    return version(typeUrl, Collections.emptyList());
  }

  /**
   * Returns the version in this snapshot for the given resource type.
   *
   * @param typeUrl       the type URL of the requested resource type
   * @param resourceNames list of requested resource names, used to calculate a version for the given resources
   */
  @Override
  public String version(String typeUrl, List<String> resourceNames) {
    CustomResources custom = customResources().get(typeUrl);
    return custom == null ? super.version(typeUrl, resourceNames) : custom.version();
  }

  public String version(ResourceType resourceType) {
    return version(resourceType, Collections.emptyList());
  }

  /**
   * Returns the version in this snapshot for the given resource type.
   *
   * @param resourceType  the the requested resource type
   * @param resourceNames list of requested resource names, used to calculate a version for the given resources
   */
  @Override
  public String version(ResourceType resourceType, List<String> resourceNames) {
    switch (resourceType) {
      case CLUSTER:
        return clusters().version(resourceNames);
      case ENDPOINT:
        return endpoints().version(resourceNames);
      case LISTENER:
        return listeners().version(resourceNames);
      case ROUTE:
        return routes().version(resourceNames);
      case SECRET:
        return secrets().version(resourceNames);
      case EXTENSION_CONFIG:
        return extensionConfigs().version(resourceNames);
      default:
        return "";
    }
  }
}
