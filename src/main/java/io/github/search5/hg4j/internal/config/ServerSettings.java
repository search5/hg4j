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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Typed accessors with defaults for the settings that influence server behavior.
 *
 * @apiNote A value of the wrong type is never silently replaced by the default: the accessor throws a
 *     {@link RepoFormatException} of kind {@code CONFIG}, and the request that reads that key fails with a
 *     {@code config error: ...} message. Settings of features that this library does not implement ({@code server.view},
 *     most {@code experimental.*} keys) are not read. Not thread safe beyond the thread safety of the wrapped {@link ConfigSet},
 *     which is not modified after loading.
 */
public final class ServerSettings {
    /** Values of {@code server.concurrent-push-mode}. */
    public enum ConcurrentPushMode {
        /** {@code check-related}, the default: concurrent pushes touching unrelated heads are accepted. */
        CHECK_RELATED,
        /** Any other value: the heads must be exactly those the client saw. */
        STRICT }

    private final ConfigSet c;

    /**
     * Wraps a loaded configuration.
     *
     * @param config the settings to read; must not change afterwards
     */
    public ServerSettings(ConfigSet config) {
        this.c = config;
    }

    // ---- [server] ----

    /**
     * Reads {@code server.uncompressed}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean uncompressed() throws RepoFormatException {
        return bool("server", "uncompressed", true);
    }

    /**
     * Reads {@code server.uncompressedallowsecret}.
     *
     * @return the value; false when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean uncompressedAllowSecret() throws RepoFormatException {
        return bool("server", "uncompressedallowsecret", false);
    }

    /**
     * Reads {@code server.preferuncompressed}.
     *
     * @return the value; false when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean preferUncompressed() throws RepoFormatException {
        return bool("server", "preferuncompressed", false);
    }

    /**
     * Reads {@code server.bundle2.stream}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean bundle2Stream() throws RepoFormatException {
        return bool("server", "bundle2.stream", true);
    }

    /**
     * Reads {@code server.maxhttpheaderlen}.
     *
     * @return the value; 1024 when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public long maxHttpHeaderLen() throws RepoFormatException {
        return num("server", "maxhttpheaderlen", 1024);
    }

    /**
     * Reads the compression engine names configured in {@code server.compressionengines}.
     *
     * @return the names in configured order without duplicates; empty when not set (the caller then uses its default)
     * @throws RepoFormatException with kind {@code CONFIG} and the message
     *     {@code invalid compression engine defined in server.compressionengines: <name>} for an unknown name
     * @apiNote Only {@code zstd}, {@code zlib}, {@code bz2} and {@code none} are valid, case sensitive; the advertised name
     *     {@code bzip2} is an error as a setting value. Mercurial 7.2 fails the requests that read the value in the same way.
     */
    public List<String> compressionEngines() throws RepoFormatException {
        List<String> out = new java.util.ArrayList<>();
        for (String name : list("server", "compressionengines")) {
            if (!CONFIG_ENGINES.contains(name)) {
                throw new RepoFormatException(HgErrorKind.CONFIG,
                        "invalid compression engine defined in server.compressionengines: " + name);
            }
            if (!out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    private static final java.util.Set<String> CONFIG_ENGINES = java.util.Set.of("zstd", "zlib", "bz2", "none");

    /**
     * Reads {@code server.zliblevel}.
     *
     * @return -1 (default) or 0 to 9
     * @throws RepoFormatException with kind {@code CONFIG} when the value is not an integer or is out of range
     * @apiNote Mercurial 7.2 fails only when it starts compressing; this library fails when the value is read.
     */
    public long zlibLevel() throws RepoFormatException {
        long v = num("server", "zliblevel", -1);
        if (v < -1 || v > 9) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "server.zliblevel is out of range -1..9 ('" + v + "')");
        }
        return v;
    }

    /**
     * Reads {@code server.zstdlevel}.
     *
     * @return the level, at most 22 (default 3); 0 and negative values are accepted, as in Mercurial 7.2
     * @throws RepoFormatException with kind {@code CONFIG} when the value is not an integer or exceeds 22
     */
    public long zstdLevel() throws RepoFormatException {
        long v = num("server", "zstdlevel", 3);
        if (v > 22) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "server.zstdlevel is out of range (at most 22) ('" + v + "')");
        }
        return v;
    }

    /**
     * Reads {@code server.concurrent-push-mode}.
     *
     * @return {@code CHECK_RELATED} when unset or {@code check-related}; {@code STRICT} for every other value
     * @apiNote An unknown, upper-case or empty value is not an error: Mercurial 7.2 then simply omits the
     *     {@code checkheads=related} advertisement, which is the same as strict, and so does this library.
     */
    public ConcurrentPushMode concurrentPushMode() {
        String v = c.get("server", "concurrent-push-mode");
        return v == null || v.equals("check-related") ? ConcurrentPushMode.CHECK_RELATED : ConcurrentPushMode.STRICT;
    }

    /**
     * Reads {@code server.disablefullbundle}.
     *
     * @return the value; false when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean disableFullBundle() throws RepoFormatException {
        return bool("server", "disablefullbundle", false);
    }

    /**
     * Reads {@code server.bundle1}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean bundle1() throws RepoFormatException {
        return bool("server", "bundle1", true);
    }

    /**
     * Reads {@code server.bundle1.push}.
     *
     * @return the value; the value of {@code server.bundle1} when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean bundle1Push() throws RepoFormatException {
        return boolOr("server", "bundle1.push", bundle1());
    }

    /**
     * Reads {@code server.bundle1.pull}.
     *
     * @return the value; the value of {@code server.bundle1} when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean bundle1Pull() throws RepoFormatException {
        return boolOr("server", "bundle1.pull", bundle1());
    }

    /**
     * Tells whether receiving or sending the old bundle1 format is allowed.
     *
     * @param push true for the push direction, false for pull
     * @param generalDelta whether the repository uses generaldelta
     * @return true when bundle1 is allowed in that direction
     * @throws RepoFormatException with kind {@code CONFIG} when one of the six keys is not a boolean
     * @implNote Precedence, as observed on Mercurial 7.2 in both directions: start with {@code bundle1} (default true); for a
     *     generaldelta repository override with {@code bundle1gd} if set; override with {@code bundle1.push} or
     *     {@code bundle1.pull} of the direction if set; for a generaldelta repository finally override with
     *     {@code bundle1gd.push} or {@code bundle1gd.pull} if set. Hence {@code bundle1=false} with {@code bundle1.pull=true}
     *     still allows pulling. A repository without generaldelta never looks at the {@code gd} keys.
     */
    public boolean acceptsLegacyBundle(boolean push, boolean generalDelta) throws RepoFormatException {
        boolean v = bundle1();
        if (generalDelta && c.get("server", "bundle1gd") != null) {
            v = bool("server", "bundle1gd", v);
        }
        String dir = push ? "push" : "pull";
        if (c.get("server", "bundle1." + dir) != null) {
            v = bool("server", "bundle1." + dir, v);
        }
        if (generalDelta && c.get("server", "bundle1gd." + dir) != null) {
            v = bool("server", "bundle1gd." + dir, v);
        }
        return v;
    }

    /**
     * Reads {@code server.bookmarks-pushkey-compat}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean bookmarksPushkeyCompat() throws RepoFormatException {
        return bool("server", "bookmarks-pushkey-compat", true);
    }

    // ---- other sections ----

    /**
     * Reads {@code phases.publish}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean phasesPublish() throws RepoFormatException {
        return bool("phases", "publish", true);
    }

    /**
     * Reads {@code phases.new-commit}.
     *
     * @return {@code public}, {@code draft} (default) or {@code secret}
     * @throws RepoFormatException with kind {@code CONFIG} for any other value
     */
    public String phasesNewCommit() throws RepoFormatException {
        String v = c.get("phases", "new-commit");
        if (v == null) {
            return "draft";
        }
        if (v.equals("public") || v.equals("draft") || v.equals("secret")) {
            return v;
        }
        throw new RepoFormatException(HgErrorKind.CONFIG,
                "phases.new-commit is not one of public, draft, secret ('" + v + "')");
    }

    /**
     * Reads {@code push.pushvars.server}.
     *
     * @return the value; false when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean pushvarsServer() throws RepoFormatException {
        return bool("push", "pushvars.server", false);
    }

    /**
     * Reads {@code ui.timeout}, the lock wait in seconds.
     *
     * @return the value; 600 when not set; a negative value means no limit
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public long uiTimeout() throws RepoFormatException {
        return num("ui", "timeout", 600);
    }

    /**
     * Computes the lock wait in milliseconds as {@code min(ui.timeout, lockTimeout)}.
     *
     * @param lockTimeout the application's {@code HgLimits.lockTimeout}, or {@code null} for none
     * @return the wait in milliseconds; negative (-1) when both limits are unbounded
     * @throws RepoFormatException with kind {@code CONFIG} when {@code ui.timeout} is not an integer
     * @implNote A negative setting means unbounded, so only the application limit applies. Transactions, recover and
     *     rollback all take their wait from this value, which keeps the wait policy in one place.
     */
    public long lockWaitMillis(java.time.@Nullable Duration lockTimeout) throws RepoFormatException {
        long cfg = uiTimeout();
        long cfgMs = cfg < 0 ? -1 : cfg * 1000;
        if (lockTimeout == null) {
            return cfgMs;
        }
        long app = lockTimeout.toMillis();
        return cfgMs < 0 ? app : Math.min(cfgMs, app);
    }

    /**
     * Reads {@code ui.timeout.warn}.
     *
     * @return the value in seconds; 0 when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public long uiTimeoutWarn() throws RepoFormatException {
        return num("ui", "timeout.warn", 0);
    }

    /**
     * Reads {@code ui.rollback}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean uiRollback() throws RepoFormatException {
        return bool("ui", "rollback", true);
    }

    /**
     * Reads {@code ui.username}.
     *
     * @return the value, or {@code null} when not set
     */
    public @Nullable String uiUsername() {
        return c.get("ui", "username");
    }

    /**
     * Reads {@code ui.large-file-limit}.
     *
     * @return the limit in bytes; -1 when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value is not a byte quantity
     */
    public long uiLargeFileLimit() throws RepoFormatException {
        String v = c.get("ui", "large-file-limit");
        return v == null ? -1 : ConfigValues.parseByteSize("ui", "large-file-limit", v);
    }

    /**
     * Reads {@code ui.archivemeta}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean uiArchiveMeta() throws RepoFormatException {
        return bool("ui", "archivemeta", true);
    }

    /**
     * Reads {@code censor.policy}.
     *
     * @return {@code ignore} when the value is exactly {@code ignore}, otherwise {@code abort} (also when not set)
     * @apiNote Any other value, such as {@code warn}, {@code bogus} or {@code IGNORE}, is not an error: it behaves as
     *     {@code abort}, as in Mercurial 7.2 (observed). The comparison is case-sensitive.
     */
    public String censorPolicy() {
        return "ignore".equals(c.get("censor", "policy")) ? "ignore" : "abort";
    }

    /**
     * Reads {@code experimental.lfs.disableusercache}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value is not a boolean
     * @apiNote The default is true on the server; Mercurial 7.2 defaults to false.
     */
    public boolean lfsDisableUserCache() throws RepoFormatException {
        return bool("experimental", "lfs.disableusercache", true);
    }

    /**
     * Reads {@code experimental.lfs.serve}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean lfsServe() throws RepoFormatException {
        return bool("experimental", "lfs.serve", true);
    }

    /**
     * Reads {@code largefiles.minsize}.
     *
     * @return the threshold in MiB; 10 when not set; an empty value is 0
     * @throws RepoFormatException with kind {@code CONFIG} when the value is not a number
     * @apiNote A fractional value is allowed. Only plain decimal text is accepted; Mercurial 7.2 also accepts a sign, an
     *     exponent, underscores, a trailing dot, {@code inf} and {@code nan} (observed with {@code hg add}).
     */
    public double largefilesMinSizeMiB() throws RepoFormatException {
        String v = c.get("largefiles", "minsize");
        if (v == null) {
            return 10;
        }
        try {
            return io.github.search5.hg4j.internal.lfs.LargefileRules.parseMinSize(v);
        } catch (IllegalArgumentException e) {
            throw new RepoFormatException(HgErrorKind.CONFIG, e.getMessage());
        }
    }

    /**
     * Reads {@code web.cache}.
     *
     * @return the value; true when not set
     * @throws RepoFormatException with kind {@code CONFIG} when the value has the wrong type
     */
    public boolean webCache() throws RepoFormatException {
        return bool("web", "cache", true);
    }

    // ---- helpers ----

    private boolean bool(String section, String name, boolean dflt) throws RepoFormatException {
        return boolOr(section, name, dflt);
    }

    private boolean boolOr(String section, String name, boolean dflt) throws RepoFormatException {
        String v = c.get(section, name);
        return v == null ? dflt : ConfigValues.parseBool(section, name, v);
    }

    private long num(String section, String name, long dflt) throws RepoFormatException {
        String v = c.get(section, name);
        return v == null ? dflt : ConfigValues.parseInt(section, name, v);
    }

    private List<String> list(String section, String name) {
        String v = c.get(section, name);
        return v == null ? List.of() : ConfigValues.parseList(v);
    }
}
