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
package io.github.search5.hg4j.transport;

import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Policy for remote addresses: the default rejected ranges plus the application's rejections, allowances, checker
 * and the switch for local sources. It is set on the environment ({@code HgEnvironment.Builder.addressPolicy}).
 *
 * <p><b>Rejected by default</b> (even if the application configures nothing): loopback ({@code 127.0.0.0/8},
 * {@code ::1}); link local ({@code 169.254.0.0/16}, which includes cloud metadata, and {@code fe80::/10});
 * unspecified (the whole {@code 0.0.0.0/8} range and {@code ::}); IPv6 notations that embed IPv4 (mapped, compatible, NAT64, 6to4,
 * translated are judged by the embedded IPv4); known metadata addresses ({@code fd00:ec2::254},
 * {@code fd20:ce::254}, {@code 100.100.100.200}). Internal networks such as {@code 10/8} are not rejected by
 * default; the application decides.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote Security: the decision uses the <b>resolved address bytes</b>, not text. If a name resolves to several
 *     addresses, it is rejected when any one of them is a rejected address. Plain http connects to the checked IP
 *     literal, so the name is not resolved again. For https the name is kept and the JDK resolves it again; the
 *     certificate name check protects that connection, and behind a proxy the proxy resolves the name. The policy applies to <b>every connection</b> the operation makes (the
 *     first address, each redirect, clone bundles, LFS batch and objects, largefiles, and the SSH host).
 * @apiNote A violation raises {@code HgAddressRejectedException} (kind {@code ADDRESS_REJECTED}) and the repository is
 *     unchanged. A rejection while fetching LFS or largefile objects does not cancel the pull; that object is recorded as
 *     not fetched with reason {@code ADDRESS_REJECTED}.
 * @apiNote Local paths, {@code file:} and bundle files are not subject to this check; the {@link #allowLocalSources()}
 *     switch decides them.
 */
public abstract class AddressPolicy {

    /** Restricts subclassing to this library. */
    AddressPolicy() {}

    /**
     * Returns the policy to which the application added nothing: only the default rejected ranges, no checker,
     * and local sources refused.
     *
     * @return the default policy
     */
    public static AddressPolicy defaults() {
        return AddressPolicyImpl.DEFAULTS;
    }

    /**
     * Returns a builder starting from the default policy.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new AddressPolicyImpl.BuilderImpl();
    }

    /**
     * Returns the rejected ranges added by the application, for example internal networks that are not rejected
     * by default.
     *
     * @return CIDR texts; empty if none
     */
    public abstract List<String> extraDeniedRanges();

    /**
     * Returns the addresses or ranges to allow among the default rejected ones (for example an internal mirror, or
     * tests). They apply to every connection of the operation in the same way.
     *
     * @return address or CIDR texts; empty if none
     */
    public abstract List<String> allowedRanges();

    /**
     * Returns the optional checker.
     *
     * @return the checker, or {@code null} if none
     */
    public abstract @Nullable AddressChecker checker();

    /**
     * Tells whether a local path is allowed as the source of a remote fetch (pull and fetching objects again).
     *
     * @apiNote The default {@code false} is the safe setting: only http, https and ssh are accepted, and a path,
     *     {@code file:} and {@code path:} are refused. Fork is a separate operation and is not affected by this
     *     switch.
     * @return the setting; default {@code false}
     */
    public abstract boolean allowLocalSources();

    /**
     * Builder for {@link AddressPolicy}.
     *
     * @apiNote {@code build()} throws {@link IllegalArgumentException} for a malformed address or CIDR text. The
     *     check is literal only: a host name is rejected and no name is ever resolved while building.
     */
    public interface Builder {
        /**
         * Adds a rejected range.
         *
         * @param cidr the range as CIDR text
         * @return this builder
         */
        Builder deny(String cidr);

        /**
         * Adds an address or range to allow among the default rejected ones.
         *
         * @param addressOrCidr an address or a CIDR text
         * @return this builder
         */
        Builder allow(String addressOrCidr);

        /**
         * Sets the checker; if called several times, the last one wins.
         *
         * @param checker the checker
         * @return this builder
         */
        Builder checker(AddressChecker checker);

        /**
         * Sets whether local path sources are allowed.
         *
         * @param allow {@code true} to allow; the default is {@code false}
         * @return this builder
         */
        Builder allowLocalSources(boolean allow);

        /**
         * Creates the policy.
         *
         * @return a new immutable policy
         */
        AddressPolicy build();
    }
}
