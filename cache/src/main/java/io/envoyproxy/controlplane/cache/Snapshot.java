package io.envoyproxy.controlplane.cache;

import com.google.protobuf.Message;
import io.envoyproxy.controlplane.cache.Resources.ResourceType;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;

public abstract class Snapshot {

  /** Returns the version for this type URL. Snapshots may override this to serve custom types. */
  public String version(String typeUrl, List<String> resourceNames) {
    ResourceType type = Resources.TYPE_URLS_TO_RESOURCE_TYPE.get(typeUrl);
    return type == null ? "" : version(type, resourceNames);
  }

  public abstract String version(ResourceType resourceType, List<String> resourceNames);

  /** Returns resources indexed by name for built-in or custom type URLs. */
  public Map<String, VersionedResource<?>> resources(String typeUrl) {
    ResourceType type = Resources.TYPE_URLS_TO_RESOURCE_TYPE.get(typeUrl);
    return type == null ? Collections.emptyMap() : versionedResources(type);
  }

  public abstract Map<String, ? extends Message> resources(ResourceType resourceType);

  /**
   * Asserts that all of the given resource names have corresponding values in the given resources collection.
   *
   * @param parentTypeUrl     the type of the parent resources (source of the resource name refs)
   * @param dependencyTypeUrl the type of the given dependent resources
   * @param resourceNames     the set of dependent resource names that must exist
   * @param resources         the collection of resources whose names are being checked
   * @throws SnapshotConsistencyException if a name is given that does not exist in the resources collection
   */
  protected static <T extends Message> void ensureAllResourceNamesExist(
      String parentTypeUrl,
      String dependencyTypeUrl,
      Set<String> resourceNames,
      Map<String, VersionedResource<T>> resources) throws SnapshotConsistencyException {

    if (resourceNames.size() != resources.size()) {
      throw new SnapshotConsistencyException(
          String.format(
              "Mismatched %s -> %s reference and resource lengths, [%s] != %d",
              parentTypeUrl,
              dependencyTypeUrl,
              String.join(", ", resourceNames),
              resources.size()));
    }

    for (String name : resourceNames) {
      if (!resources.containsKey(name)) {
        throw new SnapshotConsistencyException(
            String.format(
                "%s named '%s', referenced by a %s, not listed in [%s]",
                dependencyTypeUrl,
                name,
                parentTypeUrl,
                String.join(", ", resources.keySet())));
      }
    }
  }

  public abstract Map<String, VersionedResource<? extends Message>> versionedResources(ResourceType resourceType);

  private static <T> Iterable<T> getIterableFromIterator(Iterator<T> iterator) {
    return () -> iterator;
  }

  protected static <T extends Message> Iterable<VersionedResource<T>> generateSnapshotResourceIterable(
      Iterable<T> resources) {
    return getIterableFromIterator(
        StreamSupport.stream(resources.spliterator(), false)
            .map((r) -> VersionedResource.create(r))
            .iterator());
  }
}
