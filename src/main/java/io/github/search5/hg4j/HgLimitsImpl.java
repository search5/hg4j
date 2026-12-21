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

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Immutable implementation of {@link HgLimits}; the defaults are documented on the accessors. */
final class HgLimitsImpl extends HgLimits {
    private final long lfsBatchBodyMaxBytes;
    private final @Nullable Long uploadObjectMaxBytes;
    private final long remoteResponseBufferMaxBytes;
    private final @Nullable Long receiveMaxBytes;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final @Nullable Long pushBodyMaxBytes;
    private final @Nullable Long maxObsMarkerBytes;
    private final @Nullable Long maxObsMarkerRecords;
    private final @Nullable Long maxTopicEntries;
    private final @Nullable Long inflatedMaxBytes;
    private final @Nullable Long revisionMaxBytes;
    private final long partHeaderMaxBytes;
    private final long streamParamMaxBytes;
    private final long fileNameChunkMaxBytes;
    private final long memoryPartMaxBytes;
    private final long memoryPartsTotalMaxBytes;
    private final int partCountMax;
    private final long hgtagsLineMaxBytes;
    private final long mergeFileMaxBytes;
    private final long mergeFileMaxLines;
    private final int maxSuccessorResults;
    private final int maxSuccessorVisits;
    private final long requestArgumentMaxBytes;
    private final int sshArgumentCountMax;
    private final @Nullable Duration lockTimeout;
    private final @Nullable Duration remoteTimeout;
    private final long batchResponseMaxBytes;
    private final @Nullable Long lfsBatchVerifyMaxBytes;
    private final long catInMemoryMaxBytes;
    private final long annotateFileMaxBytes;
    private final long annotateFileMaxLines;
    private final int maxConcurrentRequests;
    private final int maxConcurrentWriteRequests;
    private final int maxConcurrentUploadRequests;
    private final int maxConcurrentAnonymousRequests;
    private final Duration requestGateWait;

    private HgLimitsImpl(BuilderImpl b) {
        b.validate();
        this.lfsBatchVerifyMaxBytes = b.lfsBatchVerifyMaxBytes;
        this.lfsBatchBodyMaxBytes = b.lfsBatchBodyMaxBytes;
        this.uploadObjectMaxBytes = b.uploadObjectMaxBytes;
        this.remoteResponseBufferMaxBytes = b.remoteResponseBufferMaxBytes;
        this.receiveMaxBytes = b.receiveMaxBytes;
        this.connectTimeout = Objects.requireNonNull(b.connectTimeout);
        this.readTimeout = Objects.requireNonNull(b.readTimeout);
        this.pushBodyMaxBytes = b.pushBodyMaxBytes;
        this.maxObsMarkerBytes = b.maxObsMarkerBytes;
        this.maxObsMarkerRecords = b.maxObsMarkerRecords;
        this.maxTopicEntries = b.maxTopicEntries;
        this.inflatedMaxBytes = b.inflatedMaxBytes;
        this.revisionMaxBytes = b.revisionMaxBytes;
        this.partHeaderMaxBytes = b.partHeaderMaxBytes;
        this.streamParamMaxBytes = b.streamParamMaxBytes;
        this.fileNameChunkMaxBytes = b.fileNameChunkMaxBytes;
        this.memoryPartMaxBytes = b.memoryPartMaxBytes;
        this.memoryPartsTotalMaxBytes = b.memoryPartsTotalMaxBytes;
        this.partCountMax = b.partCountMax;
        this.hgtagsLineMaxBytes = b.hgtagsLineMaxBytes;
        this.mergeFileMaxBytes = b.mergeFileMaxBytes;
        this.mergeFileMaxLines = b.mergeFileMaxLines;
        this.maxSuccessorResults = b.maxSuccessorResults;
        this.maxSuccessorVisits = b.maxSuccessorVisits;
        this.requestArgumentMaxBytes = b.requestArgumentMaxBytes;
        this.sshArgumentCountMax = b.sshArgumentCountMax;
        this.lockTimeout = b.lockTimeout;
        this.remoteTimeout = b.remoteTimeout;
        this.batchResponseMaxBytes = b.batchResponseMaxBytes;
        this.catInMemoryMaxBytes = b.catInMemoryMaxBytes;
        this.annotateFileMaxBytes = b.annotateFileMaxBytes;
        this.annotateFileMaxLines = b.annotateFileMaxLines;
        this.maxConcurrentRequests = b.maxConcurrentRequests;
        this.maxConcurrentWriteRequests = b.maxConcurrentWriteRequests;
        this.maxConcurrentUploadRequests = b.maxConcurrentUploadRequests;
        this.maxConcurrentAnonymousRequests = b.maxConcurrentAnonymousRequests;
        this.requestGateWait = Objects.requireNonNull(b.requestGateWait);
    }

