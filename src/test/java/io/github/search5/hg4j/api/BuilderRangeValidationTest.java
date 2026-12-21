/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/** {@code build()} of the limit and policy builders rejects values outside the documented ranges and never resolves a name. */
class BuilderRangeValidationTest {
    private static void diffField(String name, BiFunction<DiffLimits.Builder, Long, DiffLimits.Builder> set) {
        for (long bad : new long[] {0L, -1L, Long.MIN_VALUE}) {
            assertThatThrownBy(() -> set.apply(DiffLimits.builder(), bad).build())
                    .as("%s=%d", name, bad).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(name);
        }
        assertThatCode(() -> set.apply(DiffLimits.builder(), 1L).build()).doesNotThrowAnyException();
        assertThatCode(() -> set.apply(DiffLimits.builder(), null).build()).doesNotThrowAnyException();
    }

    @Test
    void diffLimitsRejectZeroAndNegativeValuesForEveryField() {
        diffField("sideMaxBytes", DiffLimits.Builder::sideMaxBytes);
        diffField("sideMaxLines", DiffLimits.Builder::sideMaxLines);
        diffField("lineMaxBytes", DiffLimits.Builder::lineMaxBytes);
        diffField("resultMaxBytes", DiffLimits.Builder::resultMaxBytes);
        diffField("resultMaxLines", DiffLimits.Builder::resultMaxLines);
        diffField("requestTotalMaxBytes", DiffLimits.Builder::requestTotalMaxBytes);
        diffField("requestTotalMaxLines", DiffLimits.Builder::requestTotalMaxLines);
        diffField("fileCountMax", DiffLimits.Builder::fileCountMax);
        assertThatCode(() -> DiffLimits.builder().build()).doesNotThrowAnyException();
    }

    private static void level(String name, java.util.function.BiFunction<ServerFeatures.Builder, Integer, ServerFeatures.Builder> set,
            int lowestOk, int highestOk, Integer tooLow, Integer tooHigh) {
        for (int ok : new int[] {lowestOk, highestOk}) {
            assertThatCode(() -> set.apply(ServerFeatures.builder(), ok).build()).as("%s=%d", name, ok).doesNotThrowAnyException();
        }
        assertThatCode(() -> set.apply(ServerFeatures.builder(), null).build()).doesNotThrowAnyException();
        for (Integer bad : new Integer[] {tooLow, tooHigh}) {
            if (bad != null) {
                assertThatThrownBy(() -> set.apply(ServerFeatures.builder(), bad).build())
                        .as("%s=%d", name, bad).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(name);
            }
        }
    }

    @Test
    void serverFeaturesRejectLevelsOutsideTheSpecifiedRanges() {
        level("zlibLevel", ServerFeatures.Builder::zlibLevel, -1, 9, -2, 10);
        level("zstdLevel", ServerFeatures.Builder::zstdLevel, -5, 22, null, 23); // zero and negative values are accepted
        level("revlogZstdLevel", ServerFeatures.Builder::revlogZstdLevel, 0, 22, -1, 23);
        level("largefilesMinSizeMiB", ServerFeatures.Builder::largefilesMinSizeMiB, 0, 10_000, -1, null);
        assertThatCode(() -> ServerFeatures.builder().build()).doesNotThrowAnyException();
    }

    @Test
    void addressPolicyRejectsAMalformedRangeWhenBuilding() {
        for (String bad : new String[] {"10.0.0.0/33", "::1/129", "10.0.0.0/x", "10.0.0.0/-1", "10.0.0/8", "300.1.1.1", "1.2.3.4/", "10.0.0.0/8/9", "", "zz::zz", "10.0.0.0/+8", "10.0.0.0/08", "::1/+8", "::1/0128", "::1%1", "fe80::1%eth0", "127.1", "0x7f.0.0.1", "2130706433", "010.0.0.1", "localhost"}) {
            assertThatThrownBy(() -> AddressPolicy.builder().deny(bad).build()).as("deny %s", bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> AddressPolicy.builder().allow(bad).build()).as("allow %s", bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void addressPolicyChecksLiteralsOnlyAndDoesNotResolveNames() {
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> AddressPolicy.builder().allow("no-such-host.invalid").build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AddressPolicy.builder().deny("example.com/8").build()).isInstanceOf(IllegalArgumentException.class);
        assertThat((System.nanoTime() - t0) / 1_000_000L).as("no name lookup (ms)").isLessThan(500);
        AddressPolicy ok = AddressPolicy.builder().deny("10.0.0.0/8").deny("fc00::/7").allow("127.0.0.1").allow("::1").allow("127.0.0.0/8")
                .allow("::ffff:127.0.0.1").allow("169.254.0.0/16").build();
        assertThat(ok.extraDeniedRanges()).containsExactly("10.0.0.0/8", "fc00::/7");
        assertThat(ok.allowedRanges()).hasSize(5);
    }

    @Test
    void anIpv6PrefixOfAnIpv4MappedTextKeepsItsIpv6LengthAndZeroPrefixesAreAccepted() throws Exception {
        for (String ok : new String[] {"10.0.0.0/0", "10.0.0.0/32", "::/0", "::1/128", "::ffff:0:0/96", "0.0.0.0/0"}) {
            assertThatCode(() -> AddressPolicy.builder().allow(ok).build()).as(ok).doesNotThrowAnyException();
        }
        var allowMapped = new io.github.search5.hg4j.internal.remote.AddressGuard(AddressPolicy.builder().allow("::ffff:0:0/96").build());
        assertThatCode(() -> allowMapped.check("http", "127.0.0.1", 80, "/")).as("loopback is inside ::ffff:0:0/96").doesNotThrowAnyException();
        var denyMapped = new io.github.search5.hg4j.internal.remote.AddressGuard(AddressPolicy.builder().deny("::ffff:0:0/96").build());
        assertThatThrownBy(() -> denyMapped.check("http", "8.8.8.8", 80, "/")).as("every IPv4 address is inside ::ffff:0:0/96")
                .isInstanceOf(io.github.search5.hg4j.internal.remote.RemoteException.class);
        assertThatThrownBy(() -> AddressPolicy.builder().allow("::ffff:0:0/129").build()).isInstanceOf(IllegalArgumentException.class);
    }
}
