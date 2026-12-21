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
import io.github.search5.hg4j.internal.exchange.Bundle2Caps;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Computes the capability advertisement from the configuration and the repository state.
 *
 * <p>The result is the union of what Mercurial 7.x releases advertise, minus the features that this library does not
 * implement: {@code exp-narrow-1}, {@code httppostargs}, {@code obsmarkers=}, {@code stream=...v3-exp}, {@code changegroup=...04}
 * and a {@code bundle2=} that settings switch off. These are never advertised, even when a setting asks for them.
 */
public final class ServerCapabilities {
    /** Format requirements that the receiver of a stream clone needs in order to read the files. */
    private static final Set<String> STREAM_FORMATS = Set.of("revlogv1", "generaldelta", "sparserevlog",
            "revlog-compression-zstd", "exp-compression-zstd", "lfs", "largefiles", "delta-info-revlog", "bookmarksinstore");
    private static final List<String> DEFAULT_ENGINES = List.of("zstd", "zlib");
    private static final Set<String> KNOWN_ENGINES = Set.of("zstd", "zlib", "bzip2", "none");

    private ServerCapabilities() {}

    /** The transport on which the capabilities are advertised. */
    public enum Transport {
        /** HTTP: advertises {@code httpheader}, {@code httpmediatype} and {@code compression}. */
        HTTP,
        /** SSH: advertises {@code protocaps}. */
        SSH }

    /**
     * Returns the capability words.
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport the capabilities are advertised on
     * @return the words sorted bytewise
     * @throws RepoFormatException with kind {@code CONFIG} when a setting that the advertisement reads is malformed
     * @implNote {@code stream} or {@code streamreqs=} is offered only when uncompressed clones are allowed and the repository has
     *     no obsolescence markers and no internal or archived changesets; a secret changeset additionally requires
     *     {@code server.uncompressedallowsecret}. {@code lfs}, {@code largefiles} and {@code clonebundles} follow the
     *     enabled extensions and the repository requirements.
     */
    public static List<String> words(ConfigSet config, RepoFacts facts, Transport transport) throws RepoFormatException {
        return words(config, facts, transport, false);
    }

    /**
     * Returns the capability words, optionally advertising evolution exchange ({@code obsmarkers=V0,V1} inside {@code bundle2=}).
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport
     * @param evolution whether the application switched evolution exchange on
     * @return the words sorted bytewise
     * @throws RepoFormatException with kind {@code CONFIG} when a setting that the advertisement reads is malformed
     */
    public static List<String> words(ConfigSet config, RepoFacts facts, Transport transport, boolean evolution)
            throws RepoFormatException {
        return words(config, facts, transport, evolution, false);
    }

    /**
     * Returns the capability words, optionally advertising evolution exchange and the topic list commands.
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport
     * @param evolution whether the application switched evolution exchange on
     * @param topics whether the application switched topic support on: adds {@code topics}, {@code topics-namespaces},
     *     {@code ext-topics-tns-heads} and {@code ext-topics-publish=none|all} (by {@code phases.publish})
     * @return the words sorted bytewise
     * @throws RepoFormatException with kind {@code CONFIG} when a setting that the advertisement reads is malformed
     */
    public static List<String> words(ConfigSet config, RepoFacts facts, Transport transport, boolean evolution, boolean topics)
            throws RepoFormatException {
        ServerSettings s = new ServerSettings(config);
        Extensions.State ext = Extensions.resolve(config);
        Set<String> w = new TreeSet<>(Set.of("batch", "branchmap", "changegroupsubset", "getbundle", "known", "lookup",
                "pushkey", "unbundlehash", "unbundle=HG10GZ,HG10BZ,HG10UN"));
        boolean streamAllowed = s.uncompressed() && !facts.hasObsMarkers() && !facts.hasInternalOrArchived();
        w.add("bundle2=" + quote(Bundle2Caps.encode(bundle2(s, streamAllowed, evolution))));
        if (streamAllowed && (!facts.hasSecret() || s.uncompressedAllowSecret())) {
            List<String> reqs = new ArrayList<>(new TreeSet<>(facts.requires()));
            reqs.retainAll(STREAM_FORMATS);
            w.add(reqs.equals(List.of("revlogv1")) ? "stream" : "streamreqs=" + String.join(",", reqs));
        }
        if (s.preferUncompressed()) {
            w.add("stream-preferred");
        }
        if (transport == Transport.HTTP) {
            w.add("httpheader=" + s.maxHttpHeaderLen());
            w.add("httpmediatype=0.1rx,0.1tx,0.2tx");
            w.add("compression=" + String.join(",", engines(s.compressionEngines())));
        } else {
            w.add("protocaps");
        }
        if (ext.isEnabled("clonebundles") && facts.cloneBundlesManifest()) {
            w.add("clonebundles");
            w.add("clonebundles_manifest");
        }
        if (topics) {
            w.add("topics");
            w.add("topics-namespaces");
            w.add("ext-topics-tns-heads");
            w.add("ext-topics-publish=" + (s.phasesPublish() ? "all" : "none"));
        }
        boolean lfsRequired = facts.requires().contains("lfs");
        if (ext.isEnabled("lfs") || lfsRequired) {
            w.add("lfs");
        }
        if (lfsRequired) {
            w.add("lfs-serve");
        }
        if (ext.isEnabled("largefiles") || facts.requires().contains("largefiles")) {
            w.add("largefiles=serve");
        }
        return List.copyOf(w);
    }

