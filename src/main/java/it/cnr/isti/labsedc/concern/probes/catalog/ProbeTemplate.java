package it.cnr.isti.labsedc.concern.probes.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.cnr.isti.labsedc.concern.probes.source.ParamSpec;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Template di probe: metadati, schema dei parametri e una definizione di probe che usa
 * {@code ${param.*}}. Formato YAML:
 * <pre>
 * template:
 *   id: sysfs-temperature
 *   version: 1
 *   category: System
 *   title: sysfs sensor
 *   params:
 *     path: { type: path, required: true, default: /sys/class/thermal/thermal_zone0/temp }
 * probe:
 *   probeType: ConcernTemperatureProbe
 *   source: { type: tail-file, config: { path: "${param.path}", mode: poll } }
 * </pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProbeTemplate {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Meta {
        public String  id;
        public int     version = 1;
        public String  category = "Other";
        public String  title;
        public String  description;
        /** false per escluderlo esplicitamente dall'export; altrimenti decide la sorgente. */
        public Boolean exportable;
        public Map<String, ParamSpec> params = new LinkedHashMap<>();
    }

    public Meta template = new Meta();
    public ObjectNode probe;
}
