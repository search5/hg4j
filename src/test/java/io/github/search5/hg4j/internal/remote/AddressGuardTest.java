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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.ConnectionTarget;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pre-connection address checks (S08 R-30, R-30a): the default rejection table, application-supplied allowances, rejected ranges, and the checker itself. */
class AddressGuardTest {
    private static AddressGuard defaults() {
        return new AddressGuard(AddressPolicy.defaults());
    }

    private static void denied(AddressGuard g, String host) {
        assertThatThrownBy(() -> g.check("http", host, 80, "/")).as(host).isInstanceOf(RemoteException.class)
                .satisfies(e -> assertThat(((RemoteException) e).kind()).isEqualTo(HgErrorKind.ADDRESS_REJECTED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.255.255.254", "::1", "0:0:0:0:0:0:0:1", "fe80::1", "fe80::1%eth0", "169.254.169.254",
            "169.254.170.2", "0.0.0.0", "::", "::ffff:127.0.0.1", "::ffff:7f00:1", "::ffff:169.254.169.254", "::127.0.0.1",
            "64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe", "2002:7f00:1::", "2002:a9fe:a9fe::1", "fd00:ec2::254", "fd20:ce::254",
            "100.100.100.200", "::ffff:0:127.0.0.1", "64:ff9b:1:7f00:0:100::"})
    void defaultDenyTable(String host) {
        denied(defaults(), host);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.1", "2130706433", "0x7f.0.0.1", "0177.0.0.1", "%31%32%37.0.0.1", "0x7f000001", "1.2.3", "01.2.3.4",
            "127.0.0.01"})
    void numericFormsAreRefusedEvenWhenLoopbackIsAllowed(String host) {
        AddressGuard g = new AddressGuard(AddressPolicy.builder().allow("127.0.0.1").allow("127.0.0.0/8").build());
        denied(g, host);
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "LOCALHOST", "localhost.", "Localhost."})
    void loopbackNamesAreRefused(String host) {
        denied(defaults(), host);
    }

    @Test
    void unresolvableNamesAreRefused() {
        denied(defaults(), "no-such-host.invalid");
    }

    @Test
    void intranetAndPublicAddressesAreNotDeniedByDefault() throws Exception {
        for (String h : new String[] {"10.1.2.3", "172.16.0.1", "192.168.1.1", "100.64.0.1", "fc00::1", "93.184.216.34", "2606:2800:220:1::1"}) {
            ConnectionTarget t = defaults().check("https", h, 443, "/r");
            assertThat(t.address().getAddress()).isNotEmpty();
            assertThat(t.port()).isEqualTo(443);
            assertThat(t.scheme()).isEqualTo("https");
        }
    }

    @Test
    void applicationAllowListPermitsOnlyWhatItNames() throws Exception {
        AddressGuard g = new AddressGuard(AddressPolicy.builder().allow("127.0.0.1").allow("169.254.0.0/16").build());
        assertThat(g.check("http", "127.0.0.1", 80, "/").address().getHostAddress()).isEqualTo("127.0.0.1");
        assertThat(g.check("http", "169.254.169.254", 80, "/")).isNotNull();
        denied(g, "127.0.0.2");
        denied(g, "::1");
        denied(g, "0.0.0.0");
    }

    @Test
    void extraDeniedRangesAreAddedToTheDefaults() throws Exception {
        AddressGuard g = new AddressGuard(AddressPolicy.builder().deny("10.0.0.0/8").deny("fc00::/7").build());
        denied(g, "10.9.9.9");
        denied(g, "fd12::1");
        assertThat(g.check("http", "192.168.0.1", 80, "/")).isNotNull();
    }

    @Test
    void checkerCanRefuseAndSeesTheConnectionTarget() throws Exception {
        List<ConnectionTarget> seen = new ArrayList<>();
        AddressGuard g = new AddressGuard(AddressPolicy.builder().checker(t -> {
            seen.add(t);
            return t.port() != 9999;
        }).build());
        assertThat(g.check("http", "93.184.216.34", 80, "/x")).isNotNull();
        denied(new AddressGuard(AddressPolicy.builder().checker(t -> false).build()), "93.184.216.34");
        assertThatThrownBy(() -> g.check("https", "93.184.216.34", 9999, "/x")).isInstanceOf(RemoteException.class);
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).host()).isEqualTo("93.184.216.34");
        assertThat(seen.get(0).path()).isEqualTo("/x");
    }
}
