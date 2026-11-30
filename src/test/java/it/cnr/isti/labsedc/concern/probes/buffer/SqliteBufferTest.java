package it.cnr.isti.labsedc.concern.probes.buffer;

import it.cnr.isti.labsedc.concern.cep.CepType;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SqliteBufferTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SqliteBuffer buf;

    @Before public void open() throws Exception {
        buf = new SqliteBuffer(tmp.newFile("b.sqlite").getAbsolutePath());
    }

    @After public void close() { buf.close(); }

    private static ConcernBaseEvent<String> ev(long ts, String data) {
        return new ConcernBaseEvent<>(ts, "p", "Monitoring", "s", "noChecksum", "E", data, CepType.DROOLS, false, "{}");
    }

    @Test
    public void fifoPeekAck() throws Exception {
        buf.enqueue("a", ev(1, "one"));
        buf.enqueue("a", ev(2, "two"));
        buf.enqueue("b", ev(3, "other"));
        assertEquals(2, buf.size("a"));
        assertEquals(1, buf.oldestTimestamp("a"));
        ConcernBaseEvent<?> e = buf.peek("a");
        assertEquals("one", e.getData());
        buf.ack("a", e);
        assertEquals("two", buf.peek("a").getData());
        assertEquals(1, buf.size("a"));
        assertEquals(1, buf.size("b"));
    }

    @Test
    public void pruneByAge() throws Exception {
        long now = System.currentTimeMillis();
        buf.enqueue("a", ev(now - 10_000, "old"));
        buf.enqueue("a", ev(now, "new"));
        assertEquals(1, buf.prune("a", 0, 5_000));
        assertEquals("new", buf.peek("a").getData());
    }

    @Test
    public void pruneBySizeDropsOldestFirst() throws Exception {
        long now = System.currentTimeMillis();
        for (int i = 0; i < 10; i++) buf.enqueue("a", ev(now + i, "event-" + i));
        long dropped = buf.prune("a", 2_500, 0);  // ogni riga è qualche centinaio di byte in base64
        assertTrue("dropped " + dropped, dropped > 0 && dropped < 10);
        assertEquals(10 - dropped, buf.size("a"));
        assertEquals("event-" + dropped, buf.peek("a").getData());
    }

    @Test
    public void clearOnlyAffectsOneProbe() throws Exception {
        buf.enqueue("a", ev(1, "x"));
        buf.enqueue("b", ev(1, "y"));
        assertEquals(1, buf.clear("a"));
        assertNull(buf.peek("a"));
        assertEquals(1, buf.size("b"));
    }
}
