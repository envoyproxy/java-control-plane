package io.envoyproxy.controlplane.cache;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class CacheStatusInfoAggregator<T> {
  private final ConcurrentMap<T, ConcurrentMap<Resources.ResourceType, CacheStatusInfo<T>>> statuses =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<T, ConcurrentMap<Resources.ResourceType, DeltaCacheStatusInfo<T>>> deltaStatuses =
      new ConcurrentHashMap<>();

  // Keep one pair of watch sets per group. A custom type URL lives only as long as its watch.
  private final ConcurrentMap<T, CustomStatus<T>> customStatuses = new ConcurrentHashMap<>();

  static final class CustomStatus<T> {
    final CacheStatusInfo<T> sotw;
    final DeltaCacheStatusInfo<T> delta;

    CustomStatus(T group) {
      sotw = new CacheStatusInfo<>(group);
      delta = new DeltaCacheStatusInfo<>(group);
    }
  }

  CustomStatus<T> getCustomStatus(T group) {
    return customStatuses.get(group);
  }

  CustomStatus<T> getOrAddCustomStatus(T group) {
    return customStatuses.computeIfAbsent(group, CustomStatus::new);
  }

  Stream<StatusInfo<T>> allStatuses(T group) {
    Stream<StatusInfo<T>> builtIn = Stream.concat(getStatus(group).values().stream(),
        getDeltaStatus(group).values().stream());
    CustomStatus<T> custom = getCustomStatus(group);
    return custom == null ? builtIn : Stream.concat(builtIn, Stream.of(custom.sotw, custom.delta));
  }

  public Collection<T> groups() {
    return Stream.of(statuses.keySet(), deltaStatuses.keySet(), customStatuses.keySet())
        .flatMap(Collection::stream).collect(Collectors.toSet());
  }

  /** Removes all watch state for this group. */
  public void remove(T group) {
    statuses.remove(group);
    deltaStatuses.remove(group);
    customStatuses.remove(group);
  }

  /**
   * Returns map of delta status infos for group identifier.
   *
   * @param group group identifier.
   */
  public Map<Resources.ResourceType, DeltaCacheStatusInfo<T>> getDeltaStatus(T group) {
    return deltaStatuses.getOrDefault(group, new ConcurrentHashMap<>());
  }

  /**
   * Returns map of status infos for group identifier.
   *
   * @param group group identifier.
   */
  public Map<Resources.ResourceType, CacheStatusInfo<T>> getStatus(T group) {
    return statuses.getOrDefault(group, new ConcurrentHashMap<>());
  }

  /**
   * Check if statuses for specific group have any watcher.
   *
   * @param group group identifier.
   * @return true if statuses for specific group have any watcher.
   */
  public boolean hasStatuses(T group) {
    return allStatuses(group).anyMatch(status -> status.numWatches() > 0);
  }

  /**
   * Returns delta status info for group identifier and creates new one if it doesn't exist.
   *
   * @param group        group identifier.
   * @param resourceType resource type.
   */
  public DeltaCacheStatusInfo<T> getOrAddDeltaStatusInfo(T group, Resources.ResourceType resourceType) {
    return deltaStatuses.computeIfAbsent(group, g -> new ConcurrentHashMap<>())
        .computeIfAbsent(resourceType, s -> new DeltaCacheStatusInfo<>(group));
  }

  /**
   * Returns status info for group identifier and creates new one if it doesn't exist.
   *
   * @param group        group identifier.
   * @param resourceType resource type.
   */
  public CacheStatusInfo<T> getOrAddStatusInfo(T group, Resources.ResourceType resourceType) {
    return statuses.computeIfAbsent(group, g -> new ConcurrentHashMap<>())
        .computeIfAbsent(resourceType, s -> new CacheStatusInfo<>(group));
  }
}
