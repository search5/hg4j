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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.query.TopicHeads;
import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The topic list commands {@code branchmaptns} and {@code tns_heads}, offered only when the application
 * switched topic support on.
 */
final class TopicCommands {
    private TopicCommands() {}

    /** Text of the refusal when the sum of heads and lines passes the limit. */
    private static final String TOO_MANY = "too many topic entries";

    /**
     * {@code branchmaptns}: one line per group, {@code <name> <head>...}, without a final newline.
     *
     * @param s the served view
     * @param max {@code HgLimits.maxTopicEntries}, or {@code null} for none
     */
    static byte[] branchmaptns(Served s, @Nullable Long max) throws IOException {
        TopicHeads.Data d = TopicHeads.of(s.st);
        List<TopicHeads.Group> groups;
        try {
            groups = TopicHeads.groups(d, s.st.phases(), max == null ? 0 : max);
        } catch (TopicHeads.LimitExceeded e) {
            throw new Refusal(TOO_MANY);
        }
        StringBuilder sb = new StringBuilder();
        for (TopicHeads.Group g : groups) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(TopicHeads.encodeName(g.branch()));
            if (g.topic() != null) {
                sb.append("//").append(TopicHeads.encodeName(g.topic()));
            }
            for (int r : g.heads()) {
                sb.append(' ').append(Served.hex(s.cl.node(r)));
            }
        }
        return Served.ascii(sb.toString());
    }

    /**
     * {@code tns_heads}: the same answer as {@code heads} when the argument is {@code *} (sent as hexadecimal text); anything
     * else is refused.
     *
     * @param s the served view
     * @param arg the {@code namespaces} argument, or {@code null} when missing
     * @param max {@code HgLimits.maxTopicEntries}, or {@code null} for none
     */
    static byte[] tnsHeads(Served s, byte @Nullable [] arg, @Nullable Long max) throws IOException {
        if (arg == null || !isStar(arg)) {
            throw new Refusal("tns_heads takes only *");
        }
        List<Integer> heads = s.heads();
        if (max != null && heads.size() + 1L > max) {
            throw new Refusal(TOO_MANY);
        }
        return SearchCommands.lheads(s);
    }

    private static boolean isStar(byte[] arg) {
        return arg.length == 2 && arg[0] == '2' && (arg[1] == 'a' || arg[1] == 'A');
    }
}
