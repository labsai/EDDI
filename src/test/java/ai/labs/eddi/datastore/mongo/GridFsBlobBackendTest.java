/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.blob.BlobStreams;
import com.mongodb.client.gridfs.GridFSDownloadStream;
import com.mongodb.client.gridfs.model.GridFSFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The read batch of {@link GridFsBlobBackend}: what needs no MongoDB. The rest
 * is in {@code GridFsBlobBackendIT}.
 */
@DisplayName("GridFsBlobBackend read batch")
class GridFsBlobBackendTest {

    private static final int CHUNK = 255 * 1024;
    private static final long OBJECT = 100L * CHUNK;

    @Test
    @DisplayName("a whole-object read batches about 4 MiB of chunks")
    void wholeObject() {
        assertEquals(16, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, 0, -1));
        assertEquals(64, GridFsBlobBackend.readBatchSize(64 * 1024, OBJECT, 0, -1));
    }

    @Test
    @DisplayName("a range batches no more chunks than it covers")
    void rangeCoversOnlyItsChunks() {
        assertEquals(1, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, 0, 1), "one byte, one chunk");
        assertEquals(1, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, 5L * CHUNK + 3, CHUNK - 3), "inside one chunk");
        assertEquals(2, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, CHUNK - 1, 2), "straddles a boundary");
        assertEquals(3, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, CHUNK, 3L * CHUNK), "three whole chunks");
    }

    @Test
    @DisplayName("a long range is still capped at the whole-object batch, and clipped at the object's end")
    void longRange() {
        assertEquals(16, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, 0, Long.MAX_VALUE));
        assertEquals(2, GridFsBlobBackend.readBatchSize(CHUNK, OBJECT, OBJECT - CHUNK - 1, Long.MAX_VALUE));
    }

    @Test
    @DisplayName("a range over more chunks than one batch cuts its last batch to the chunks left")
    void finalBatchOfALongRange() {
        // 17 chunks (0-16) in batches of 16: the second batch needs one chunk, not 16.
        assertEquals(new GridFsBlobBackend.FinalBatch(16L * CHUNK, 1),
                GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 0, 17L * CHUNK));
        // Chunks 3-40 (38) from chunk 3: batches 3-18, 19-34, then 35-40.
        assertEquals(new GridFsBlobBackend.FinalBatch(35L * CHUNK, 6),
                GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 3L * CHUNK + 7, 38L * CHUNK - 7));
    }

    @Test
    @DisplayName("no final batch to cut: one batch covers the range, every batch is full, or the range runs to the end")
    void noFinalBatch() {
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 0, 16L * CHUNK), "one full batch");
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 0, 3L * CHUNK), "one short batch, sized by readBatchSize");
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 0, 32L * CHUNK), "two full batches");
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 10L * CHUNK, Long.MAX_VALUE), "nothing past the end");
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, 0, -1), "a whole-object read");
        assertNull(GridFsBlobBackend.finalBatch(CHUNK, OBJECT, OBJECT, 10), "past the end");
    }

    @Test
    @DisplayName("a range read fetches only the chunks it covers, however many batches it takes")
    void rangeReadFetchesNoChunkPastTheRange() throws IOException {
        int chunk = 1024 * 1024; // four chunks per batch
        byte[] object = new byte[10 * chunk];
        for (int i = 0; i < object.length; i++) {
            object[i] = (byte) (i * 31 + (i >>> 20));
        }
        // From inside chunk 1 to inside chunk 5: five chunks, batches 1-4 and 5.
        long offset = chunk + 5L;
        long length = 4L * chunk + 10;
        var download = new FakeDownload(object, chunk);

        // As getRange does it.
        download.batchSize(GridFsBlobBackend.readBatchSize(chunk, object.length, offset, length));
        InputStream stream = download;
        stream.skip(offset);
        var finalBatch = GridFsBlobBackend.finalBatch(chunk, object.length, offset, length);
        if (finalBatch != null) {
            stream = new GridFsBlobBackend.FinalBatchInputStream(stream, download, finalBatch, offset);
        }
        byte[] read = BlobStreams.limit(stream, length).readAllBytes();

        assertArrayEquals(Arrays.copyOfRange(object, (int) offset, (int) (offset + length)), read);
        assertEquals(List.of(1, 2, 3, 4, 5), download.fetched, "chunks the server returned");
    }

    /**
     * The driver's download stream as far as batching goes: a chunk is fetched only
     * once the previous one is used up, from a cursor on {@code n >= index} with no
     * upper bound that returns {@code batchSize} chunks per round trip. Setting the
     * batch size, or moving to a chunk the cursor is not on, discards the cursor.
     */
    private static final class FakeDownload extends GridFSDownloadStream {

        private final byte[] data;
        private final int chunkSize;
        private final int chunkCount;
        final List<Integer> fetched = new ArrayList<>();
        private int batchSize;
        private int cursorNext = -1;
        private int cursorBuffered;
        private long position;
        private int bufferChunk = -1;

        FakeDownload(byte[] data, int chunkSize) {
            this.data = data;
            this.chunkSize = chunkSize;
            this.chunkCount = (data.length + chunkSize - 1) / chunkSize;
        }

        @Override
        public GridFSFile getGridFSFile() {
            throw new UnsupportedOperationException();
        }

        @Override
        public GridFSDownloadStream batchSize(int batchSize) {
            this.batchSize = batchSize;
            cursorNext = -1;
            return this;
        }

        private void fetch(int index) {
            if (cursorNext != index) {
                cursorNext = index;
                cursorBuffered = 0;
            }
            if (cursorBuffered == 0) {
                int n = Math.min(batchSize == 0 ? chunkCount : batchSize, chunkCount - index);
                IntStream.range(index, index + n).forEach(fetched::add);
                cursorBuffered = n;
            }
            cursorBuffered--;
            cursorNext++;
            bufferChunk = index;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (position >= data.length) {
                return -1;
            }
            int index = (int) (position / chunkSize);
            if (bufferChunk != index) {
                fetch(index);
            }
            int chunkEnd = Math.min(data.length, (index + 1) * chunkSize);
            int r = (int) Math.min(len, chunkEnd - position);
            System.arraycopy(data, (int) position, b, off, r);
            position += r;
            return r;
        }

        @Override
        public int read(byte[] b) {
            return read(b, 0, b.length);
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public long skip(long n) {
            long skipped = Math.max(0, Math.min(n, data.length - position));
            position += skipped;
            return skipped;
        }

        @Override
        public int available() {
            return 0;
        }

        @Override
        public void mark() {
        }

        @Override
        public void reset() {
        }

        @Override
        public void close() {
        }
    }
}
