package io.envoyproxy.controlplane.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class SnapshotResourcesContentHashTest {
  private static final Cluster FOO = Cluster.newBuilder().setName("foo").build();
  private static final Cluster BAR = Cluster.newBuilder().setName("bar").build();

  @Test
  public void iterationOrderDoesNotAffectVersion() {
    SnapshotResources<Cluster> first = SnapshotResources.createWithContentHash(ImmutableList.of(FOO, BAR));
    SnapshotResources<Cluster> second = SnapshotResources.createWithContentHash(ImmutableList.of(BAR, FOO));
    assertThat(first.version()).isEqualTo(second.version());
    assertThat(first.versionedResources()).isEqualTo(second.versionedResources());
    assertThat(first.resources()).containsEntry("foo", FOO).containsEntry("bar", BAR);
    assertThat(first.version(ImmutableList.of("foo"))).isEqualTo(first.version());
    assertThat(first.version(ImmutableList.of("unknown"))).isEqualTo(first.version());
  }

  @Test
  public void additionsChangesAndRemovalsChangeVersion() {
    String original = SnapshotResources.createWithContentHash(ImmutableList.of(FOO)).version();
    assertThat(SnapshotResources.createWithContentHash(ImmutableList.of(FOO, BAR)).version())
        .isNotEqualTo(original);
    Cluster changed = FOO.toBuilder().setType(Cluster.DiscoveryType.EDS).build();
    assertThat(SnapshotResources.createWithContentHash(ImmutableList.of(changed)).version())
        .isNotEqualTo(original);
    assertThat(SnapshotResources.createWithContentHash(Collections.<Cluster>emptyList()).version())
        .isNotEqualTo(original);
  }

  @Test
  public void consumesInputOnlyOnce() {
    AtomicInteger iterations = new AtomicInteger();
    Iterable<Cluster> input = () -> {
      assertThat(iterations.incrementAndGet()).isEqualTo(1);
      return ImmutableList.of(FOO, BAR).iterator();
    };
    SnapshotResources<Cluster> result = SnapshotResources.createWithContentHash(input);
    result.version();
    result.version(ImmutableList.of("foo"));
    assertThat(result.resources()).hasSize(2);
    assertThat(iterations.get()).isEqualTo(1);
  }

  @Test
  public void duplicateNamesAreRejected() {
    assertThatThrownBy(() -> SnapshotResources.createWithContentHash(ImmutableList.of(FOO, FOO)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void collectionEncodingHasKnownDigestsIncludingEmptyCollection() {
    assertThat(SnapshotResources.createWithContentHash(ImmutableList.of(FOO)).version())
        .isEqualTo("3fdf328deb3d294d019a3d415154726d51b549513a0610c61009f0cacccb39e5");
    SnapshotResources<Cluster> empty = SnapshotResources.createWithContentHash(Collections.emptyList());
    assertThat(empty.resources()).isEmpty();
    assertThat(empty.version()).isEqualTo("282f9c8e882ba567aacf078596f96b4fb1702481e6f9c490b9d1530392d55279");
  }
}
