package io.envoyproxy.controlplane.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.hash.Hashing;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Duration;
import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.Value;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class VersionedResourceTest {

  @Test
  public void contentHashUsesSerializedBytesAndPreservesResource() {
    final Cluster cluster = Cluster.newBuilder().setName("foo").build();
    final VersionedResource<Cluster> result = VersionedResource.createWithContentHash(cluster);

    assertThat(result.resource()).isSameAs(cluster);
    assertThat(result.version()).isEqualTo(Hashing.sha256().hashBytes(cluster.toByteArray()).toString());
    assertThat(VersionedResource.createWithContentHash(cluster.toBuilder().setName("bar").build()).version())
        .isNotEqualTo(result.version());
  }

  @Test
  public void contentHashIgnoresMapInsertionOrder() {
    assertThat(VersionedResource.createWithContentHash(map("a", "b")).version())
        .isEqualTo(VersionedResource.createWithContentHash(map("b", "a")).version());
  }

  @Test
  public void contentHashPreservesRepeatedFieldOrder() {
    final Value first = Value.newBuilder().setStringValue("first").build();
    final Value second = Value.newBuilder().setStringValue("second").build();
    assertThat(VersionedResource.createWithContentHash(ListValue.newBuilder()
        .addValues(first).addValues(second).build()).version())
        .isNotEqualTo(VersionedResource.createWithContentHash(ListValue.newBuilder()
            .addValues(second).addValues(first).build()).version());
  }

  @Test
  public void contentHashPreservesPresenceAndUnknownFields() {
    final Cluster cluster = Cluster.newBuilder().setName("foo").build();
    final String version = VersionedResource.createWithContentHash(cluster).version();
    assertThat(VersionedResource.createWithContentHash(cluster.toBuilder()
        .setConnectTimeout(Duration.getDefaultInstance()).build()).version()).isNotEqualTo(version);
    final UnknownFieldSet unknown = UnknownFieldSet.newBuilder().addField(50000,
        UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
    assertThat(VersionedResource.createWithContentHash(cluster.toBuilder()
        .setUnknownFields(unknown).build()).version()).isNotEqualTo(version);
  }

  @Test
  public void contentHashTreatsAnyPayloadAsOpaqueBytes() throws IOException {
    // Concatenating single-entry messages gives two valid encodings of the same map.
    final ByteString a = Struct.newBuilder().putFields("a",
        Value.newBuilder().setStringValue("one").build()).build().toByteString();
    final ByteString b = Struct.newBuilder().putFields("b",
        Value.newBuilder().setStringValue("two").build()).build().toByteString();
    final Any first = Any.pack(Struct.getDefaultInstance()).toBuilder().setValue(a.concat(b)).build();
    final Any second = first.toBuilder().setValue(b.concat(a)).build();
    assertThat(first.getValue()).isNotEqualTo(second.getValue());
    final Struct firstMap = first.unpack(Struct.class);
    final Struct secondMap = second.unpack(Struct.class);
    assertThat(firstMap).isEqualTo(secondMap);
    assertThat(VersionedResource.createWithContentHash(first).version())
        .isNotEqualTo(VersionedResource.createWithContentHash(second).version());
    assertThat(VersionedResource.createWithContentHash(packDeterministically(firstMap)).version())
        .isEqualTo(VersionedResource.createWithContentHash(packDeterministically(secondMap)).version());
  }

  @Test
  public void existingFactoriesKeepTheirVersions() {
    final Cluster cluster = Cluster.newBuilder().setName("foo").build();
    final String expected = Hashing.sha256().hashString(
        cluster.getClass() + "@" + cluster.hashCode(), StandardCharsets.UTF_8).toString();
    assertThat(VersionedResource.create(cluster).version()).isEqualTo(expected);
    assertThat(VersionedResource.create(cluster, "explicit").version()).isEqualTo("explicit");
  }

  private static Struct map(final String first, final String second) {
    return Struct.newBuilder()
        .putFields(first, Value.newBuilder().setStringValue(first).build())
        .putFields(second, Value.newBuilder().setStringValue(second).build()).build();
  }

  private static Any packDeterministically(final Struct message) throws IOException {
    final byte[] bytes = new byte[message.getSerializedSize()];
    final CodedOutputStream output = CodedOutputStream.newInstance(bytes);
    output.useDeterministicSerialization();
    message.writeTo(output);
    output.checkNoSpaceLeft();
    return Any.pack(message).toBuilder().setValue(ByteString.copyFrom(bytes)).build();
  }

}
