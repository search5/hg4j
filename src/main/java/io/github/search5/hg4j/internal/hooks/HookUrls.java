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
package io.github.search5.hg4j.internal.hooks;

import org.jspecify.annotations.Nullable;
import java.nio.charset.StandardCharsets;

/**
 * Builds the value of {@code HG_URL}.
 *
 * <p>For HTTP it is {@code remote:http:<address>:<user>}, with address and user percent-encoded each (UTF-8 bytes outside
 * {@code A-Z a-z 0-9 _ . - ~ /} become {@code %XX} in upper case). For SSH it is {@code remote:ssh:<first word of SSH_CLIENT>},
 * not encoded.
 */
public final class HookUrls {
    private HookUrls() {}

    /**
     * Returns the {@code HG_URL} of an HTTP request.
     *
     * @param clientAddress address of the client
     * @param user authenticated user, or {@code null} for none (encoded as empty)
     * @return the URL text
     */
    public static String http(String clientAddress, @Nullable String user) {
        return "remote:http:" + encode(clientAddress) + ":" + encode(user == null ? "" : user);
    }

    /**
     * Returns the {@code HG_URL} of an SSH request.
     *
     * @param sshClient value of {@code SSH_CLIENT} (the first word is the address); {@code null} or empty if unknown
     * @return the URL text
     */
    public static String ssh(@Nullable String sshClient) {
        String first = "";
        if (sshClient != null) {
            // as observed on Mercurial 7.2: everything before the first space, unchanged (line feeds and tabs stay; a leading space gives an empty value)
            int sp = sshClient.indexOf(' ');
            first = sp < 0 ? sshClient : sshClient.substring(0, sp);
        }
        return "remote:ssh:" + first;
    }

    private static String encode(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.'
                    || c == '-' || c == '~' || c == '/') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return out.toString();
    }
}
