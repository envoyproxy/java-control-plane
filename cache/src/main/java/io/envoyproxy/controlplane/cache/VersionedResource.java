package io.envoyproxy.controlplane.cache;

import com.google.auto.value.AutoValue;
import com.google.common.hash.Funnels;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@AutoValue
public abstract class VersionedResource<T extends Message> {

  /**
   * Returns a new {@link VersionedResource} instance.
   *
   * @param resource the resource
   * @param version  the version associated with the resource
   * @param <T>      the type of resource
   */
  public static <T extends Message> VersionedResource<T> create(T resource, String version) {
    return new AutoValue_VersionedResource<>(
        resource,
        version
    );
  }

  /**
   * Returns a new {@link VersionedResource} instance.
   *
   * @param resource the resource
   * @param <T>      the type of resource
   */
  public static <T extends Message> VersionedResource<T> create(T resource) {
    return new AutoValue_VersionedResource<>(
        resource,
        // todo: is this a stable hash?
        Hashing.sha256()
            .hashString(resourceHashCode(resource), StandardCharsets.UTF_8)
            .toString()
    );
  }

  /**
   * Returns a resource versioned by the SHA-256 hash of its deterministically serialized content.
   *
   * <p>Equal messages serialized by the same protobuf implementation have the same version across
   * processes. This is not a canonical representation across protobuf runtime or schema changes.
   * Embedded {@code Any} payloads are opaque bytes and must be packed deterministically by callers
   * when their contents require stable serialization. Unknown fields are included in the hash.
   *
   * @param resource the resource
   * @param <T> the type of resource
   * @return the resource with a content-based version
   */
  public static <T extends Message> VersionedResource<T> createWithContentHash(final T resource) {
    // Stream deterministic serialization into the hash without allocating the full encoded resource.
    final Hasher hasher = Hashing.sha256().newHasher();
    final CodedOutputStream output =
        CodedOutputStream.newInstance(Funnels.asOutputStream(hasher));
    output.useDeterministicSerialization();
    try {
      resource.writeTo(output);
      output.flush();
    } catch (final IOException e) {
      throw new IllegalStateException("Failed to serialize resource for versioning", e);
    }
    // Derive the version from encoded content rather than the object's Java hashCode().
    return create(resource, hasher.hash().toString());
  }

  private static <T extends Message> String resourceHashCode(T resource) {
    return resource.getClass() + "@" + resource.hashCode();
  }

  /**
   * Returns the resource.
   */
  public abstract T resource();

  /**
   * Returns the version associated with the resource.
   */
  public abstract String version();

}
