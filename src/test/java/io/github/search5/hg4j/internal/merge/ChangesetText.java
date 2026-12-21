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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Diagnostics: compares the reference changeset text with ours as a whole and, on a difference, shows both with newlines replaced by the characters {@code \n}, joined together. */
final class ChangesetText {
    private ChangesetText() {}

    static void diff(StringBuilder sb, RepoState st, int rev, Map<?, ?> n) throws Exception {
        String want = new String(S13Golden.b64(n.get("text")), StandardCharsets.ISO_8859_1);
        var d = st.changelog().read(rev);
        String got = new String(io.github.search5.hg4j.internal.format.ChangesetCodec.serialize(d), StandardCharsets.ISO_8859_1);
        if (!want.equals(got)) {
            sb.append(" 글:").append(got.replace("\n", "\\n")).append("!=").append(want.replace("\n", "\\n"));
        }
    }
}
