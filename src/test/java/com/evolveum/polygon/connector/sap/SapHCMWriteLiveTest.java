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

import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live IT0105 write round-trip against a real SAP HCM system, exercising the {@code BAPI_EMPLCOMM_*}
 * write path end to end (add -&gt; read back -&gt; remove -&gt; read back). It drives the connector's
 * {@link SapHCMConnector#updateDelta} directly rather than through midPoint, because midPoint's REST
 * modify cannot express a dotted attribute local name ({@code PA0105.0005.USRID}) as a text ItemPath.
 *
 * <p><b>This test mutates the target system:</b> it creates and then removes one communication record on
 * PERNR {@code 00000004}, subtype {@code 0005}. It is skipped automatically when
 * {@code src/test/resources/test_hcm.properties} is absent or the HCM system is unreachable, so a normal
 * {@code mvn test} without HCM infrastructure stays green.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class SapHCMWriteLiveTest {

    private static final String PERSON = "P";
    private static final String PERNR = "00000004";
    private static final String SUBTYPE = "0005";
    private static final String WRITE_ATTR = "PA0105." + SUBTYPE + ".USRID";
    private static final String TEST_VALUE = "IDMTEST0005";

    private SapHCMConnector connector;

    @BeforeAll
    void setUp() {
        SapHCMConfiguration cfg = loadConfig();
        assumeTrue(cfg != null, "test_hcm.properties not present - skipping HCM live write test");
        SapHCMConnector c = new SapHCMConnector();
        try {
            c.init(cfg);
        } catch (RuntimeException e) {
            if (SapLiveTestSupport.isSapUnreachable(e)) {
                assumeTrue(false, "HCM SAP not reachable - skipping HCM live write test");
            }
            throw e;
        }
        this.connector = c;
    }

    @AfterAll
    void tearDown() {
        if (connector != null) {
            try {
                if (containsTestValue(readValues())) {
                    removeValue();   // best-effort: never leave the test record behind
                }
            } catch (RuntimeException ignore) {
                // cleanup is best-effort
            }
            connector.dispose();
        }
    }

    @Test
    void testIt0105AddThenDelimitRoundTrip() {
        // clean slate (in case a previous run left the test record) and capture the baseline
        if (containsTestValue(readValues())) {
            removeValue();
        }
        List<String> baseline = readValues();
        assertTrue(!containsTestValue(baseline), "precondition: test value must not be present on subtype " + SUBTYPE);

        // --- add (plain value -> default validity today / 99991231) ---
        addValue();
        List<String> afterAdd = readValues();
        assertEquals(baseline.size() + 1, afterAdd.size(), "one IT0105 record should have been added");
        Map<String, String> record = firstEnvelopeContaining(afterAdd, TEST_VALUE);
        assertTrue(record != null, "the added value should be readable back as an <item> envelope");
        assertEquals(TEST_VALUE, payload(record), "communication value round-trips");
        assertEquals(LocalDate.now().toString(), record.get("BEGDA"), "default BEGDA = today");
        assertEquals("9999-12-31", record.get("ENDDA"), "default ENDDA = high date");

        // --- remove (delimit; a same-day record is deleted, restoring the baseline) ---
        removeValue();
        List<String> afterRemove = readValues();
        assertTrue(!containsTestValue(afterRemove), "the test value should be gone after remove");
        assertEquals(baseline.size(), afterRemove.size(), "record count is back to the baseline");
    }

    // --- connector operations ---------------------------------------------------------------------

    private ConnectorObject readPerson() {
        ConnectorObject[] holder = {null};
        connector.executeQuery(new ObjectClass(PERSON), new SapFilter(PERNR),
                obj -> { holder[0] = obj; return false; }, new OperationOptionsBuilder().build());
        return holder[0];
    }

    /** All values of subtype 0005, from either the USRID or USRID_LONG payload attribute. */
    private List<String> readValues() {
        ConnectorObject o = readPerson();
        List<String> out = new ArrayList<>();
        if (o != null) {
            for (String attr : new String[]{"PA0105." + SUBTYPE + ".USRID", "PA0105." + SUBTYPE + ".USRID_LONG"}) {
                Attribute a = o.getAttributeByName(attr);
                if (a != null && a.getValue() != null) {
                    for (Object v : a.getValue()) {
                        out.add(String.valueOf(v));
                    }
                }
            }
        }
        return out;
    }

    private void addValue() {
        AttributeDelta d = new AttributeDeltaBuilder().setName(WRITE_ATTR).addValueToAdd(TEST_VALUE).build();
        connector.updateDelta(new ObjectClass(PERSON), new Uid(PERNR),
                Collections.singleton(d), new OperationOptionsBuilder().build());
    }

    private void removeValue() {
        AttributeDelta d = new AttributeDeltaBuilder().setName(WRITE_ATTR).addValueToRemove(TEST_VALUE).build();
        connector.updateDelta(new ObjectClass(PERSON), new Uid(PERNR),
                Collections.singleton(d), new OperationOptionsBuilder().build());
    }

    // --- helpers ----------------------------------------------------------------------------------

    private static boolean containsTestValue(List<String> values) {
        return values.stream().anyMatch(v -> v.contains(TEST_VALUE));
    }

    private static Map<String, String> firstEnvelopeContaining(List<String> values, String needle) {
        for (String v : values) {
            if (v.contains(needle) && v.startsWith("<?xml")) {
                try {
                    return new Item(v, true, null).getValues();
                } catch (Exception e) {
                    throw new IllegalStateException("could not parse envelope: " + v, e);
                }
            }
        }
        return null;
    }

    /** The communication value from an envelope, regardless of whether it landed in USRID or USRID_LONG. */
    private static String payload(Map<String, String> envelope) {
        if (envelope.containsKey("USRID")) {
            return envelope.get("USRID");
        }
        return envelope.get("USRID_LONG");
    }

    private static SapHCMConfiguration loadConfig() {
        Properties p = new Properties();
        try (InputStream in = SapHCMWriteLiveTest.class.getClassLoader().getResourceAsStream("test_hcm.properties")) {
            if (in == null) {
                return null;
            }
            p.load(in);
        } catch (Exception e) {
            return null;
        }
        SapHCMConfiguration c = new SapHCMConfiguration();
        if (p.containsKey("loadBalancing")) {
            c.setLoadBalancing(Boolean.parseBoolean(p.getProperty("loadBalancing")));
        }
        c.setHost(p.getProperty("host"));
        if (p.containsKey("port")) {
            c.setPort(p.getProperty("port"));
        }
        if (p.containsKey("logonGroup")) {
            c.setLogonGroup(p.getProperty("logonGroup"));
        }
        c.setSystemId(p.getProperty("r3name"));
        if (p.containsKey("systemNumber")) {
            c.setSystemNumber(p.getProperty("systemNumber"));
        }
        c.setClient(p.getProperty("client"));
        if (p.containsKey("lang")) {
            c.setLang(p.getProperty("lang"));
        }
        c.setUser(p.getProperty("user"));
        c.setPlainPassword(p.getProperty("password"));
        String fm = p.getProperty("functionModules");
        c.setFunctionModules(fm != null && !fm.trim().isEmpty()
                ? fm.split(";")
                : new String[]{"Z_IDM_READ_P as P keys PERNR,OBJID"});
        return c;
    }
}
