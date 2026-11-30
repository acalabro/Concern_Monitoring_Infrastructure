package it.cnr.isti.labsedc.concern.probes.export;

import it.cnr.isti.labsedc.concern.probes.catalog.TemplateRegistry;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeModuleConfig;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ExportServiceTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private ExportService export;
    private TemplateRegistry templates;
    private ProbeModuleConfig cfg;

    @Before
    public void setUp() throws Exception {
        cfg = new ProbeModuleConfig();
        cfg.nodeId = "monitor-1";
        cfg.publicBrokerUrl = "tcp://monitor.example.org:61616";
        cfg.edgeJarPath = fakeEdgeJar("0.3.0-TEST").getAbsolutePath();
        SourceRegistry sources = new SourceRegistry();
        export = new ExportService(cfg, sources);
        templates = new TemplateRegistry(tmp.newFolder("tpl").getAbsolutePath(), sources);
    }

    private File fakeEdgeJar(String version) throws Exception {
        File jar = tmp.newFile("edge-" + version + ".jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar.toPath()))) {
            out.putNextEntry(new JarEntry("META-INF/maven/it.cnr.isti.labsedc.concern.probes/concern-probe-edge/pom.properties"));
            out.write(("version=" + version + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private ProbeDefinition csvProbe() throws Exception {
        ProbeDefinition d = templates.instantiate("csv-replay", Map.of("path", "/data/gnb.csv"));
        d.id = "gnb-mac-replay";
        d.broker.username = "system";
        d.broker.password = "s3cret-pass";
        return d;
    }

    private ProbeDefinition gateway(String id, String token) throws Exception {
        ProbeDefinition d = templates.instantiate("http-gateway", Map.of("path", id, "authToken", token));
        d.id = id;
        return d;
    }

    private static ExportService.Options opt(ExportService.Format f, String broker, boolean secrets) {
        return new ExportService.Options(f, broker, secrets);
    }

    @Test
    public void dockerPackageHasRootFolderAndNoSecretsInYaml() throws Exception {
        Map<String, String> files = unzip(export.build(csvProbe(), opt(ExportService.Format.DOCKER, null, false)).bytes());
        String root = files.keySet().iterator().next();
        assertTrue(root, root.matches("concern-probe-gnb-mac-replay-\\d{8}-\\d{6}/"));
        for (String f : List.of("Dockerfile", "docker-compose.yml", ".env", "config/probes/gnb-mac-replay.yaml",
                                "concern-probe-edge.jar", "README.md", "MANIFEST.json"))
            assertTrue(f, files.containsKey(root + f));
        String yaml = files.get(root + "config/probes/gnb-mac-replay.yaml");
        assertFalse(yaml, yaml.contains("s3cret-pass"));
        assertTrue(yaml, yaml.contains("${env.BROKER_PASSWORD}"));
        assertTrue(yaml, yaml.contains("tcp://monitor.example.org:61616"));
        String env = files.get(root + ".env");
        assertTrue(env, env.contains("BROKER_PASSWORD=''"));
        assertTrue(env, env.contains("BROKER_URL='tcp://monitor.example.org:61616'"));
        assertTrue(files.get(root + "docker-compose.yml").contains("/data/gnb.csv:/data/gnb.csv:ro"));
        assertTrue(files.get(root + "Dockerfile").contains("\"config/probes\""));
        String manifest = files.get(root + "MANIFEST.json");
        assertTrue(manifest, manifest.contains("0.3.0-TEST") && manifest.contains("\"sha256\""));
    }

    @Test
    public void includeSecretsPutsThemInEnvOnly() throws Exception {
        Map<String, String> files = unzip(export.build(csvProbe(), opt(ExportService.Format.JAR, "ssl://broker.example:61617", true)).bytes());
        String root = files.keySet().iterator().next();
        assertTrue(files.get(root + ".env").contains("BROKER_PASSWORD='s3cret-pass'"));
        String yaml = files.get(root + "probes/gnb-mac-replay.yaml");
        assertFalse(yaml.contains("s3cret-pass"));
        assertTrue(yaml.contains("ssl://broker.example:61617"));
        assertTrue(files.get(root + "run.sh").contains("concern-probe-edge.jar probes"));
        assertTrue(files.get(root + "concern-probe-gnb-mac-replay.service").contains("EnvironmentFile=/opt/concern-probe-gnb-mac-replay/.env"));
    }

    @Test
    public void ingestOnlyProbesRunOnTheEdgeNow() throws Exception {
        Map<String, String> files = unzip(export.build(gateway("gw", "tok-123"), opt(ExportService.Format.DOCKER, null, true)).bytes());
        String root = files.keySet().iterator().next();
        assertFalse(files.get(root + "config/probes/gw.yaml").contains("tok-123"));
        assertTrue(files.get(root + ".env").contains("INGEST_TOKEN='tok-123'"));
        assertTrue(files.get(root + ".env").contains("INGEST_PORT='8282'"));
        assertTrue(files.get(root + "docker-compose.yml").contains("${INGEST_PORT:-8282}:${INGEST_PORT:-8282}"));
    }

    @Test
    public void multiProbePackage() throws Exception {
        ProbeDefinition mq = templates.instantiate("mqtt-bridge", Map.of("password", "mq-pw"));
        mq.id = "mq";
        List<ProbeDefinition> defs = List.of(csvProbe(), gateway("gw-a", "ta"), gateway("gw-b", "tb"), mq);
        // Le password del broker devono coincidere tra le probe di un pacchetto.
        defs.get(1).broker.password = "another-pass";
        Map<String, Object> c = export.checks(defs, opt(ExportService.Format.JAR, null, true));
        assertEquals(false, c.get("ok"));
        assertTrue(c.get("checks").toString().contains("must share BROKER_PASSWORD"));

        defs.get(0).broker.password = null;
        defs.get(1).broker.password = null;
        c = export.checks(defs, opt(ExportService.Format.JAR, null, true));
        assertEquals(c.get("checks").toString(), true, c.get("ok"));
        Map<String, String> files = unzip(export.build(defs, opt(ExportService.Format.JAR, null, true)).bytes());
        String root = files.keySet().iterator().next();
        assertTrue(root, root.startsWith("concern-probes-4-gnb-mac-replay-"));
        for (String id : List.of("gnb-mac-replay", "gw-a", "gw-b", "mq")) assertTrue(id, files.containsKey(root + "probes/" + id + ".yaml"));
        String env = files.get(root + ".env");
        assertTrue(env, env.contains("GW_A_INGEST_TOKEN='ta'") && env.contains("GW_B_INGEST_TOKEN='tb'"));
        assertTrue(env, env.contains("MQ_SOURCE_PASSWORD='mq-pw'"));
        assertFalse(files.get(root + "probes/mq.yaml").contains("mq-pw"));
        assertTrue(files.get(root + "MANIFEST.json").contains("\"gw-b\""));

        // Due probe con lo stesso path di ingest non possono stare nello stesso nodo.
        ProbeDefinition clash = gateway("gw-c", "tc");
        clash.ingest.path = "gw-a";
        assertEquals(false, export.checks(List.of(defs.get(1), clash), opt(ExportService.Format.DOCKER, null, false)).get("ok"));
        // YAML: una probe alla volta.
        assertEquals(false, export.checks(defs, opt(ExportService.Format.YAML, null, false)).get("ok"));
    }

    @Test
    public void edgeJarMissingOrTooOldBlocksDockerButNotYaml() throws Exception {
        cfg.edgeJarPath = "/nonexistent/concern-probe-edge.jar";
        assertEquals(false, export.checks(csvProbe(), opt(ExportService.Format.DOCKER, null, false)).get("ok"));
        assertEquals(true, export.checks(csvProbe(), opt(ExportService.Format.YAML, null, false)).get("ok"));

        cfg.edgeJarPath = fakeEdgeJar("0.2.0-SNAPSHOT").getAbsolutePath();
        Map<String, Object> c = export.checks(csvProbe(), opt(ExportService.Format.JAR, null, false));
        assertEquals(false, c.get("ok"));
        assertTrue(c.get("checks").toString().contains("older than 0.3"));
        try {
            export.build(csvProbe(), opt(ExportService.Format.JAR, null, false));
            fail("old edge runtime accepted");
        } catch (IllegalStateException expected) { }
    }

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        return out;
    }
}
