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
package io.github.search5.hg4j;

import org.jspecify.annotations.Nullable;
import java.time.Duration;

/**
 * All size and time limits, held as an immutable value inside the environment.
 *
 * <p>Names follow "what is limited plus unit". Defaults are listed on each accessor. An accessor typed
 * {@code @Nullable Long} or {@code @Nullable Duration} returns {@code null} for "no limit" (or "follow the
 * configuration"); the builder input of the same name accepts {@code null} to go back to that state. Diff
 * limits are held by the diff command's {@code DiffLimits}, not here.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote Exceeding an input limit raises {@code HgLimitException} with kind {@code TOO_LARGE},
 *     {@code TOO_BIG}, {@code LIMIT_EXCEEDED} or {@code RESOURCE}, as stated per limit. Failing to obtain a
 *     request permit is answered by the server (HTTP 503, SSH {@code abort: server busy}); no exception is raised.
 * @apiNote The connect timeout, read timeout and the concurrent request counts have no fixed target value;
 *     the defaults are starting points to be tuned by measurement.
 */
public abstract class HgLimits {

    HgLimits() {}

    /**
     * Returns a builder initialised with the default values.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new HgLimitsImpl.BuilderImpl();
    }

    // ---- LFS and transfer ----

    /**
     * Returns the largest LFS batch request body.
     *
     * @return the limit in bytes; default 32 MiB
     */
    public abstract long lfsBatchBodyMaxBytes();

    /**
     * Returns the largest size of an LFS object {@code PUT} and of a {@code putlfile} upload.
     *
     * @apiNote The default keeps a small request from filling the disk.
     * @return the limit in bytes; default 8 GiB; {@code null} means no limit
     */
    public abstract @Nullable Long uploadObjectMaxBytes();

    /**
     * Returns the largest remote response collected in memory.
     *
     * @return the limit in bytes; default 64 MiB
     */
    public abstract long remoteResponseBufferMaxBytes();

    /**
     * Returns the largest total number of bytes received from a remote.
     *
     * @apiNote {@code PullCommand.setMaxReceiveBytes} overrides this per command.
     * @apiNote One counter per pull covers everything received: response bodies, a clone bundle download, and LFS and
     *     largefile object downloads, including those fetched over a separate connection. Exceeding it raises
     *     {@code LIMIT_EXCEEDED}.
     * @return the limit in bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long receiveMaxBytes();

    /**
     * Returns the connect timeout for remote connections.
     *
     * @return the timeout; default 30 seconds
     */
    public abstract Duration connectTimeout();

    /**
     * Returns the read timeout for remote connections.
     *
     * @return the timeout; default 60 seconds
     */
    public abstract Duration readTimeout();

    /**
     * Returns the default deadline for one whole remote operation (pull, object download).
     *
     * @apiNote Used only when the command has no {@code setTimeout}. It stops a remote that sends data
     *     slowly, but more often than the read timeout, from holding a thread and a lock forever.
     * @return the deadline; default 24 hours; {@code null} means none
     */
    public abstract @Nullable Duration remoteTimeout();

    // ---- push receiving ----

    /**
     * Returns the largest push body.
     *
     * @return the limit in bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long pushBodyMaxBytes();

    /**
     * Returns the largest total size of the {@code obsmarkers} parts of one request, counting duplicates.
     *
     * <p>Applies to a server that has evolution exchange switched on and to library pull and unbundle. The request is refused
     * the moment the bytes read exceed the value.
     *
     * @return the limit in bytes; default {@code 64 MiB}; {@code null} means no limit
     */
    public abstract @Nullable Long maxObsMarkerBytes();

    /**
     * Returns the largest number of obsolescence markers one request may read, counting markers that are stored already.
     *
     * @return the limit; default {@code 1,000,000}; {@code null} means no limit
     */
    public abstract @Nullable Long maxObsMarkerRecords();

    /**
     * Returns the largest number of heads and lines in one answer of the topic commands {@code branchmaptns} and {@code tns_heads}.
     *
     * @return the limit; default {@code 100,000}; {@code null} means no limit
     */
    public abstract @Nullable Long maxTopicEntries();

    /**
     * Returns the largest size of a push body after decompression.
     *
     * <p>The request is rejected the moment the decompressed bytes read exceed the value; exactly the value
     * is allowed.
     *
     * @apiNote Applies to push receiving (HTTP, and {@code unbundle} over SSH). It is not applied to pull or
     *     local apply; there the total received is limited by {@link #receiveMaxBytes()}. The rejection is
     *     the server's length-limit-exceeded reply and the repository is left unchanged. The default stops
     *     a compression bomb from filling the disk.
     * @return the limit in bytes; default 32 GiB; {@code null} means no limit
     */
    public abstract @Nullable Long inflatedMaxBytes();

