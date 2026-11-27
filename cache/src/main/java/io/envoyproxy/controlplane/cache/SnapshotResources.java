package io.envoyproxy.controlplane.cache;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.protobuf.Message;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collector;
import java.util.stream.StreamSupport;

@AutoValue
public abstract class SnapshotResources<T extends Message> {

  /**
   * Returns a new {@link SnapshotResources} instance.
   *
   * @param resources the resources in this collection
   * @param version   the version associated with the resources in this collection
   * @param <T>       the type of resources in this collection
   */
  public static <T extends Message> SnapshotResources<T> create(
      Iterable<?> resources,
      String version) {
    ResourceMapBuilder<T> resourcesMapBuilder = createResourcesMap(resources);
    return new AutoValue_SnapshotResources<>(
        resourcesMapBuilder.getVersionedResources(),
        resourcesMapBuilder.getResources(),
        (r) -> version
    );
  }


  /**
   * Returns a new {@link SnapshotResources} instance with versions by resource name.
   *
   * @param resources       the resources in this collection
   * @param versionResolver version resolver for the resources in this collection
   * @param <T>             the type of resources in this collection
   */
  public static <T extends Message> SnapshotResources<T> create(
      Iterable<VersionedResource<T>> resources,
      ResourceVersionResolver versionResolver) {
    ResourceMapBuilder<T> resourcesMapBuilder = createResourcesMap(resources);
    return new AutoValue_SnapshotResources<>(
        resourcesMapBuilder.getVersionedResources(),
        resourcesMapBuilder.getResources(),
        versionResolver);
  }

  /**
   * Creates a collection with content-based individual resource and collection versions.
   *
   * <p>Each resource is hashed once using {@link VersionedResource#createWithContentHash(Message)}.
   * The collection version hashes the resulting name/version pairs in resource-name order, so
   * additions, changes and removals change its version, but input iteration order does not.
   * Empty collections have a nonempty version. Versions are scoped to a resource type; empty
   * collections of different types can have the same version.
   *
   * <p>The same full-collection version is returned for every subscription. This factory does not
   * change xDS subscription, deletion or dependency-warming semantics.
   *
   * @param resources the resources, which are consumed once and must have unique names
   * @param <T> the type of resource
   * @return the resources with content-based versions
   */
  public static <T extends Message> SnapshotResources<T> createWithContentHash(final Iterable<T> resources) {
    // Compute each individual version and index the resources by their xDS names.
    final ResourceMapBuilder<T> builder = new ResourceMapBuilder<>();
    for (final T resource : resources) {
      builder.put(VersionedResource.createWithContentHash(resource));
    }
    final Map<String, VersionedResource<T>> resourcesByName = builder.getVersionedResources();

    // Identify the collection hash format and include the number of resources.
    final Hasher hasher = Hashing.sha256().newHasher();
    // Format v1: fixed domain prefix, little-endian entry count, then sorted name/version
    // pairs. Each string is UTF-8 encoded and prefixed with its little-endian byte length.
    hasher.putString("java-control-plane:collection:v1", StandardCharsets.UTF_8).putInt(resourcesByName.size());

    // Sort by name so input iteration order does not affect the collection version.
    ImmutableSortedMap.copyOf(resourcesByName).forEach((name, resource) -> {
      hashString(hasher, name);
      hashString(hasher, resource.version());
    });

    // Keep the resource maps and use the full-collection version for every subscription.
    final String version = hasher.hash().toString();
    return new AutoValue_SnapshotResources<>(resourcesByName, builder.getResources(), ignoredResourceNames -> version);
  }

  private static void hashString(final Hasher hasher, final String value) {
    // Prefix the UTF-8 byte length to keep successive strings unambiguous.
    final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    hasher.putInt(bytes.length).putBytes(bytes);
  }

  private static <T extends Message> ResourceMapBuilder<T> createResourcesMap(
      Iterable<?> resources) {

    return StreamSupport.stream(resources.spliterator(), false)
        .collect(
            Collector.of(
                ResourceMapBuilder<T>::new,
                ResourceMapBuilder::put,
                ResourceMapBuilder::putAll));
  }

  /**
   * Returns a map of the resources in this collection, where the key is the name of the resource.
   */
  public abstract Map<String, VersionedResource<T>> versionedResources();

  /**
   * Returns a map of the resources in this collection, where the key is the name of the resource.
   */
  public abstract Map<String, T> resources();

  /**
   * Returns the version associated with this all resources in this collection.
   */
  public String version() {
    return resourceVersionResolver().version();
  }

  /**
   * Returns the version associated with the requested resources in this collection.
   *
   * @param resourceNames list of list of requested resources.
   */
  public String version(List<String> resourceNames) {
    return resourceVersionResolver().version(resourceNames);
  }

  /**
   * Returns the version resolver associated with this resources in this collection.
   */
  public abstract ResourceVersionResolver resourceVersionResolver();

}
