/*
 * Copyright (c) 2026 IS4IT
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.evolveum.polygon.connector.sap;

import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure unit tests for the SAP HCM connector's name/value translation and the FM-read pivot, none of
 * which need a SAP connection: the function-module table-name prefix strip, the
 * {@code PA0105.<SUBTY>.<FIELD>} attribute-name parser, the write value parsing (envelope or plain) and
 * delta-direction mapping, date parsing, the {@link FmTablePlan}, and the pivot/flat row grouping with
 * metadata hiding + validity envelopes ({@link AbstractSapConnector#collectTableAttributes}).
 */
public class SapHCMTranslationTest {

    // --- table-name prefix strip ------------------------------------------------------------------

    @Test
    public void testStripTablePrefix() {
        SapHCMConnector c = new SapHCMConnector();
        assertEquals("PA0105", c.mapFunctionModuleTableName("E_PA0105"));
        assertEquals("PA0105", c.mapFunctionModuleTableName("PA0105"));
        assertEquals("HRP1001", c.mapFunctionModuleTableName("HRP1001"));
        assertEquals("PA0002", c.mapFunctionModuleTableName("EXP_DATA_PA0002"));
        assertNull(c.mapFunctionModuleTableName(null));
    }

    // --- PA0105.<SUBTY>.<FIELD> name parsing ------------------------------------------------------

    @Test
    public void testParseName() {
        SapHCMConnector.ParsedName p = SapHCMConnector.ParsedName.parse("PA0105.0010.USRID_LONG");
        assertEquals("0010", p.subtype);
        assertEquals("USRID_LONG", p.field);

        SapHCMConnector.ParsedName p2 = SapHCMConnector.ParsedName.parse("PA0105.MAIL.USRID");
        assertEquals("MAIL", p2.subtype);
        assertEquals("USRID", p2.field);
    }

    @Test
    public void testParseNameRejectsNonIt0105() {
        assertNull(SapHCMConnector.ParsedName.parse("PA0001.PLANS"));      // flat infotype attr
        assertNull(SapHCMConnector.ParsedName.parse("PA0105.0010"));        // no field
        assertNull(SapHCMConnector.ParsedName.parse("PA0105..USRID"));      // empty subtype
        assertNull(SapHCMConnector.ParsedName.parse("HRP1001.0010.STEXT")); // wrong table
        assertNull(SapHCMConnector.ParsedName.parse(null));
    }

    // --- IT0105 write value parsing (envelope or plain) -------------------------------------------

    @Test
    public void testParsePlainValue() {
        String[] p = SapHCMConnector.parseValue("USRID_LONG", "a@b.com");
        assertEquals("a@b.com", p[0]);
        assertNull(p[1], "no validity -> defaults applied later");
        assertNull(p[2]);
    }

    @Test
    public void testParseEnvelopeValue() throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("USRID_LONG", "john@acme.com");
        env.put("BEGDA", "2024-10-01");
        env.put("ENDDA", "9999-12-31");
        String xml = new Item(env).getData();   // built the way the read path builds it