    /**
     * Returns the capability words joined by single spaces.
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport the capabilities are advertised on
     * @return the advertisement body
     * @throws RepoFormatException with kind {@code CONFIG} when a setting that the advertisement reads is malformed
     */
    public static String body(ConfigSet config, RepoFacts facts, Transport transport) throws RepoFormatException {
        return body(config, facts, transport, false);
    }

    /**
     * Returns the capability words joined by single spaces, with evolution exchange when asked.
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport
     * @param evolution whether evolution exchange is on
     * @return the advertisement body
     * @throws RepoFormatException with kind {@code CONFIG} when a setting is malformed
     */
    public static String body(ConfigSet config, RepoFacts facts, Transport transport, boolean evolution) throws RepoFormatException {
        return String.join(" ", words(config, facts, transport, evolution));
    }

    /**
     * Returns the capability words joined by single spaces, with evolution exchange and topic commands when asked.
     *
     * @param config the effective configuration
     * @param facts the repository state
     * @param transport the transport
     * @param evolution whether evolution exchange is on
     * @param topics whether topic support is on
     * @return the advertisement body
     * @throws RepoFormatException with kind {@code CONFIG} when a setting is malformed
     */
    public static String body(ConfigSet config, RepoFacts facts, Transport transport, boolean evolution, boolean topics)
            throws RepoFormatException {
        return String.join(" ", words(config, facts, transport, evolution, topics));
    }

    /**
     * The capabilities inside {@code bundle2=}.
     *
     * @implNote Only the choice of what to advertise is made here; the encoding (key order, value quoting) is done in one place,
     *     {@link Bundle2Caps#encode}.
     */
    private static Map<String, List<String>> bundle2(ServerSettings s, boolean streamAllowed, boolean evolution) throws RepoFormatException {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("HG20", List.of());
        m.put("bookmarks", List.of());
        m.put("changegroup", List.of("01", "02", "03"));
        if (s.concurrentPushMode() == ServerSettings.ConcurrentPushMode.CHECK_RELATED) {
            m.put("checkheads", List.of("related"));
        }
        m.put("delta-compression", List.of("none", "zlib", "zstd"));
        m.put("digests", List.of("md5", "sha1", "sha512"));
        m.put("error", List.of("abort", "unsupportedcontent", "pushraced", "pushkey"));
        m.put("hgtagsfnodes", List.of());
        m.put("listkeys", List.of());
        if (evolution) {
            m.put("obsmarkers", List.of("V0", "V1"));
        }
        m.put("phases", List.of("heads"));
        m.put("pushkey", List.of());
        m.put("remote-changegroup", List.of("http", "https"));
        if (streamAllowed && s.bundle2Stream()) {
            m.put("stream", List.of("v2"));
        }
        return m;
    }

    /** Percent-quotes everything except ASCII letters, digits and {@code _.-~} as {@code %XX} with upper-case hex. */
    private static String quote(String text) {
        return new String(io.github.search5.hg4j.internal.exchange.UrlQuote.quote(
                text.getBytes(StandardCharsets.ISO_8859_1), false), StandardCharsets.US_ASCII);
    }

    /**
     * Resolves {@code server.compressionengines}.
     *
     * @param configured the configured names in order
     * @return the known engines in configured order without duplicates ({@code bz2} is read as {@code bzip2}); the default
     *     {@code zstd, zlib} when none is left
     */
    public static List<String> engines(List<String> configured) {
        List<String> out = new ArrayList<>();
        for (String name : configured) {
            String n = "bz2".equals(name) ? "bzip2" : name;
            if (KNOWN_ENGINES.contains(n) && !out.contains(n)) {
                out.add(n);
            }
        }
        return out.isEmpty() ? DEFAULT_ENGINES : out;
    }
}
