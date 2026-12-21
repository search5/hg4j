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

/**
 * Optional address checker supplied by the application. It is called <b>before</b> connecting, for every address to
 * be connected (the first address, redirects, clone bundles, LFS hrefs and every other connection of the
 * operation). It runs last, after the default rejections, the application's deny ranges and allow ranges, and can
 * still reject. When a host name resolves to several addresses, it is called once for each resolved address.
 *
 * @apiNote It may be called by several threads at once, so it must be thread safe and return quickly.
 */
@FunctionalInterface
public interface AddressChecker {

    /**
     * Decides whether this connection is allowed.
     *
     * @apiNote Returning {@code false} rejects with {@code HgAddressRejectedException}. If the checker throws, the
     *     connection is not made either, but the exception is not converted to an address rejection; it surfaces as an
     *     unexpected error of the command.
     * @param target the connection target, including the IP that will actually be used
     * @return {@code true} to allow
     */
    boolean permit(ConnectionTarget target);
}
