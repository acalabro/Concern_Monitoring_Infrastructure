package it.cnr.isti.labsedc.concern.probes.persist;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Definizioni delle probe come file YAML in una directory (un file per probe, {@code <id>.yaml}). */
public class ProbeConfigStore {

    private static final Logger log = LoggerFactory.getLogger(ProbeConfigStore.class);
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    public static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private final Path dir;

    public ProbeConfigStore(String dir) throws IOException {
        this.dir = Path.of(dir);
        Files.createDirectories(this.dir);
    }

    public Path directory() { return dir; }

    public List<ProbeDefinition> loadAll() throws IOException {
        List<ProbeDefinition> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files.sorted()::iterator) {
                String n = p.getFileName().toString();
                if (!Files.isRegularFile(p) || (!n.endsWith(".yaml") && !n.endsWith(".yml"))) continue;
                try {
                    ProbeDefinition def = YAML.readValue(p.toFile(), ProbeDefinition.class);
                    if (def.id == null) def.id = n.replaceAll("\\.ya?ml$", "");
                    validateId(def.id);
                    out.add(def);
                } catch (Exception e) {
                    log.warn("skipping invalid probe file {}: {}", n, e.getMessage());
                }
            }
        }
        return out;
    }

    /** Assegna un id se manca, poi scrive il file in modo atomico. */
    public void save(ProbeDefinition def) throws IOException {
        if (def.id == null || def.id.isBlank()) def.id = generateId(def);
        validateId(def.id);
        Path target = pathFor(def.id);
        Path tmp = dir.resolve("." + def.id + ".yaml.tmp");
        YAML.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), def);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public boolean delete(String id) throws IOException {
        validateId(id);
        return Files.deleteIfExists(pathFor(id));
    }

    public static void validateId(String id) {
        if (id == null || !VALID_ID.matcher(id).matches())
            throw new IllegalArgumentException("invalid probe id '" + id
                    + "': use letters, digits, '.', '_' or '-' (max 128 chars)");
    }

    private static String generateId(ProbeDefinition def) {
        String base = def.probeType != null ? def.probeType : "probe";
        base = base.replaceAll("[^A-Za-z0-9._-]", "-");
        if (base.isEmpty() || !Character.isLetterOrDigit(base.charAt(0))) base = "probe" + base;
        return base + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private Path pathFor(String id) { return dir.resolve(id + ".yaml"); }
}