    @Override
    public long lfsBatchBodyMaxBytes() {
        return lfsBatchBodyMaxBytes;
    }

    @Override
    public @Nullable Long uploadObjectMaxBytes() {
        return uploadObjectMaxBytes;
    }

    @Override
    public long remoteResponseBufferMaxBytes() {
        return remoteResponseBufferMaxBytes;
    }

    @Override
    public @Nullable Long receiveMaxBytes() {
        return receiveMaxBytes;
    }

    @Override
    public Duration connectTimeout() {
        return connectTimeout;
    }

    @Override
    public Duration readTimeout() {
        return readTimeout;
    }

    @Override
    public @Nullable Long pushBodyMaxBytes() {
        return pushBodyMaxBytes;
    }

    @Override
    public @Nullable Long maxObsMarkerBytes() {
        return maxObsMarkerBytes;
    }

    @Override
    public @Nullable Long maxObsMarkerRecords() {
        return maxObsMarkerRecords;
    }

    @Override
    public @Nullable Long maxTopicEntries() {
        return maxTopicEntries;
    }

    @Override
    public @Nullable Long inflatedMaxBytes() {
        return inflatedMaxBytes;
    }

    @Override
    public @Nullable Long revisionMaxBytes() {
        return revisionMaxBytes;
    }

    @Override
    public long partHeaderMaxBytes() {
        return partHeaderMaxBytes;
    }

    @Override
    public long streamParamMaxBytes() {
        return streamParamMaxBytes;
    }

    @Override
    public long fileNameChunkMaxBytes() {
        return fileNameChunkMaxBytes;
    }

    @Override
    public long memoryPartMaxBytes() {
        return memoryPartMaxBytes;
    }

    @Override
    public long memoryPartsTotalMaxBytes() {
        return memoryPartsTotalMaxBytes;
    }

    @Override
    public int partCountMax() {
        return partCountMax;
    }

    @Override
    public long hgtagsLineMaxBytes() {
        return hgtagsLineMaxBytes;
    }

    @Override
    public long mergeFileMaxBytes() {
        return mergeFileMaxBytes;
    }

    @Override
    public long mergeFileMaxLines() {
        return mergeFileMaxLines;
    }

    @Override
    public int maxSuccessorResults() {
        return maxSuccessorResults;
    }

    @Override
    public int maxSuccessorVisits() {
        return maxSuccessorVisits;
    }

    @Override
    public long requestArgumentMaxBytes() {
        return requestArgumentMaxBytes;
    }

    @Override
    public int sshArgumentCountMax() {
        return sshArgumentCountMax;
    }

    @Override
    public @Nullable Duration remoteTimeout() {
        return remoteTimeout;
    }

    @Override
    public @Nullable Duration lockTimeout() {
        return lockTimeout;
    }

    @Override
    public @Nullable Long lfsBatchVerifyMaxBytes() {
        return lfsBatchVerifyMaxBytes;
    }

    @Override
    public long batchResponseMaxBytes() {
        return batchResponseMaxBytes;
    }

