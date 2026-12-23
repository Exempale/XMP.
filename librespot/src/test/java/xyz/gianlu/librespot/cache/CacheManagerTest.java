package xyz.gianlu.librespot.cache;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import xyz.gianlu.librespot.core.Session;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.*;
import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

public class CacheManagerTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void completeEncryptedCacheSupportsShortFinalChunkAndConcurrentReaders() throws Exception {
        Session.Configuration conf = new Session.Configuration.Builder()
                .setCacheDir(folder.newFolder()).setCacheEnabled(true)
                .setDoCacheCleanUp(false).build();
        String id = "0123456789abcdef0123456789abcdef01234567";
        int size = CHUNK_SIZE + 137;
        byte[] first = new byte[CHUNK_SIZE];
        byte[] last = new byte[137];
        Arrays.fill(last, (byte) 42);
        try (CacheManager manager = new CacheManager(conf);
             CacheManager.Handler one = manager.getHandler(id);
             CacheManager.Handler two = manager.getHandler(id)) {
            one.setHeader(CacheManager.HEADER_EXACT_SIZE, ByteBuffer.allocate(4).putInt(size).array());
            one.writeChunk(first, 0);
            assertFalse(manager.hasCompleteFile(id, size));
            one.writeChunk(last, 1);
            assertTrue(manager.hasCompleteFile(id, size));
            assertTrue(two.hasChunk(1));
            assertArrayEquals(last, two.readChunk(1));
            assertFalse(manager.evictIfUnused(id));
            one.close();
            assertArrayEquals(last, two.readChunk(1));
        }
    }
}