    /**
     * Returns the largest size of one revision in a received changegroup.
     *
     * <p>The request is rejected if the bytes of the delta pieces of one revision exceed the value; exactly
     * the value is allowed.
     *
     * @apiNote Applies to push receiving. It measures the pieces as sent, not the length of the resulting
     *     revision text.
     * @return the limit in bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long revisionMaxBytes();

    // ---- bundle read length fields ----

    /**
     * Returns the largest bundle part header.
     *
     * @return the limit in bytes; default 512 KiB
     */
    public abstract long partHeaderMaxBytes();

    /**
     * Returns the largest bundle stream parameter block.
     *
     * @return the limit in bytes; default 64 KiB
     */
    public abstract long streamParamMaxBytes();

    /**
     * Returns the largest file name chunk in a bundle.
     *
     * @return the limit in bytes; default 64 KiB
     */
    public abstract long fileNameChunkMaxBytes();

    /**
     * Returns the largest payload of one bundle part that is collected in memory (for example
     * {@code replycaps}, {@code pushvars}, {@code check:*}, {@code bookmarks}, {@code phase-heads},
     * {@code pushkey}, {@code output}).
     *
     * @apiNote Applies to every bundle read: push receiving, pull and local apply. Exceeding it rejects the
     *     bundle with kind {@code LIMIT_EXCEEDED}; exactly the value is allowed.
     * @return the limit in bytes; default 16 MiB
     */
    public abstract long memoryPartMaxBytes();

    /**
     * Returns the largest total of parts collected in memory.
     *
     * @return the limit in bytes; default 64 MiB
     */
    public abstract long memoryPartsTotalMaxBytes();

    /**
     * Returns the largest number of parts in one bundle. Unknown and interleaved parts are counted.
     *
     * @apiNote Exceeding it rejects the bundle with kind {@code LIMIT_EXCEEDED}; exactly the value is allowed.
     * @return the limit; default 100,000
     */
    public abstract int partCountMax();

    // ---- writing, merging, requests ----

    /**
     * Returns the largest {@code .hgtags} line.
     *
     * @apiNote When reading, a line longer than the value (without the line break) is skipped, not
     *     collected; exactly the value is read. When creating a tag, a name whose line
     *     ({@code <40-digit node> <name>} plus a line break) would exceed the value is rejected with
     *     {@code HgRejectedException} of kind {@code TAGNAME}. The tag list of the read command
     *     ({@code tags}) is not limited by this.
     * @return the limit in bytes; default 1 MiB
     */
    public abstract long hgtagsLineMaxBytes();

    /**
     * Returns the largest size of the biggest of the three inputs of a line merge. The sizes are not added.
     *
     * @apiNote Raising it is outside what the library guarantees.
     * @return the limit in bytes; default 128 MiB
     */
    public abstract long mergeFileMaxBytes();

    /**
     * Returns the largest line count of the longest of the three inputs of a line merge.
     *
     * <p>A line is a piece ending in a line break; a final piece without one also counts. The byte limit
     * cannot prevent heap exhaustion for text with extremely short lines (for example 4-byte lines give
     * 32 million lines in 128 MiB), so this limit exists separately: the heap of a line merge grows with both
     * the text size and the line count.
     *
     * @apiNote Exceeding it raises {@code HgLimitException} with kind {@code TOO_LARGE} (exactly the value
     *     is allowed) and the repository is unchanged. It is not applied to text that does not go to a line
     *     merge (binary content with NUL, identical content, a change on one side only). Raising it is
     *     outside what the library guarantees. Only positive values are accepted.
     * @return the limit in lines; default 8,388,608 (8 Mi lines, that is 128 MiB of 16-byte lines)
     */
    public abstract long mergeFileMaxLines();

    /**
     * Returns the largest number of items one successor or predecessor lookup may return: the number of markers, of
     * immediate and transitive changesets, and of changesets across all final successor sets.
     *
     * @return the limit; default 10,000. A call can lower it with {@code setLimit}. Exceeding it raises
     *     {@code HgLimitException} with kind {@code RESOURCE}; no partial result is returned
     */
    public abstract int maxSuccessorResults();

    /**
     * Returns the largest number of nodes one successor or predecessor lookup may visit while following markers, counting
     * nodes that are hidden or not in the repository (so a long chain of invisible nodes cannot use unbounded time).
     *
     * @return the limit; default 1,000,000. Exceeding it raises {@code HgLimitException} with kind {@code RESOURCE}, even
     *     when the result would be empty
     */
    public abstract int maxSuccessorVisits();