    @Override
    public long catInMemoryMaxBytes() {
        return catInMemoryMaxBytes;
    }

    @Override
    public long annotateFileMaxBytes() {
        return annotateFileMaxBytes;
    }

    @Override
    public long annotateFileMaxLines() {
        return annotateFileMaxLines;
    }

    @Override
    public int maxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    @Override
    public int maxConcurrentWriteRequests() {
        return maxConcurrentWriteRequests;
    }

    @Override
    public int maxConcurrentUploadRequests() {
        return maxConcurrentUploadRequests;
    }

    @Override
    public int maxConcurrentAnonymousRequests() {
        return maxConcurrentAnonymousRequests;
    }

    @Override
    public Duration requestGateWait() {
        return requestGateWait;
    }

    /** Mutable builder; repeated builds are independent. */
    static final class BuilderImpl implements Builder {
        long lfsBatchBodyMaxBytes = 32L << 20;
        @Nullable Long uploadObjectMaxBytes = 8L << 30;
        long remoteResponseBufferMaxBytes = 64L << 20;
        @Nullable Long receiveMaxBytes = null;
        Duration connectTimeout = Duration.ofSeconds(30);
        Duration readTimeout = Duration.ofSeconds(60);
        @Nullable Long pushBodyMaxBytes = null;
        @Nullable Long maxObsMarkerBytes = 64L << 20;
        @Nullable Long maxObsMarkerRecords = 1_000_000L;
        @Nullable Long maxTopicEntries = 100_000L;
        @Nullable Long inflatedMaxBytes = 32L << 30;
        @Nullable Long revisionMaxBytes = null;
        long partHeaderMaxBytes = 512L << 10;
        long streamParamMaxBytes = 64L << 10;
        long fileNameChunkMaxBytes = 64L << 10;
        long memoryPartMaxBytes = 16L << 20;
        long memoryPartsTotalMaxBytes = 64L << 20;
        int partCountMax = 100_000;
        long hgtagsLineMaxBytes = 1L << 20;
        long mergeFileMaxBytes = 128L << 20;
        long mergeFileMaxLines = 8L << 20;
        int maxSuccessorResults = 10_000;
        int maxSuccessorVisits = 1_000_000;
        long requestArgumentMaxBytes = 32L << 20;
        int sshArgumentCountMax = 100_000;
        @Nullable Duration lockTimeout = null;
        @Nullable Duration remoteTimeout = Duration.ofHours(24);
        long batchResponseMaxBytes = 32L << 20;
        @Nullable Long lfsBatchVerifyMaxBytes = null;
        long catInMemoryMaxBytes = 64L << 20;
        long annotateFileMaxBytes = 32L << 20;
        long annotateFileMaxLines = 1_250_000L;
        int maxConcurrentRequests = 32;
        int maxConcurrentWriteRequests = 16;
        int maxConcurrentUploadRequests = 64;
        int maxConcurrentAnonymousRequests = 8;
        Duration requestGateWait = Duration.ofSeconds(2);

        @Override
        public Builder lfsBatchBodyMaxBytes(long v) {
            this.lfsBatchBodyMaxBytes = v;
            return this;
        }

        @Override
        public Builder uploadObjectMaxBytes(@Nullable Long v) {
            this.uploadObjectMaxBytes = v;
            return this;
        }

        @Override
        public Builder remoteResponseBufferMaxBytes(long v) {
            this.remoteResponseBufferMaxBytes = v;
            return this;
        }

        @Override
        public Builder receiveMaxBytes(@Nullable Long v) {
            this.receiveMaxBytes = v;
            return this;
        }

        @Override
        public Builder connectTimeout(Duration v) {
            this.connectTimeout = v;
            return this;
        }

        @Override
        public Builder readTimeout(Duration v) {
            this.readTimeout = v;
            return this;
        }

        @Override
        public Builder pushBodyMaxBytes(@Nullable Long v) {
            this.pushBodyMaxBytes = v;
            return this;
        }

