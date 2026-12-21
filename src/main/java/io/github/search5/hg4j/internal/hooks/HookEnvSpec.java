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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Table of the {@code HG_*} variables each hook type receives, for the three origins of an operation.
 *
 * <p>The variables common to all hooks ({@code HG_HOOKTYPE}, {@code HG_HOOKNAME}) are left out of the table. A name in
 * parentheses is not always present for that operation. {@code HG_BUNDLE2} is present only for requests received as bundle2,
 * so it is always optional, whatever the origin.
 *
 * @implNote A table cell is a space-separated list of names without the {@code HG_} prefix; {@code -} means the hook type
 *     does not occur for that origin.
 */
public final class HookEnvSpec {
    /** Origin of an operation: wire push/pull, the {@code pushkey} command, or a library call. */
    public enum Origin {
        /** A push or pull received over the wire protocol. */
        WIRE,
        /** The {@code pushkey} command. */
        PUSHKEY_COMMAND,
        /** A call of the library API. */
        LIBRARY
    }

    private record Column(Set<String> required, Set<String> optional) {}

    private static final Map<String, Map<Origin, Column>> TABLE = new HashMap<>();

    static {
        row("pretxnopen", "TXNID TXNNAME", "TXNID TXNNAME", "TXNID TXNNAME");
        row("prechangegroup", "BUNDLE2 SOURCE TXNID TXNNAME URL", "-", "SOURCE TXNID TXNNAME URL (BUNDLE2)");
        row("pretxnchangegroup", "BUNDLE2 NODE NODE_LAST PENDING SOURCE TXNID TXNNAME URL", "-",
                "NODE NODE_LAST PENDING SOURCE TXNID TXNNAME URL (BUNDLE2)");
        row("prepushkey", "BUNDLE2 KEY NAMESPACE NEW OLD PUSHKEYCOMPAT SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NODE) (NODE_LAST) (PENDING) (PHASES_MOVED)",
                "KEY NAMESPACE NEW OLD", "-");
        row("pretxnclose-bookmark", "BOOKMARK BOOKMARK_MOVED BUNDLE2 NODE OLDNODE PENDING SOURCE TXNID TXNNAME URL (NODE_LAST) (PHASES_MOVED)",
                "BOOKMARK BOOKMARK_MOVED NODE OLDNODE PENDING TXNID TXNNAME",
                "BOOKMARK BOOKMARK_MOVED NODE OLDNODE PENDING TXNID TXNNAME (NODE_LAST) (PHASES_MOVED) (SOURCE) (URL)");
        row("pretxnclose-phase", "BUNDLE2 NODE OLDPHASE PENDING PHASE SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NODE_LAST) (PHASES_MOVED)",
                "NODE OLDPHASE PENDING PHASE PHASES_MOVED TXNID TXNNAME",
                "NODE OLDPHASE PENDING PHASE PHASES_MOVED TXNID TXNNAME (BOOKMARK_MOVED) (BUNDLE2) (NODE_LAST) (SOURCE) (URL)");
        row("pretxnclose", "BUNDLE2 SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NEW_OBSMARKERS) (NODE) (NODE_LAST) (PENDING) (PHASES_MOVED)",
                "TXNID TXNNAME (BOOKMARK_MOVED) (PENDING) (PHASES_MOVED)",
                "PENDING TXNID TXNNAME (BOOKMARK_MOVED) (BUNDLE2) (NODE) (NODE_LAST) (PHASES_MOVED) (SOURCE) (URL)");
        row("txnabort", "BUNDLE2 SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NODE) (NODE_LAST)",
                "BOOKMARK_MOVED TXNID TXNNAME",
                "TXNID TXNNAME (BOOKMARK_MOVED) (BUNDLE2) (NODE) (NODE_LAST) (PHASES_MOVED) (SOURCE) (URL)");
        row("pushkey", "BUNDLE2 KEY NAMESPACE NEW OLD PUSHKEYCOMPAT SOURCE TXNID TXNNAME URL (NODE) (NODE_LAST) (PHASES_MOVED)",
                "KEY NAMESPACE NEW OLD RET", "-");
        row("txnclose-bookmark", "BOOKMARK BOOKMARK_MOVED BUNDLE2 NODE OLDNODE SOURCE TXNID TXNNAME URL (NODE_LAST) (PHASES_MOVED)",
                "BOOKMARK BOOKMARK_MOVED NODE OLDNODE TXNID TXNNAME",
                "BOOKMARK BOOKMARK_MOVED NODE OLDNODE TXNID TXNNAME (NODE_LAST) (PHASES_MOVED) (SOURCE) (URL)");
        row("txnclose-phase", "BUNDLE2 NODE OLDPHASE PHASE SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NODE_LAST) (PHASES_MOVED)",
                "NODE OLDPHASE PHASE PHASES_MOVED TXNID TXNNAME",
                "NODE OLDPHASE PHASE PHASES_MOVED TXNID TXNNAME (BOOKMARK_MOVED) (BUNDLE2) (NODE_LAST) (SOURCE) (URL)");
        row("txnclose", "BUNDLE2 SOURCE TXNID TXNNAME URL (BOOKMARK_MOVED) (NEW_OBSMARKERS) (NODE) (NODE_LAST) (PHASES_MOVED)",
                "TXNID TXNNAME (BOOKMARK_MOVED) (PHASES_MOVED)",
                "TXNID TXNNAME (BOOKMARK_MOVED) (BUNDLE2) (NODE) (NODE_LAST) (PHASES_MOVED) (SOURCE) (URL)");
        row("changegroup", "BUNDLE2 NODE NODE_LAST SOURCE TXNID TXNNAME URL", "-", "NODE NODE_LAST SOURCE TXNID TXNNAME URL (BUNDLE2)");
        row("incoming", "BUNDLE2 NODE SOURCE TXNID TXNNAME URL", "-", "NODE SOURCE TXNID TXNNAME URL (BUNDLE2)");
        row("preoutgoing", "SOURCE", "-", "-");
        row("outgoing", "NODE SOURCE", "-", "-");
        row("prelistkeys", "NAMESPACE", "-", "-");
        row("listkeys", "NAMESPACE VALUES", "-", "-");
        row("prewlock", "", "", "");
        row("prelock", "", "", "");
        row("pretransmit-inline-clone-bundle", "CLONEBUNDLEPATH", "-", "-");
    }

