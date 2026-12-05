package com.lis.astm.simulator;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * What the simulated analyzer can be asked to run and what it reports, read from a JSON file
 * (bundled {@code sysmex-xn-analytes.json} or a file path). The automatic run answers an order
 * from this list, so the simulator needs no hand-written result message per tube.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AnalyteCatalog {

    public static final String DEFAULT_SOURCE = "sysmex-xn-analytes.json";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Analyte {
        public String code;
        public String profile;
        public boolean orderable;
        public boolean resultable = true;
        public String units = "";
        public double low;
        public double high;
        public int decimals;

        /** A value inside the analyte's range, with its number of decimals. */
        public String value(Random random) {
            double v = low + (high - low) * random.nextDouble();
            return BigDecimal.valueOf(v).setScale(decimals, RoundingMode.HALF_UP).toPlainString();
        }
    }

    /** A flag, message or judgement record the analyzer adds to a flagged sample. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FlagRecord {
        public String code;
        public String value = "";
        public String flag = "A";
    }

    /** What a flagged sample looks like (mode P of the automatic run). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FlaggedSample {
        /** Analyte reported as {@code ----} with flag A; empty for none. */
        public String errorCode = "";
        public List<FlagRecord> records = new ArrayList<>();
    }

    public String header;
    public FlaggedSample flaggedSample;
    public String rack = "";
    public String position = "";
    public List<Analyte> analytes = new ArrayList<>();

    public static AnalyteCatalog load(String source) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        Path file = Paths.get(source);
        if (Files.isRegularFile(file)) {
            try (InputStream is = Files.newInputStream(file)) {
                return mapper.readValue(is, AnalyteCatalog.class);
            }
        }
        String resource = source.startsWith("/") ? source : "/" + source;
        try (InputStream is = AnalyteCatalog.class.getResourceAsStream(resource)) {
            if (is == null) throw new IOException("'" + source + "' is neither a file nor a bundled resource");
            return mapper.readValue(is, AnalyteCatalog.class);
        }
    }

    public Analyte find(String code) {
        for (Analyte a : analytes) {
            if (a.code.equalsIgnoreCase(code)) return a;
        }
        return null;
    }

    /** What the analyzer does with the codes of an order. */
    public static class Plan {
        /** Analytes to report, in catalog order. */
        public final List<Analyte> report = new ArrayList<>();
        /** Ordered codes the analyzer accepts. */
        public final List<String> accepted = new ArrayList<>();
        /** Ordered codes it ignores, with the reason. */
        public final Map<String, String> ignored = new LinkedHashMap<>();
    }

    /**
     * @param orderedCodes the codes of the order
     * @param wholeProfile true: like a real analyzer, report every resultable analyte of each
     *                     measurement (profile) that has an ordered code; false: only the ordered codes
     */
    public Plan plan(List<String> orderedCodes, boolean wholeProfile) {
        Plan plan = new Plan();
        Set<String> profiles = new LinkedHashSet<>();
        Set<String> wanted = new LinkedHashSet<>();
        for (String code : orderedCodes) {
            Analyte a = find(code);
            if (a == null) {
                plan.ignored.put(code, "unknown to the analyzer");
            } else if (!a.orderable) {
                plan.ignored.put(code, "not orderable");
            } else {
                plan.accepted.add(a.code);
                wanted.add(a.code);
                profiles.add(a.profile);
            }
        }
        for (Analyte a : analytes) {
            if (!a.resultable) continue;
            if (wholeProfile ? profiles.contains(a.profile) : wanted.contains(a.code)) plan.report.add(a);
        }
        return plan;
    }
}
