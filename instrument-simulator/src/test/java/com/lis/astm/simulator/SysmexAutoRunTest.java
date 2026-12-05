package com.lis.astm.simulator;

import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.*;

/** The automatic run answers the order it receives from the bundled analyte list. */
public class SysmexAutoRunTest {

    private AnalyteCatalog catalog;

    @Before
    public void load() throws Exception {
        catalog = AnalyteCatalog.load(AnalyteCatalog.DEFAULT_SOURCE);
    }

    @Test
    public void inquiryPadsTheBarcodeTo22Characters() {
        String inquiry = SysmexAutoRun.inquiry(catalog, "2000000144", "20261202105221");
        assertTrue(inquiry, inquiry.contains("\rQ|1|2^1^            2000000144^B||||20261202105221||||||N\r"));
        assertTrue(inquiry.startsWith("H|\\^&|||XN-21"));
        assertTrue(inquiry.endsWith("L|1|N"));
    }

    @Test
    public void readsTheCodesAndReportTypeOfTheOrderTheServerSends() {
        SysmexAutoRun.ReceivedOrder order = SysmexAutoRun.parseOrder(
                "H|\\^&|||||||||||E1394-97\r\n"
                        + "P|1|||350025771|^TEST^AUDIT||20070101|M||||||||||||||||^^^EMER\r\n"
                        + "O|1|2^1^            2000000144^B||^^^^HGB\\^^^^HCT\\^^^^PLT||20261202105221|||||N||||||||||||||Q\r\n"
                        + "L|1|N\r\n");
        assertEquals(Arrays.asList("HGB", "HCT", "PLT"), order.codes);
        assertEquals("Q", order.reportType);
        assertEquals("2^1^            2000000144^B", order.specimenField);
    }

    @Test
    public void anEmptyOrderHasNoCodes() {
        SysmexAutoRun.ReceivedOrder order = SysmexAutoRun.parseOrder(
                "H|\\^&|||||||||||E1394-97\r\nP|1\r\nO|1|2^1^            9999999999^B||||20261202170504|||||N||||||||||||||Y\r\nL|1|N\r\n");
        assertTrue(order.codes.isEmpty());
        assertEquals("Y", order.reportType);
        assertNull(SysmexAutoRun.parseOrder("H|\\^&\r\nL|1|N"));
        assertNull(SysmexAutoRun.parseOrder(null));
    }

    @Test
    public void reportsOnlyTheOrderedTestsByDefault() {
        AnalyteCatalog.Plan plan = catalog.plan(Arrays.asList("HGB", "HCT", "PLT"), false);
        assertEquals(3, plan.report.size());
        assertTrue(plan.ignored.isEmpty());

        String message = SysmexAutoRun.resultMessage(catalog, "2^1^            2000000144^B", plan, "20261202105300", new Random(1));
        String[] records = message.split("\r");
        assertEquals("P|1", records[1]);
        assertEquals("O|1||2^1^            2000000144^B|^^^^HGB\\^^^^HCT\\^^^^PLT||20261202105300|||||N||||||||||||||F", records[2]);
        assertTrue(records[3], records[3].matches("R\\|1\\|\\^\\^\\^\\^HGB\\^1\\|1[3-7]\\.\\d\\|g/dL\\|\\|N\\|\\|\\|\\|\\|\\|20261202105300"));
        assertTrue(records[5], records[5].matches("R\\|3\\|\\^\\^\\^\\^PLT\\^1\\|\\d{3}\\|10\\*3/uL\\|\\|N\\|\\|\\|\\|\\|\\|20261202105300"));
        assertEquals("L|1|N", records[6]);
    }

    @Test
    public void wholeMeasurementReportsEveryResultableAnalyteOfTheProfile() {
        AnalyteCatalog.Plan plan = catalog.plan(Arrays.asList("HGB"), true);
        // the whole CBC, including analytes that cannot be ordered (PDW), but nothing of DIFF or RET
        assertNotNull(find(plan, "WBC"));
        assertNotNull(find(plan, "PDW"));
        assertNull(find(plan, "NEUT%"));
        assertNull(find(plan, "RET%"));
    }

    @Test
    public void unknownAndNotOrderableCodesAreIgnoredLikeOnTheAnalyzer() {
        AnalyteCatalog.Plan plan = catalog.plan(Arrays.asList("HGB", "XYZ", "PDW"), false);
        assertEquals(Arrays.asList("HGB"), plan.accepted);
        assertEquals("unknown to the analyzer", plan.ignored.get("XYZ"));
        assertEquals("not orderable", plan.ignored.get("PDW"));
        assertEquals(1, plan.report.size());
    }

    @Test
    public void aFlaggedSampleHasAFailedValueAndTheFlagRecordsAfterTheValues() {
        AnalyteCatalog.Plan plan = catalog.plan(Arrays.asList("HGB"), true);
        String message = SysmexAutoRun.resultMessage(catalog, "2^1^            2000000144^B", plan, "20261203101500", new Random(1), true);

        assertTrue(message, message.contains("|^^^^MPV^1|----|fL||A||||||20261203101500\r"));
        assertTrue(message, message.matches("(?s).*R\\|\\d+\\|\\^\\^\\^\\^Positive_Diff\\|\\|\\|\\|A\\|\\|\\|\\|\\|\\|20261203101500\r.*"));
        assertTrue(message, message.matches("(?s).*R\\|\\d+\\|\\^\\^\\^\\^Blasts\\?\\|100\\|\\|\\|A\\|\\|\\|\\|\\|\\|20261203101500\r.*"));
        // the flag records are not tests of the order
        String order = message.split("\r")[2];
        assertFalse(order, order.contains("Positive_Diff"));
        assertTrue(message.indexOf("Positive_Diff") > message.indexOf("^^^^HGB^1"));
        assertTrue(message.endsWith("L|1|N"));

        // a clean run of the same plan has none of it
        String clean = SysmexAutoRun.resultMessage(catalog, "2^1^            2000000144^B", plan, "20261203101500", new Random(1));
        assertFalse(clean.contains("----"));
        assertFalse(clean.contains("Positive_"));
    }

    private static AnalyteCatalog.Analyte find(AnalyteCatalog.Plan plan, String code) {
        for (AnalyteCatalog.Analyte a : plan.report) {
            if (a.code.equals(code)) return a;
        }
        return null;
    }
}
