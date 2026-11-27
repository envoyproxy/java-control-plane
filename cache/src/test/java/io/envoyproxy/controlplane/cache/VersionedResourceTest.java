package io.envoyproxy.controlplane.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.hash.Hashing;
import com.google.common.io.ByteStreams;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Duration;
import com.google.protobuf.ListValue;
import com.google.protobuf.Message;
import com.google.protobuf.Struct;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.Value;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class VersionedResourceTest {

  @Test
  public void contentHashUsesSerializedBytesAndPreservesResource() {
    Cluster cluster = Cluster.newBuilder().setName("foo").build();
    VersionedResource<Cluster> result = VersionedResource.createWithContentHash(cluster);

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
    Value first = Value.newBuilder().setStringValue("first").build();
    Value second = Value.newBuilder().setStringValue("second").build();
    assertThat(VersionedResource.createWithContentHash(ListValue.newBuilder()
        .addValues(first).addValues(second).build()).version())
        .isNotEqualTo(VersionedResource.createWithContentHash(ListValue.newBuilder()
            .addValues(second).addValues(first).build()).version());
  }

  @Test
  public void contentHashPreservesPresenceAndUnknownFields() {
    Cluster cluster = Cluster.newBuilder().setName("foo").build();
    String version = VersionedResource.createWithContentHash(cluster).version();
    assertThat(VersionedResource.createWithContentHash(cluster.toBuilder()
        .setConnectTimeout(Duration.getDefaultInstance()).build()).version()).isNotEqualTo(version);
    UnknownFieldSet unknown = UnknownFieldSet.newBuilder().addField(50000,
        UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build();
    assertThat(VersionedResource.createWithContentHash(cluster.toBuilder()
        .setUnknownFields(unknown).build()).version()).isNotEqualTo(version);
  }

  @Test
  public void contentHashTreatsAnyPayloadAsOpaqueBytes() throws IOException {
    Struct first = map("a", "b");
    Struct second = map("b", "a");
    assertThat(first).isEqualTo(second);
    assertThat(VersionedResource.createWithContentHash(Any.pack(first)).version())
        .isNotEqualTo(VersionedResource.createWithContentHash(Any.pack(second)).version());
    assertThat(VersionedResource.createWithContentHash(packDeterministically(first)).version())
        .isEqualTo(VersionedResource.createWithContentHash(packDeterministically(second)).version());
  }

  @Test
  public void existingFactoriesKeepTheirVersions() {
    Cluster cluster = Cluster.newBuilder().setName("foo").build();
    String expected = Hashing.sha256().hashString(
        cluster.getClass() + "@" + cluster.hashCode(), StandardCharsets.UTF_8).toString();
    assertThat(VersionedResource.create(cluster).version()).isEqualTo(expected);
    assertThat(VersionedResource.create(cluster, "explicit").version()).isEqualTo("explicit");
  }

  @Test
  public void serializationFailureRetainsCause() {
    IOException failure = new IOException("test failure");
    Message resource = (Message) Proxy.newProxyInstance(Message.class.getClassLoader(),
        new Class<?>[]{Message.class}, (proxy, method, args) -> {
          if (method.getName().equals("writeTo")) {
            throw failure;
          }
          return method.invoke(Cluster.getDefaultInstance(), args);
        });
    assertThatThrownBy(() -> VersionedResource.createWithContentHash(resource))
        .isInstanceOf(IllegalStateException.class).hasCause(failure);
  }

  @Test
  public void contentHashIsStableAcrossProcesses() throws Exception {
    assertThat(versionInProcess(0)).isEqualTo(versionInProcess(1000));
  }

  private static String versionInProcess(int warmup) throws Exception {
    String java = new File(System.getProperty("java.home"), "bin/java").getPath();
    String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Process process = new ProcessBuilder(java, "-cp", classpath, HashProcess.class.getName(),
        Integer.toString(warmup)).start();
    try {
      assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
      String output = new String(ByteStreams.toByteArray(process.getInputStream()), StandardCharsets.UTF_8).trim();
      String errors = new String(ByteStreams.toByteArray(process.getErrorStream()), StandardCharsets.UTF_8);
      assertThat(process.exitValue()).as(errors).isZero();
      assertThat(output).matches("[0-9a-f]{64}\\R[0-9a-f]{64}");
      return output;
    } finally {
      process.destroyForcibly();
    }
  }

  private static Struct map(String first, String second) {
    return Struct.newBuilder()
        .putFields(first, Value.newBuilder().setStringValue(first).build())
        .putFields(second, Value.newBuilder().setStringValue(second).build()).build();
  }

  private static Any packDeterministically(Struct message) throws IOException {
    byte[] bytes = new byte[message.getSerializedSize()];
    CodedOutputStream output = CodedOutputStream.newInstance(bytes);
    output.useDeterministicSerialization();
    message.writeTo(output);
    output.checkNoSpaceLeft();
    return Any.pack(message).toBuilder().setValue(ByteString.copyFrom(bytes)).build();
  }

  /** Separate JVM entry point, with unrelated identity-hash activity before descriptor loading. */
  public static final class HashProcess {
    /** Prints a content hash after varying unrelated JVM identity-hash activity. */
    public static void main(String[] args) {
      int checksum = 0;
      for (int i = 0; i < Integer.parseInt(args[0]); i++) {
        checksum ^= System.identityHashCode(new Object());
      }
      System.setProperty("versioned-resource-test.checksum", Integer.toString(checksum));
      Cluster cluster = Cluster.newBuilder().setName("foo").build();
      System.out.println(VersionedResource.createWithContentHash(cluster).version());
      System.out.println(SnapshotResources.createWithContentHash(Collections.singletonList(cluster)).version());
    }
  }
}