        @Override
        public Builder maxObsMarkerBytes(@Nullable Long v) {
            this.maxObsMarkerBytes = v;
            return this;
        }

        @Override
        public Builder maxObsMarkerRecords(@Nullable Long v) {
            this.maxObsMarkerRecords = v;
            return this;
        }

        @Override
        public Builder maxTopicEntries(@Nullable Long v) {
            this.maxTopicEntries = v;
            return this;
        }

        @Override
        public Builder inflatedMaxBytes(@Nullable Long v) {
            this.inflatedMaxBytes = v;
            return this;
        }

        @Override
        public Builder revisionMaxBytes(@Nullable Long v) {
            this.revisionMaxBytes = v;
            return this;
        }

        @Override
        public Builder partHeaderMaxBytes(long v) {
            this.partHeaderMaxBytes = v;
            return this;
        }

        @Override
        public Builder streamParamMaxBytes(long v) {
            this.streamParamMaxBytes = v;
            return this;
        }

        @Override
        public Builder fileNameChunkMaxBytes(long v) {
            this.fileNameChunkMaxBytes = v;
            return this;
        }

        @Override
        public Builder memoryPartMaxBytes(long v) {
            this.memoryPartMaxBytes = v;
            return this;
        }

        @Override
        public Builder memoryPartsTotalMaxBytes(long v) {
            this.memoryPartsTotalMaxBytes = v;
            return this;
        }

        @Override
        public Builder partCountMax(int v) {
            this.partCountMax = v;
            return this;
        }

        @Override
        public Builder hgtagsLineMaxBytes(long v) {
            this.hgtagsLineMaxBytes = v;
            return this;
        }

        @Override
        public Builder mergeFileMaxBytes(long v) {
            this.mergeFileMaxBytes = v;
            return this;
        }

        @Override
        public Builder mergeFileMaxLines(long v) {
            this.mergeFileMaxLines = v;
            return this;
        }

        @Override
        public Builder maxSuccessorResults(int v) {
            this.maxSuccessorResults = v;
            return this;
        }

        @Override
        public Builder maxSuccessorVisits(int v) {
            this.maxSuccessorVisits = v;
            return this;
        }

        @Override
        public Builder requestArgumentMaxBytes(long v) {
            this.requestArgumentMaxBytes = v;
            return this;
        }

        @Override
        public Builder sshArgumentCountMax(int v) {
            this.sshArgumentCountMax = v;
            return this;
        }

        @Override
        public Builder remoteTimeout(@Nullable Duration v) {
            this.remoteTimeout = v;
            return this;
        }

        @Override
        public Builder lockTimeout(@Nullable Duration v) {
            this.lockTimeout = v;
            return this;
        }

        @Override
        public Builder batchResponseMaxBytes(long v) {
            this.batchResponseMaxBytes = v;
            return this;
        }

        @Override
        public Builder catInMemoryMaxBytes(long v) {
            this.catInMemoryMaxBytes = v;
            return this;
        }

        @Override
        public Builder annotateFileMaxBytes(long v) {
            this.annotateFileMaxBytes = v;
            return this;
        }

        @Override
        public Builder annotateFileMaxLines(long v) {
            this.annotateFileMaxLines = v;
            return this;
        }

        @Override
        public Builder maxConcurrentWriteRequests(int v) {
            this.maxConcurrentWriteRequests = v;
            return this;
        }

        @Override
        public Builder maxConcurrentUploadRequests(int v) {
            this.maxConcurrentUploadRequests = v;
            return this;
        }

        @Override
        public Builder maxConcurrentRequests(int v) {
            this.maxConcurrentRequests = v;
            return this;
        }

        @Override
        public Builder maxConcurrentAnonymousRequests(int v) {
            this.maxConcurrentAnonymousRequests = v;
            return this;
        }