    /**
     * Returns the largest total of request arguments.
     *
     * @return the limit in bytes; default 32 MiB
     */
    public abstract long requestArgumentMaxBytes();

    /**
     * Returns the largest number of SSH arguments.
     *
     * @return the limit; default 100,000
     */
    public abstract int sshArgumentCountMax();

    /**
     * Returns how long to wait for the repository lock.
     *
     * <p>The effective wait is {@code min(ui.timeout, lockTimeout)}, so an application can only shorten it.
     * {@code 0} means do not wait and is allowed; only negative values are rejected. Waiting forever is
     * obtained only through a negative {@code ui.timeout} in the configuration.
     *
     * @apiNote When the lock wait limit passes, {@code HgRepositoryException} with kind {@code LOCKED} is
     *     raised. If the command's deadline ({@code setTimeout}) passes while waiting,
     *     {@code HgCancelledException} with kind {@code TIMEOUT} is raised instead.
     * @return the wait; default {@code null}, which follows only the configuration {@code ui.timeout}
     *     (600 seconds)
     */
    public abstract @Nullable Duration lockTimeout();

    /**
     * Returns the largest total size of a batch reply.
     *
     * @apiNote Exceeding it makes the server treat that request as failed and stop executing commands; no
     *     exception reaches the application. In a batch that contains writes, the result of a pushkey that
     *     already ran is kept.
     * @return the limit in bytes; default 32 MiB
     */
    public abstract long batchResponseMaxBytes();

    /**
     * Returns the largest sum of object bytes hashed for one LFS batch request (server LFS endpoint).
     *
     * @apiNote A well-behaved client may ask about several GiB at once, hence no default limit. With a value
     *     set, an object that would take the sum of bytes read to verify SHA-256 over the value is answered
     *     with its own {@code error} (code 429, "The batch verification limit was exceeded") while the whole
     *     response stays 200. A missing object and a repeated oid in the same batch cost nothing. Only
     *     positive values are accepted.
     * @return the limit in bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long lfsBatchVerifyMaxBytes();

    /**
     * Returns the largest content returned by convenience methods that return a {@code byte[]}.
     *
     * @apiNote Exceeding it raises {@code HgLimitException} with kind {@code TOO_LARGE}.
     * @return the limit in bytes; default 64 MiB
     */
    public abstract long catInMemoryMaxBytes();

    /**
     * Returns the largest file size annotate reads line text from.
     *
     * @apiNote The default equals {@code DiffLimits.sideMaxBytes}. Exceeding it raises
     *     {@code HgLimitException} with kind {@code RESOURCE}.
     * @return the limit in bytes; default 32 MiB
     */
    public abstract long annotateFileMaxBytes();

    /**
     * Returns the largest number of lines in a file annotate reads.
     *
     * @apiNote The default equals {@code DiffLimits.sideMaxLines}. Exceeding it raises
     *     {@code HgLimitException} with kind {@code RESOURCE}.
     * @return the limit in lines; default 1,250,000
     */
    public abstract long annotateFileMaxLines();

    // ---- concurrent request permits ----

    /**
     * Returns the number of read requests a server object handles at once. Writes are counted by the two
     * limits below.
     *
     * @apiNote While zstd-compressed input is decompressed, each stream may keep up to 128 MiB of off-heap
     *     memory (the window size limit). The total on the push side is limited by
     *     {@link #maxConcurrentWriteRequests()}.
     * @return the number of permits; default 32
     */
    public abstract int maxConcurrentRequests();

    /**
     * Returns the number of applying write requests handled at once ({@code unbundle}, {@code pushkey},
     * and a {@code batch} that contains writes). Requests waiting for the repository lock are counted.
     *
     * @apiNote The memory bound of one request is the memory part total
     *     ({@link #memoryPartsTotalMaxBytes()}) plus up to 128 MiB of off-heap memory for zstd
     *     decompression.
     * @return the number of permits; default 16
     */
    public abstract int maxConcurrentWriteRequests();

    /**
     * Returns the number of object upload requests handled at once ({@code putlfile}, LFS object
     * {@code PUT}).
     *
     * @apiNote Objects are streamed, so memory per request is small, and one push may upload several
     *     objects at the same time.
     * @return the number of permits; default 64
     */
    public abstract int maxConcurrentUploadRequests();

    /**
     * Returns the share of each of the read, write and upload limits that anonymous requests (no remote
     * user, or an empty one) may use.
     *
     * @apiNote The share is taken inside each of the three pools, and an anonymous request also needs a permit of
     *     the pool itself. A share larger than a pool is cut to that pool's size. Pool sizes and the share must be
     *     positive; the builder rejects other values with {@code IllegalArgumentException}.
     * @return the number of permits; default 8
     */
    public abstract int maxConcurrentAnonymousRequests();