        String[] p = SapHCMConnector.parseValue("USRID_LONG", xml);
        assertEquals("john@acme.com", p[0]);
        assertEquals("2024-10-01", p[1]);
        assertEquals("9999-12-31", p[2]);
    }

    // --- delta direction -> record operation ------------------------------------------------------

    @Test
    public void testAddBecomesCreate() {
        List<SapHCMConnector.RecordOp> ops = collect("PA0105.0010.USRID_LONG",
                new AttributeDeltaBuilder().setName("PA0105.0010.USRID_LONG").addValueToAdd("a@b.com").build());
        assertEquals(1, ops.size());
        assertEquals(SapHCMConnector.RecordOp.Kind.CREATE, ops.get(0).kind);
        assertEquals("0010", ops.get(0).subtype);
        assertEquals("a@b.com", ops.get(0).payload);
    }

    @Test
    public void testRemoveBecomesDelimit() {
        List<SapHCMConnector.RecordOp> ops = collect("PA0105.0001.USRID",
                new AttributeDeltaBuilder().setName("PA0105.0001.USRID").addValueToRemove("TESTUSER5").build());
        assertEquals(SapHCMConnector.RecordOp.Kind.DELIMIT, ops.get(0).kind);
        assertEquals("TESTUSER5", ops.get(0).payload, "removed value matches the record to delimit");
    }

    @Test
    public void testReplaceBecomesCreate() {
        List<SapHCMConnector.RecordOp> ops = collect("PA0105.0010.USRID_LONG",
                new AttributeDeltaBuilder().setName("PA0105.0010.USRID_LONG").addValueToReplace("new@b.com").build());
        assertEquals(SapHCMConnector.RecordOp.Kind.CREATE, ops.get(0).kind);
        assertEquals("new@b.com", ops.get(0).payload);
    }

    @Test
    public void testDelimitAllHasNoPayload() {
        SapHCMConnector.RecordOp op = SapHCMConnector.RecordOp.delimitAll("0001");
        assertEquals(SapHCMConnector.RecordOp.Kind.DELIMIT_ALL, op.kind);
        assertNull(op.payload);
    }

    private static List<SapHCMConnector.RecordOp> collect(String attrName,
            org.identityconnectors.framework.common.objects.AttributeDelta delta) {
        List<SapHCMConnector.RecordOp> ops = new ArrayList<>();
        SapHCMConnector.collectOps(ops, SapHCMConnector.ParsedName.parse(attrName), delta);
        return ops;
    }

    // --- date parsing -----------------------------------------------------------------------------

    @Test
    public void testParseSapDate() throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd");
        assertEquals("20260630", f.format(SapHCMConnector.parseSapDate("2026-06-30")));
        assertEquals("20260630", f.format(SapHCMConnector.parseSapDate("20260630")));
        assertEquals("99991231", f.format(SapHCMConnector.parseSapDate(SapHCMConnector.HIGH_DATE)));
        assertNull(SapHCMConnector.parseSapDate(null));
        assertNull(SapHCMConnector.parseSapDate("   "));
    }

    // --- FmTablePlan ------------------------------------------------------------------------------

    @Test
    public void testFlatPlanIsReadOnly() {
        FmTablePlan flat = FmTablePlan.flat();
        assertFalse(flat.isPivot());
        assertFalse(flat.isWritable("USRID_LONG"));
    }

    @Test
    public void testPivotPlanWritability() {
        FmTablePlan plan = FmTablePlan.pivot("SUBTY", Arrays.asList("0001", "0010"),
                Set.of("USRID", "USRID_LONG", "BEGDA", "ENDDA"));
        assertTrue(plan.isPivot());
        assertEquals("SUBTY", plan.getPivotColumn());
        assertEquals(Arrays.asList("0001", "0010"), plan.getPivotValues());
        assertTrue(plan.isWritable("USRID_LONG"));
        assertFalse(plan.isWritable("PERNR"));
    }

    @Test
    public void testPivotPlanRequiresColumn() {
        assertThrows(IllegalArgumentException.class,
                () -> FmTablePlan.pivot(null, Arrays.asList("0010"), Set.of()));
    }

    @Test
    public void testPlanHiddenAndEnvelopeFlags() {
        FmTablePlan p = FmTablePlan.flat(Set.of("USRID"), Set.of("MANDT", "BEGDA", "ENDDA"), "BEGDA", "ENDDA");
        assertTrue(p.isHidden("MANDT"));
        assertFalse(p.isHidden("USRID"));
        assertTrue(p.isWritable("USRID"));
        assertTrue(p.isEnveloped());
        assertFalse(FmTablePlan.flat().isEnveloped(), "plain flat plan has no validity envelope");
    }

    // --- pivot vs flat row grouping ---------------------------------------------------------------

    @Test
    public void testPivotGroupingKeepsRecordsCoherent() {
        // Two IT0105 records on one person: email (0010) and phone (0001).
        List<Map<String, String>> rows = Arrays.asList(
                row("SUBTY", "0010", "USRID_LONG", "a@b.com", "BEGDA", "20200101", "ENDDA", "99991231"),
                row("SUBTY", "0001", "USRID", "+49 89 1", "BEGDA", "20200101", "ENDDA", "99991231"));
        FmTablePlan plan = FmTablePlan.pivot("SUBTY", Arrays.asList("0001", "0010"),
                Set.of("USRID", "USRID_LONG", "BEGDA", "ENDDA"));

        Map<String, List<Object>> out = new LinkedHashMap<>();
        AbstractSapConnector.collectTableAttributes("P", "PA0105", plan, rows, out);

        assertEquals(Arrays.asList("a@b.com"), out.get("PA0105.0010.USRID_LONG"));
        assertEquals(Arrays.asList("99991231"), out.get("PA0105.0010.ENDDA"));
        assertEquals(Arrays.asList("+49 89 1"), out.get("PA0105.0001.USRID"));
        // the pivot column itself is encoded in the name, not emitted as an attribute
        assertNull(out.get("PA0105.0010.SUBTY"));
    }

    @Test
    public void testPivotGroupingSkipsUnknownSubtype() {
        List<Map<String, String>> rows = Arrays.asList(
                row("SUBTY", "9999", "USRID_LONG", "x@y.com"));
        FmTablePlan plan = FmTablePlan.pivot("SUBTY", Arrays.asList("0010"), Set.of("USRID_LONG"));

        Map<String, List<Object>> out = new LinkedHashMap<>();
        AbstractSapConnector.collectTableAttributes("P", "PA0105", plan, rows, out);
        assertTrue(out.isEmpty(), "a subtype not in the schema enumeration is omitted");
    }

    @Test
    public void testFlatGroupingUnchanged() {
        List<Map<String, String>> rows = Arrays.asList(
                row("PLANS", "12345678", "STELL", "00000001"));
        Map<String, List<Object>> out = new LinkedHashMap<>();
        AbstractSapConnector.collectTableAttributes("P", "PA0001", FmTablePlan.flat(), rows, out);
        assertEquals(Arrays.asList("12345678"), out.get("PA0001.PLANS"));
        assertEquals(Arrays.asList("00000001"), out.get("PA0001.STELL"));
    }

    // --- HCM read: hide metadata + attach validity envelope ---------------------------------------

    @Test
    public void testEnvelopedPivotHidesMetadataAndAttachesValidity() throws Exception {
        List<Map<String, String>> rows = Arrays.asList(
                row("MANDT", "100", "PERNR", "00000004", "SUBTY", "0001", "USRID", "TESTUSER5",
                        "BEGDA", "2020-04-07", "ENDDA", "9999-12-31", "SEQNR", "001"));
        Set<String> hidden = Set.of("MANDT", "PERNR", "SUBTY", "BEGDA", "ENDDA", "SEQNR");
        FmTablePlan plan = FmTablePlan.pivot("SUBTY", Arrays.asList("0001"),
                Set.of("USRID", "USRID_LONG"), hidden, "BEGDA", "ENDDA");

        Map<String, List<Object>> out = new LinkedHashMap<>();
        AbstractSapConnector.collectTableAttributes("P", "PA0105", plan, rows, out);

        // only the payload attribute is surfaced; metadata columns are hidden
        assertEquals(Set.of("PA0105.0001.USRID"), out.keySet());
        // and its value carries its own validity, round-tripping through the write parser
        String envelope = (String) out.get("PA0105.0001.USRID").get(0);
        Map<String, String> parsed = new Item(envelope, true, null).getValues();
        assertEquals("TESTUSER5", parsed.get("USRID"));
        assertEquals("2020-04-07", parsed.get("BEGDA"));
        assertEquals("9999-12-31", parsed.get("ENDDA"));
    }

    @Test
    public void testFlatEnvelopedInfotypeHidesKeyAndAttachesValidity() throws Exception {
        List<Map<String, String>> rows = Arrays.asList(
                row("MANDT", "100", "PERNR", "00000004", "PLANS", "12345678",
                        "BEGDA", "2020-01-01", "ENDDA", "9999-12-31"));
        Set<String> hidden = Set.of("MANDT", "PERNR", "BEGDA", "ENDDA");
        FmTablePlan plan = FmTablePlan.flat(Set.of(), hidden, "BEGDA", "ENDDA");

        Map<String, List<Object>> out = new LinkedHashMap<>();
        AbstractSapConnector.collectTableAttributes("P", "PA0001", plan, rows, out);

        assertEquals(Set.of("PA0001.PLANS"), out.keySet());
        Map<String, String> parsed = new Item((String) out.get("PA0001.PLANS").get(0), true, null).getValues();
        assertEquals("12345678", parsed.get("PLANS"));
        assertEquals("2020-01-01", parsed.get("BEGDA"));
    }

    private static Map<String, String> row(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