        @Override
        public Builder requestGateWait(Duration v) {
            this.requestGateWait = v;
            return this;
        }

        @Override
        public Builder lfsBatchVerifyMaxBytes(@Nullable Long v) {
            this.lfsBatchVerifyMaxBytes = v;
            return this;
        }

        /** Throws {@link IllegalArgumentException} for values that are zero or negative; {@code lockTimeout} allows 0 and rejects only negative values. */
        void validate() {
            positive("lfsBatchBodyMaxBytes", lfsBatchBodyMaxBytes);
            positive("uploadObjectMaxBytes", uploadObjectMaxBytes);
            positive("remoteResponseBufferMaxBytes", remoteResponseBufferMaxBytes);
            positive("receiveMaxBytes", receiveMaxBytes);
            positive("connectTimeout", Objects.requireNonNull(connectTimeout));
            positive("readTimeout", Objects.requireNonNull(readTimeout));
            positive("pushBodyMaxBytes", pushBodyMaxBytes);
            positive("maxObsMarkerBytes", maxObsMarkerBytes);
            positive("maxObsMarkerRecords", maxObsMarkerRecords);
            positive("maxTopicEntries", maxTopicEntries);
            positive("inflatedMaxBytes", inflatedMaxBytes);
            positive("revisionMaxBytes", revisionMaxBytes);
            positive("partHeaderMaxBytes", partHeaderMaxBytes);
            positive("streamParamMaxBytes", streamParamMaxBytes);
            positive("fileNameChunkMaxBytes", fileNameChunkMaxBytes);
            positive("memoryPartMaxBytes", memoryPartMaxBytes);
            positive("memoryPartsTotalMaxBytes", memoryPartsTotalMaxBytes);
            positive("partCountMax", partCountMax);
            positive("hgtagsLineMaxBytes", hgtagsLineMaxBytes);
            positive("mergeFileMaxBytes", mergeFileMaxBytes);
            positive("mergeFileMaxLines", mergeFileMaxLines);
            positive("maxSuccessorResults", maxSuccessorResults);
            positive("maxSuccessorVisits", maxSuccessorVisits);
            positive("requestArgumentMaxBytes", requestArgumentMaxBytes);
            positive("sshArgumentCountMax", sshArgumentCountMax);
            if (remoteTimeout != null && (remoteTimeout.isZero() || remoteTimeout.isNegative())) {
                throw new IllegalArgumentException("remoteTimeout must be positive");
            }
            if (lockTimeout != null && lockTimeout.isNegative()) {
                throw new IllegalArgumentException("lockTimeout must not be negative");
            }
            positive("batchResponseMaxBytes", batchResponseMaxBytes);
            positive("lfsBatchVerifyMaxBytes", lfsBatchVerifyMaxBytes);
            positive("catInMemoryMaxBytes", catInMemoryMaxBytes);
            positive("annotateFileMaxBytes", annotateFileMaxBytes);
            positive("annotateFileMaxLines", annotateFileMaxLines);
            positive("maxConcurrentRequests", maxConcurrentRequests);
            positive("maxConcurrentWriteRequests", maxConcurrentWriteRequests);
            positive("maxConcurrentUploadRequests", maxConcurrentUploadRequests);
            positive("maxConcurrentAnonymousRequests", maxConcurrentAnonymousRequests);
            positive("requestGateWait", Objects.requireNonNull(requestGateWait));
        }

        private static void positive(String name, @Nullable Long v) {
            if (v != null && v <= 0) {
                throw new IllegalArgumentException(name + " must be positive");
            }
        }

        private static void positive(String name, long v) {
            if (v <= 0) {
                throw new IllegalArgumentException(name + " must be positive");
            }
        }

        private static void positive(String name, Duration v) {
            if (v.isZero() || v.isNegative()) {
                throw new IllegalArgumentException(name + " must be positive");
            }
        }

        @Override
        public HgLimits build() {
            return new HgLimitsImpl(this);
        }
    }
}
