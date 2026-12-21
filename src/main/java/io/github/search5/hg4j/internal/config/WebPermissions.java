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
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Decides whether an HTTP request is permitted by the {@code [web]} settings.
 *
 * <p>A request is either a read (every other command) or a write ({@code pushkey}, {@code unbundle}, or a {@code batch}
 * that contains one of them). The user is the name that the front end authenticated and passed on, or {@code null}.
 *
 * @apiNote The SSH server does not read {@code [web]}. The hyphenated names {@code allow-read}, {@code deny-read} and
 *     {@code deny-push} are not read either, as if they were not set, which is what Mercurial 7.2 does; {@code allow-push} and
 *     {@code allow-pull} are read.
 * @implNote The checks run in a fixed order and the first one that fails decides: read denial lists, then {@code allow-pull}
 *     for reads, or for writes the {@code POST} requirement, {@code push_ssl}, and the push lists. The status codes and bodies
 *     are those of the {@link Denial}s below.
 */
public final class WebPermissions {
    private static final String READ_DENIED = "0\nread not authorized\n";
    private static final String PUSH_DENIED = "0\npush not authorized\n";

    private WebPermissions() {}

    /** The kind of request. */
    public enum Kind {
        /** Every command other than the write commands. */
        READ,
        /** {@code pushkey}, {@code unbundle}, or a {@code batch} containing one of them. */
        WRITE }

    /**
     * A refusal response.
     *
     * @param status the HTTP status code (401, 403 or 405)
     * @param body the response body, text that starts with {@code 0\n}
     */
    public record Denial(int status, String body) {}

    /**
     * Classifies a request by its command name.
     *
     * @param cmd the command name
     * @param batchCmds the {@code cmds} argument of {@code batch} ({@code name args;name args...}); {@code null} for other commands
     * @return {@code WRITE} for {@code pushkey}, {@code unbundle} and a batch that contains one of them, else {@code READ}
     */
    public static Kind kindOf(String cmd, @Nullable String batchCmds) {
        if (isWriteCommand(cmd)) {
            return Kind.WRITE;
        }
        if ("batch".equals(cmd) && batchCmds != null) {
            for (String one : batchCmds.split(";")) {
                String name = one.strip();
                int sp = name.indexOf(' ');
                if (isWriteCommand(sp < 0 ? name : name.substring(0, sp))) {
                    return Kind.WRITE;
                }
            }
        }
        return Kind.READ;
    }

    private static boolean isWriteCommand(String cmd) {
        return "pushkey".equals(cmd) || "unbundle".equals(cmd);
    }

    /**
     * Applies all checks in order; the first refusal is the answer.
     *
     * @param config the effective configuration
     * @param method the HTTP method
     * @param kind the request kind
     * @param user the authenticated user, or {@code null} for an anonymous request
     * @param tls whether the connection is secured by TLS
     * @return the refusal, or {@code null} when the request is allowed
     * @throws RepoFormatException with kind {@code CONFIG} when a boolean setting is malformed
     * @apiNote A write must use {@code POST} (405 otherwise). An anonymous user is refused whenever a deny list is set and
     *     whenever an allow list is set without {@code *}.
     */
    public static @Nullable Denial check(ConfigSet config, String method, Kind kind, @Nullable String user, boolean tls)
            throws RepoFormatException {
        Denial d = checkRead(config, user);
        if (d != null) {
            return d;
        }
        if (kind == Kind.READ) {
            return checkPull(config);
        }
        if (!"POST".equals(method)) {
            return new Denial(405, "0\npush requires POST request\n");
        }
        d = checkSsl(config, tls);
        return d != null ? d : checkPush(config, user);
    }

    /**
     * Applies {@code deny_read} and {@code allow_read}, which come first for every request.
     *
     * @param config the effective configuration
     * @param user the authenticated user, or {@code null}
     * @return a 401 refusal, or {@code null}
     */
    public static @Nullable Denial checkRead(ConfigSet config, @Nullable String user) {
        List<String> denyRead = list(config, "deny_read");
        if (!denyRead.isEmpty() && (user == null || denyRead.contains("*") || denyRead.contains(user))) {
            return new Denial(401, READ_DENIED);
        }
        List<String> allowRead = list(config, "allow_read");
        if (!allowRead.isEmpty() && !isStar(allowRead) && (user == null || !allowRead.contains(user))) {
            return new Denial(401, READ_DENIED);
        }
        return null;
    }

    /**
     * Applies {@code allow-pull} (alias {@code allowpull}, default true) to a read request.
     *
     * @param config the effective configuration
     * @return a 401 refusal, or {@code null}
     * @throws RepoFormatException with kind {@code CONFIG} when the setting is not a boolean
     */
    public static @Nullable Denial checkPull(ConfigSet config) throws RepoFormatException {
        return allowPull(config) ? null : new Denial(401, "0\npull not authorized\n");
    }

    /**
     * Applies {@code push_ssl} (default true) to a write request: a connection without TLS is refused.
     *
     * @param config the effective configuration
     * @param tls whether the connection is secured by TLS
     * @return a 403 refusal, or {@code null}
     * @throws RepoFormatException with kind {@code CONFIG} when the setting is not a boolean
     */
    public static @Nullable Denial checkSsl(ConfigSet config, boolean tls) throws RepoFormatException {
        return !tls && bool(config, "push_ssl", true) ? new Denial(403, "0\nssl required\n") : null;
    }

    /**
     * Applies {@code deny_push} and {@code allow-push} (alias {@code allow_push}) to a write request.
     *
     * @param config the effective configuration
     * @param user the authenticated user, or {@code null}
     * @return a 401 refusal, or {@code null}
     * @apiNote Pushing is denied by default: an empty or missing allow list refuses every user.
     */
    public static @Nullable Denial checkPush(ConfigSet config, @Nullable String user) {
        List<String> denyPush = list(config, "deny_push");
        if (!denyPush.isEmpty() && (user == null || denyPush.contains("*") || denyPush.contains(user))) {
            return new Denial(401, PUSH_DENIED);
        }
        List<String> allowPush = allowPushList(config);
        if (allowPush.isEmpty() || (!isStar(allowPush) && (user == null || !allowPush.contains(user)))) {
            return new Denial(401, PUSH_DENIED);
        }
        return null;
    }

    /** Uses {@code allow-push} when it is set, otherwise {@code allow_push}. */
    private static List<String> allowPushList(ConfigSet config) {
        return list(config, config.get("web", "allow-push") != null ? "allow-push" : "allow_push");
    }

    /** Uses {@code allow-pull} when it is set, otherwise {@code allowpull}; default true. */
    private static boolean allowPull(ConfigSet config) throws RepoFormatException {
        return bool(config, config.get("web", "allow-pull") != null ? "allow-pull" : "allowpull", true);
    }

    private static boolean isStar(List<String> l) {
        return l.size() == 1 && "*".equals(l.get(0));
    }

    private static List<String> list(ConfigSet config, String name) {
        String v = config.get("web", name);
        return v == null ? List.of() : ConfigValues.parseList(v);
    }

    private static boolean bool(ConfigSet config, String name, boolean dflt) throws RepoFormatException {
        String v = config.get("web", name);
        return v == null ? dflt : ConfigValues.parseBool("web", name, v);
    }
}