    private HookEnvSpec() {}

    private static void row(String type, String wire, String pushkeyCommand, String library) {
        Map<Origin, Column> m = new HashMap<>();
        m.put(Origin.WIRE, column(wire));
        m.put(Origin.PUSHKEY_COMMAND, column(pushkeyCommand));
        m.put(Origin.LIBRARY, column(library));
        m.values().removeIf(c -> c == null);
        TABLE.put(type, m);
    }

    private static Column column(String text) {
        if (text.equals("-")) {
            return null;
        }
        Set<String> required = new HashSet<>();
        Set<String> optional = new HashSet<>();
        for (String t : text.split(" +")) {
            if (t.isEmpty()) {
                continue;
            }
            boolean opt = t.startsWith("(") || t.equals("BUNDLE2");
            String n = t.replace("(", "").replace(")", "");
            (opt ? optional : required).add(n);
        }
        return new Column(required, optional);
    }

    /**
     * Tells whether the variables that a hook of this type receives for this origin agree with the table: every required name is
     * present and no name is outside the required and optional ones.
     *
     * @param type hook type
     * @param origin origin of the operation
     * @param names variable names without the {@code HG_} prefix, common ones excluded
     * @return {@code true} if they agree with the table
     */
    public static boolean matches(String type, Origin origin, Set<String> names) {
        Column c = TABLE.getOrDefault(type, Map.of()).get(origin);
        if (c == null || !names.containsAll(c.required())) {
            return false;
        }
        for (String n : names) {
            if (!c.required().contains(n) && !c.optional().contains(n)) {
                return false;
            }
        }
        return true;
    }
}
