package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.probes.source.SourceLog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Buffer circolari per probe: ultimi eventi prodotti e log della probe (errori, inizio e fine
 * del buffering, avvii e arresti). Conservati dal manager per id come i contatori.
 */
public class ProbeActivity implements SourceLog {

    public static final int MAX_EVENTS = 50;
    public static final int MAX_LOG    = 200;

    private final Deque<Map<String, Object>> events = new ArrayDeque<>();
    private final Deque<Map<String, Object>> log    = new ArrayDeque<>();

    public synchronized void event(Map<String, Object> e) {
        if (events.size() >= MAX_EVENTS) events.removeFirst();
        events.addLast(e);
    }

    @Override public void info(String msg)  { log("INFO",  msg); }
    @Override public void warn(String msg)  { log("WARN",  msg); }
    @Override public void error(String msg) { log("ERROR", msg); }

    public synchronized void log(String level, String msg) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ts", System.currentTimeMillis());
        e.put("level", level);
        e.put("message", msg);
        if (log.size() >= MAX_LOG) log.removeFirst();
        log.addLast(e);
    }

    /** Dal più recente al più vecchio. */
    public synchronized List<Map<String, Object>> recentEvents() {
        List<Map<String, Object>> out = new ArrayList<>(events);
        java.util.Collections.reverse(out);
        return out;
    }

    /** Dal più recente al più vecchio. */
    public synchronized List<Map<String, Object>> recentLog() {
        List<Map<String, Object>> out = new ArrayList<>(log);
        java.util.Collections.reverse(out);
        return out;
    }
}
