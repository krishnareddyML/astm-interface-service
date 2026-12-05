package com.lis.astm.simulator;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Text handling of the automatic run: the inquiry for a tube, reading the order that comes back,
 * and the result message for it. No sockets here, so it can be tested on its own.
 */
public final class SysmexAutoRun {

    /** Width of the sample number in the Sysmex specimen field (right aligned, space padded). */
    static final int SAMPLE_ID_WIDTH = 22;

    private SysmexAutoRun() { }

    /** {@code rack^position^<sample number padded to 22>^B}. */
    public static String specimenField(String rack, String position, String barcode) {
        StringBuilder padded = new StringBuilder();
        for (int i = barcode.trim().length(); i < SAMPLE_ID_WIDTH; i++) padded.append(' ');
        padded.append(barcode.trim());
        return nz(rack) + "^" + nz(position) + "^" + padded + "^B";
    }

    public static String inquiry(AnalyteCatalog catalog, String barcode, String timestamp) {
        return catalog.header + "\r"
                + "Q|1|" + specimenField(catalog.rack, catalog.position, barcode) + "||||" + timestamp + "||||||N\r"
                + "L|1|N";
    }

    /** The order the host sent, reduced to what the analyzer needs. */
    public static class ReceivedOrder {
        public String specimenField = "";
        public String reportType = "";
        public final List<String> codes = new ArrayList<>();
    }

    /** Reads the first O record of a host message; null when it has none. */
    public static ReceivedOrder parseOrder(String message) {
        if (message == null) return null;
        for (String record : message.split("[\\r\\n]+")) {
            if (!record.startsWith("O|")) continue;
            String[] f = record.split("\\|", -1);
            ReceivedOrder order = new ReceivedOrder();
            order.specimenField = f.length > 2 ? f[2] : "";
            order.reportType = f.length > 25 ? f[25].trim() : "";
            if (f.length > 4 && !f[4].trim().isEmpty()) {
                for (String test : f[4].split("\\\\")) {
                    // ^^^^WBC or ^^^^WBC^1: the name is the fifth component
                    String[] c = test.split("\\^", -1);
                    String code = c.length > 4 ? c[4].trim() : test.replace("^", "").trim();
                    if (!code.isEmpty()) order.codes.add(code);
                }
            }
            return order;
        }
        return null;
    }

    /** The result message for the analytes of a plan; values are drawn from each analyte's range. */
    public static String resultMessage(AnalyteCatalog catalog, String specimenField, AnalyteCatalog.Plan plan,
                                       String timestamp, Random random) {
        return resultMessage(catalog, specimenField, plan, timestamp, random, false);
    }

    /**
     * @param flagged true: the sample the analyzer flags. The catalog's {@code flaggedSample} names one
     *                analyte reported as {@code ----} with flag A and the flag, message and judgement
     *                records sent after the values.
     */
    public static String resultMessage(AnalyteCatalog catalog, String specimenField, AnalyteCatalog.Plan plan,
                                       String timestamp, Random random, boolean flagged) {
        AnalyteCatalog.FlaggedSample sample = flagged ? catalog.flaggedSample : null;
        StringBuilder tests = new StringBuilder();
        StringBuilder results = new StringBuilder();
        int n = 1;
        for (AnalyteCatalog.Analyte a : plan.report) {
            if (tests.length() > 0) tests.append("\\");
            tests.append("^^^^").append(a.code);
            boolean failed = sample != null && a.code.equalsIgnoreCase(nz(sample.errorCode));
            results.append("R|").append(n++).append("|^^^^").append(a.code).append("^1|")
                    .append(failed ? "----" : a.value(random)).append("|").append(nz(a.units))
                    .append(failed ? "||A||||||" : "||N||||||").append(timestamp).append("\r");
        }
        if (sample != null) {
            for (AnalyteCatalog.FlagRecord r : sample.records) {
                results.append("R|").append(n++).append("|^^^^").append(r.code).append("|")
                        .append(nz(r.value)).append("|||").append(nz(r.flag)).append("||||||").append(timestamp).append("\r");
            }
        }
        return catalog.header + "\r"
                + "P|1\r"
                + "O|1||" + specimenField + "|" + tests + "||" + timestamp + "|||||N||||||||||||||F\r"
                + results
                + "L|1|N";
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
