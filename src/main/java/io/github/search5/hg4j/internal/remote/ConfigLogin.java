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

import io.github.search5.hg4j.internal.config.ConfigLoader;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Finds HTTP credentials in the {@code [auth]} section of the configuration.
 *
 * @implNote The rules follow what Mercurial 7.2 was observed to do. A prefix without a scheme is a case-sensitive text prefix
 *     of {@code host[:port][/path]}, and the URL's scheme must be listed in the entry's {@code schemes} (space-separated
 *     words, default {@code https}). {@code *} has length 1 and also checks {@code schemes}. A prefix with a scheme matches
 *     only if scheme, host, and port are equal and the path is a prefix; {@code schemes} is not consulted. The longest prefix
 *     wins; on equal length the entry written first wins. An entry whose user name is empty is ignored, and so is an entry
 *     without a user name when the URL has none. An entry with an empty or missing password is not skipped: if it has the
 *     longest prefix it is chosen and the result is "no credentials" ({@code null}); the search does not fall back to a
 *     shorter entry. If the URL contains a user name, only entries with the same name, or without a name, apply (the URL's
 *     user and the entry's password are then used).
 */
final class ConfigLogin {
    private ConfigLogin() {}

    /** Finds credentials without expanding environment variables in the user name; see {@link #find(EffectiveConfig, RemoteUrl, Map)}. */
    static @Nullable Login find(EffectiveConfig config, RemoteUrl url) {
        return find(config, url, Map.of());
    }

    /**
     * Finds credentials for a URL.
     *
     * @param config effective configuration
     * @param url the remote URL
     * @param env environment variables used to expand {@code $X}, {@code ${X}}, and a leading {@code ~} in {@code username}
     *     (from {@code HgEnvironment.environmentVariables()}); an empty map disables expansion. Mercurial 7.2 expands only
     *     the user name, never the password.
     * @return the credentials, or {@code null} if none apply or the selected entry has no password
     */
    static @Nullable Login find(EffectiveConfig config, RemoteUrl url, Map<String, String> env) {
        var set = config.toConfigSet();
        Login best = null;
        int bestLen = 0;
        boolean https = url.scheme().equals("https");
        int defaultPort = https ? 443 : 80;
        String hostPort = url.host() + (url.port() == defaultPort ? "" : ":" + url.port());
        String target = hostPort + url.path();
        for (String key : set.names("auth")) {
            if (!key.endsWith(".prefix")) {
                continue;
            }
            String name = key.substring(0, key.length() - ".prefix".length());
            String prefix = set.get("auth", key);
            if (prefix == null) {
                continue;
            }
            int len;
            int sep = prefix.indexOf("://");
            if (sep >= 0) {
                if (!prefix.substring(0, sep).equals(url.scheme()) || !matchesWithScheme(prefix.substring(sep + 3), hostPort, url.path(),
                        defaultPort)) {
                    continue;
                }
                len = prefix.length();
            } else {
                String schemes = set.get("auth", name + ".schemes");
                List<String> allowed = schemes == null ? List.of("https") : List.of(schemes.strip().split("\\s+"));
                if (!allowed.contains(url.scheme())) {
                    continue;
                }
                if (prefix.equals("*")) {
                    len = 1;
                } else if (target.startsWith(prefix)) {
                    len = prefix.length();
                } else {
                    continue;
                }
            }
            String user = set.get("auth", name + ".username");
            // with no environment map nothing is expanded, and no account-home lookup is done when HOME is missing
            if (user != null && !env.isEmpty()) {
                user = ConfigLoader.expandValue(user, env);
            }
            String pw = set.get("auth", name + ".password");
            if ((user != null && user.isEmpty()) || len <= bestLen) {
                continue;
            }
            String use;
            if (url.user() != null) {
                if (user != null && !url.user().equals(user)) {
                    continue;
                }
                use = url.user();
            } else if (user == null) {
                continue;
            } else {
                use = user;
            }
            best = new Login(use, pw == null ? "" : pw); // chosen even with an empty password (as in Mercurial 7.2); mapped to null below
            bestLen = len;
        }
        return best == null || best.password().isEmpty() ? null : best;
    }

    /** Whether a scheme-less prefix {@code host[:port][/path]} has the URL's host and port and a path that is a prefix of the URL path. */
    private static boolean matchesWithScheme(String rest, String hostPort, String urlPath, int defaultPort) {
        int slash = rest.indexOf('/');
        String hp = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash);
        if (!hp.equals(hostPort) && !(hostPort.indexOf(':') < 0 && hp.equals(hostPort + ":" + defaultPort))) {
            return false;
        }
        return urlPath.startsWith(path);
    }
}