    /**
     * Returns how long a request waits for a permit.
     *
     * @apiNote When it passes, an HTTP request gets 503 with {@code Retry-After: 1} and an SSH connection is
     *     refused with {@code abort: server busy} (no exception is raised).
     * @return the wait; default 2 seconds
     */
    public abstract Duration requestGateWait();

    /**
     * Builder for {@link HgLimits}. Values not set keep the defaults documented on the accessors.
     *
     * @apiNote The builder is mutable and not thread safe; every setter returns the same builder.
     *     {@code build()} throws {@link IllegalArgumentException} for a value that is zero or negative. The
     *     exception is {@code lockTimeout}, which allows 0 and rejects only negative values. Each
     *     {@code build()} result is independent.
     */
    public interface Builder {
        /**
         * Sets the value returned by {@link HgLimits#lfsBatchBodyMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder lfsBatchBodyMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#uploadObjectMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder uploadObjectMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#remoteResponseBufferMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder remoteResponseBufferMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#receiveMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder receiveMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#connectTimeout()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder connectTimeout(Duration v);

        /**
         * Sets the value returned by {@link HgLimits#readTimeout()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder readTimeout(Duration v);

        /**
         * Sets the value returned by {@link HgLimits#remoteTimeout()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder remoteTimeout(@Nullable Duration v);

        /**
         * Sets the value returned by {@link HgLimits#pushBodyMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder pushBodyMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#maxObsMarkerBytes()}.
         *
         * @param v the value, or {@code null} for no limit; zero or negative values are refused
         * @return this builder
         */
        Builder maxObsMarkerBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#maxObsMarkerRecords()}.
         *
         * @param v the value, or {@code null} for no limit; zero or negative values are refused
         * @return this builder
         */
        Builder maxObsMarkerRecords(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#maxTopicEntries()}.
         *
         * @param v the value, or {@code null} for no limit; zero or negative values are refused
         * @return this builder
         */
        Builder maxTopicEntries(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#inflatedMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder inflatedMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#revisionMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder revisionMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#partHeaderMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder partHeaderMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#streamParamMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder streamParamMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#fileNameChunkMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder fileNameChunkMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#memoryPartMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder memoryPartMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#memoryPartsTotalMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder memoryPartsTotalMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#partCountMax()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder partCountMax(int v);

        /**
         * Sets the value returned by {@link HgLimits#hgtagsLineMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder hgtagsLineMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#mergeFileMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder mergeFileMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#mergeFileMaxLines()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder mergeFileMaxLines(long v);

        /**
         * Sets the value returned by {@link HgLimits#maxSuccessorResults()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxSuccessorResults(int v);

        /**
         * Sets the value returned by {@link HgLimits#maxSuccessorVisits()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxSuccessorVisits(int v);

        /**
         * Sets the value returned by {@link HgLimits#requestArgumentMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder requestArgumentMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#sshArgumentCountMax()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder sshArgumentCountMax(int v);

        /**
         * Sets the value returned by {@link HgLimits#lockTimeout()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder lockTimeout(@Nullable Duration v);

        /**
         * Sets the value returned by {@link HgLimits#batchResponseMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder batchResponseMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#lfsBatchVerifyMaxBytes()}.
         *
         * @param v the value, or {@code null} to remove the setting; see the accessor for meaning and default
         * @return this builder
         */
        Builder lfsBatchVerifyMaxBytes(@Nullable Long v);

        /**
         * Sets the value returned by {@link HgLimits#catInMemoryMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder catInMemoryMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#annotateFileMaxBytes()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder annotateFileMaxBytes(long v);

        /**
         * Sets the value returned by {@link HgLimits#annotateFileMaxLines()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder annotateFileMaxLines(long v);

        /**
         * Sets the value returned by {@link HgLimits#maxConcurrentRequests()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxConcurrentRequests(int v);

        /**
         * Sets the value returned by {@link HgLimits#maxConcurrentWriteRequests()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxConcurrentWriteRequests(int v);

        /**
         * Sets the value returned by {@link HgLimits#maxConcurrentUploadRequests()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxConcurrentUploadRequests(int v);

        /**
         * Sets the value returned by {@link HgLimits#maxConcurrentAnonymousRequests()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder maxConcurrentAnonymousRequests(int v);

        /**
         * Sets the value returned by {@link HgLimits#requestGateWait()}.
         *
         * @param v the value; see the accessor for meaning and default
         * @return this builder
         */
        Builder requestGateWait(Duration v);

        /**
         * Creates the limits.
         *
         * @return a new immutable value
         * @throws IllegalArgumentException if a number is out of range
         */
        HgLimits build();
    }
}
