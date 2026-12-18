package io.envoyproxy.controlplane.cache;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Message;
import java.util.Collection;
import java.util.Set;

/**
 * {@code Response} is a data class that contains the response for an assumed configuration type.
 */
public abstract class Response {

  @AutoValue
  abstract static class Value extends Response {}

  @AutoValue
  abstract static class Named extends Response {
    @Override
    public abstract Set<String> resourceNames();
  }

  public static Response create(XdsRequest request, Collection<? extends Message> resources,
      String version) {
    return new AutoValue_Response_Value(request, resources, version);
  }

  static Response create(XdsRequest request, Collection<? extends Message> resources,
                         String version, Set<String> resourceNames) {
    return new AutoValue_Response_Named(request, ImmutableList.copyOf(resources), version,
        ImmutableSet.copyOf(resourceNames));
  }

  /** Names used to track subscriptions, including explicit names absent from the protobuf. */
  public Set<String> resourceNames() {
    return resources().stream().map(Resources::getResourceName).collect(ImmutableSet.toImmutableSet());
  }

  /**
   * Returns the original request associated with the response.
   */
  public abstract XdsRequest request();

  /**
   * Returns the resources to include in the response.
   */
  public abstract Collection<? extends Message> resources();

  /**
   * Returns the version of the resources as tracked by the cache for the given type. Envoy responds with this version
   * as an acknowledgement.
   */
  public abstract String version();
}
