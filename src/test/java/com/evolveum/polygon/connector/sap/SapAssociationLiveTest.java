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

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationalAttributes;
import org.identityconnectors.framework.common.objects.Uid;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests for the USER write path on native associations. Goes directly against JCo (no
 * midPoint round-trip) so each test creates a throw-away SAP user, exercises the path under test,
 * verifies via a re-read, and deletes the user. J11 is a dev system - users are still removed in a
 * finally block so a failed test doesn't leave residue.
 *
 * <p>Test users use the {@code ZZTEST_} prefix so they're easy to spot and orphan-purge in SAP GUI
 * (transaction SU01) should a test crash before the finally runs.
 */
public class SapAssociationLiveTest {

    private static final String CONFIG_FILE = "test.properties";
    private static final String USER_PREFIX = "ZZTEST_";
    /** A role that exists on J11 (verified earlier via the SAP_AUDITOR_A shadows). */
    private static final String TEST_ROLE = "SAP_AUDITOR_A";
    /** Initial password for the test users. SAP min length is 8; we never log in as them. */
    private static final String TEST_PASSWORD = "InitPw01!";

    private static Properties props;
    /** Set in {@link #loadProps()}: true only when test.properties is present AND SAP is reachable. */
    private static boolean sapReachable;

    @BeforeAll
    static void loadProps() throws Exception {
        try (InputStream in = SapAssociationLiveTest.class.getClassLoader().getResourceAsStream(CONFIG_FILE)) {
            if (in == null) {
                return;
            }
            props = new Properties();
            props.load(in);
        }
        // test.properties being present only means we know HOW to reach SAP, not that SAP is up. Probe it
        // once so an unreachable SAP skips the tests instead of failing every connection below.
        sapReachable = SapLiveTestSupport.sapReachable(buildConfig());
    }

    /**
     * End-to-end write round-trip: create a USER, assign one role via the native ACTGROUPS
     * attribute, re-read, verify the role is there - both on the new ACTGROUPS reference and on
     * the legacy ACTIVITYGROUPS / ACTIVITYGROUPS.AGR_NAME shortcut. Delete the user at the end.
     */
    @Test
    public void writeRoundTripOnUser() {
        assumeTrue(props != null && sapReachable, "live SAP system not available - skipping write live test");

        SapConnector connector = new SapConnector();
        Uid uid = null;
        try {
            connector.init(buildConfig("USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"));

            String userName = USER_PREFIX + "WRT1";
            uid = createBareUser(connector, userName);

            // Assign role via the native ACTGROUPS attribute.
            Set<Attribute> mods = new LinkedHashSet<>();
            mods.add(AttributeBuilder.build("ACTGROUPS",
                    Collections.singletonList(buildRoleReference(TEST_ROLE))));
            connector.update(new ObjectClass("__ACCOUNT__"), uid, mods, null);

            // Re-read and confirm the role landed on both the new and legacy attributes.
            ConnectorObject read = readUser(connector, uid);
            assertReferenceTargetPresent(read, "ACTGROUPS", TEST_ROLE);
            assertLegacyKeyPresent(read, "ACTIVITYGROUPS.AGR_NAME", TEST_ROLE);

            // Sanity: removing all references clears the assignment.
            mods = new LinkedHashSet<>();
            mods.add(AttributeBuilder.build("ACTGROUPS", Collections.emptyList()));
            connector.update(new ObjectClass("__ACCOUNT__"), uid, mods, null);
            ConnectorObject afterClear = readUser(connector, uid);
            Attribute clearedActGroups = AttributeUtil.find("ACTGROUPS", afterClear.getAttributes());
            assertTrue(clearedActGroups == null
                            || clearedActGroups.getValue() == null
                            || clearedActGroups.getValue().isEmpty(),
                    "ACTGROUPS must be empty after clearing assignments, got: "
                            + (clearedActGroups == null ? "null" : clearedActGroups.getValue()));
        } finally {
            cleanup(connector, uid);
        }
    }

    /**
     * Round-trip on the {@code with} clause: the connector emits FROM_DAT and AGR_TEXT on the
     * reference's identification, sends them through BAPI_USER_ACTGROUPS_ASSIGN, and surfaces them
     * back on the next read. SAP defaults FROM_DAT to "today" when omitted and TO_DAT to
     * "9999-12-31", so we set FROM_DAT to a specific date and assert that date round-trips.
     */
    @Test
    public void withClauseMetadataRoundTrip() {
        assumeTrue(props != null && sapReachable, "live SAP system not available - skipping with-clause live test");

        SapConnector connector = new SapConnector();
        Uid uid = null;
        try {
            connector.init(buildConfig(
                    "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                            + " with FROM_DAT, TO_DAT, AGR_TEXT"));

            String userName = USER_PREFIX + "WRT2";
            uid = createBareUser(connector, userName);

            // SAP stores DATS internally as yyyyMMdd but JCo converts to ISO yyyy-MM-dd for both
            // typed input and typed read-back. Use ISO so the round-trip comparison is unambiguous.
            String fromDat = "2026-01-01";
            String toDat = "9999-12-31";
            ConnectorObjectReference refWithDates = buildRoleReference(TEST_ROLE,
                    AttributeBuilder.build("FROM_DAT", fromDat),
                    AttributeBuilder.build("TO_DAT", toDat));

            Set<Attribute> mods = new LinkedHashSet<>();
            mods.add(AttributeBuilder.build("ACTGROUPS", Collections.singletonList(refWithDates)));
            connector.update(new ObjectClass("__ACCOUNT__"), uid, mods, null);

            ConnectorObject read = readUser(connector, uid);
            ConnectorObjectReference echoed = findReferenceForRole(read, "ACTGROUPS", TEST_ROLE);
            assertNotNull(echoed, "ACTGROUPS reference for " + TEST_ROLE + " must surface after the write");
            String readBackFrom = identificationFieldValue(echoed, "FROM_DAT");
            String readBackTo = identificationFieldValue(echoed, "TO_DAT");
            assertEquals(fromDat, readBackFrom,
                    "FROM_DAT must round-trip through BAPI_USER_ACTGROUPS_ASSIGN");
            assertEquals(toDat, readBackTo,
                    "TO_DAT must round-trip through BAPI_USER_ACTGROUPS_ASSIGN");
        } finally {
            cleanup(connector, uid);
        }
    }

    /**
     * Collision rejection: configuring an association whose {@code as <NAME>} collides with an
     * existing legacy attribute must fail at init() (when the schema build runs) with a clear
     * {@link ConfigurationException} naming the colliding class.
     */
    @Test
    public void collisionRejectionAtValidate() {
        assumeTrue(props != null && sapReachable, "live SAP system not available - skipping collision live test");

        SapConfiguration cfg = buildConfig(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTIVITYGROUPS");
        SapConnector connector = new SapConnector();
        try {
            Throwable thrown = assertThrows(RuntimeException.class, () -> connector.init(cfg),
                    "init must reject the colliding 'as ACTIVITYGROUPS' name");
            // Walk the cause chain looking for the connector's ConfigurationException - midPoint /
            // ConnId may wrap it in ConnectorIOException or similar before it surfaces.
            Throwable cur = thrown;
            ConfigurationException cfgEx = null;
            while (cur != null) {
                if (cur instanceof ConfigurationException) {
                    cfgEx = (ConfigurationException) cur;
                    break;
                }
                cur = cur.getCause();
            }
            assertNotNull(cfgEx, "expected a ConfigurationException in the cause chain, got: " + thrown);
            String msg = cfgEx.getMessage();
            assertTrue(msg != null && msg.contains("ACTIVITYGROUPS"),
                    "collision error must name the colliding attribute; got: " + msg);
        } finally {
            try { connector.dispose(); } catch (Exception ignore) {}
        }
    }

    // --- helpers --------------------------------------------------------------------------------

    private static SapConfiguration buildConfig(String... assocLines) {
        SapConfiguration c = new SapConfiguration();
        if (props.containsKey("loadBalancing")) {
            c.setLoadBalancing(Boolean.parseBoolean(props.getProperty("loadBalancing")));
        }
        c.setHost(props.getProperty("host"));
        if (props.containsKey("port")) {
            c.setPort(props.getProperty("port"));
        }
        c.setUser(props.getProperty("user"));
        c.setPlainPassword(props.getProperty("password"));
        if (props.containsKey("logonGroup")) {
            c.setLogonGroup(props.getProperty("logonGroup"));
        }
        c.setSystemId(props.getProperty("r3name"));
        if (props.containsKey("systemNumber")) {
            c.setSystemNumber(props.getProperty("systemNumber"));
        }
        c.setClient(props.getProperty("client"));
        if (props.containsKey("lang")) {
            c.setLang(props.getProperty("lang"));
        }
        c.setTestBapiFunctionPermission(Boolean.FALSE);
        c.setAssociations(assocLines);
        return c;
    }

    /**
     * Minimal SAP user create: Name (the SAP USERNAME) + ADDRESS.LASTNAME + an initial password.
     * BAPI_USER_CREATE1 requires LASTNAME and a non-empty password (else returns error 290).
     */
    private static Uid createBareUser(SapConnector connector, String userName) {
        Set<Attribute> attrs = new LinkedHashSet<>();
        attrs.add(AttributeBuilder.build(Name.NAME, userName));
        attrs.add(AttributeBuilder.build("ADDRESS.LASTNAME", "Assoc Test"));
        attrs.add(AttributeBuilder.build(OperationalAttributes.PASSWORD_NAME,
                new GuardedString(TEST_PASSWORD.toCharArray())));
        Uid uid = connector.create(new ObjectClass("__ACCOUNT__"), attrs, null);
        assertNotNull(uid, "create must return a Uid for the new user");
        return uid;
    }

    private static ConnectorObject readUser(SapConnector connector, Uid uid) {
        // Account queries go through BAPI_USER_GET_DETAIL via SapFilter#byNameEquals (NOT
        // getBasicByNameEquals - that's the tables/profile path), which needs option=EQ,
        // parameter=USERNAME, value=<userName>. setByUsernameEquals wires those up.
        SapFilter filter = new SapFilter();
        filter.setByUsernameEquals(uid.getUidValue());
        List<ConnectorObject> found = new ArrayList<>();
        connector.executeQuery(new ObjectClass("__ACCOUNT__"), filter,
                obj -> { found.add(obj); return true; },
                null);
        assertEquals(1, found.size(),
                "expected exactly one USER for uid " + uid.getUidValue() + ", got " + found.size());
        return found.get(0);
    }

    private static ConnectorObjectReference buildRoleReference(String roleName, Attribute... extras) {
        Set<Attribute> attrs = new LinkedHashSet<>();
        attrs.add(new Name(roleName));
        if (extras != null) {
            attrs.addAll(java.util.Arrays.asList(extras));
        }
        return new ConnectorObjectReference(new ConnectorObjectIdentification(
                new ObjectClass("ACTIVITYGROUP"), attrs));
    }

    private static void assertReferenceTargetPresent(ConnectorObject obj, String attrName, String expectedTarget) {
        Attribute attr = AttributeUtil.find(attrName, obj.getAttributes());
        assertNotNull(attr, "expected attribute " + attrName + " on " + obj.getName().getNameValue());
        List<Object> values = attr.getValue();
        assertNotNull(values);
        boolean found = false;
        for (Object v : values) {
            if (!(v instanceof ConnectorObjectReference)) continue;
            String name = identificationFieldValue((ConnectorObjectReference) v, Name.NAME);
            if (expectedTarget.equals(name)) {
                found = true;
                break;
            }
        }
        assertTrue(found, "expected " + attrName + " to contain a reference to " + expectedTarget
                + "; got: " + values);
    }

    private static void assertLegacyKeyPresent(ConnectorObject obj, String attrName, String expectedKey) {
        Attribute attr = AttributeUtil.find(attrName, obj.getAttributes());
        assertNotNull(attr, "expected legacy attribute " + attrName);
        assertTrue(attr.getValue() != null && attr.getValue().contains(expectedKey),
                "expected legacy " + attrName + " to contain " + expectedKey + "; got: " + attr.getValue());
    }

    private static ConnectorObjectReference findReferenceForRole(ConnectorObject obj, String attrName, String role) {
        Attribute attr = AttributeUtil.find(attrName, obj.getAttributes());
        if (attr == null || attr.getValue() == null) {
            return null;
        }
        for (Object v : attr.getValue()) {
            if (!(v instanceof ConnectorObjectReference)) continue;
            ConnectorObjectReference ref = (ConnectorObjectReference) v;
            if (role.equals(identificationFieldValue(ref, Name.NAME))) {
                return ref;
            }
        }
        return null;
    }

    private static String identificationFieldValue(ConnectorObjectReference ref, String fieldName) {
        if (ref.getValue() == null) return null;
        Attribute a = AttributeUtil.find(fieldName, ref.getValue().getAttributes());
        return a == null ? null : AttributeUtil.getStringValue(a);
    }

    private static void cleanup(SapConnector connector, Uid uid) {
        if (uid != null) {
            try {
                connector.delete(new ObjectClass("__ACCOUNT__"), uid, null);
            } catch (Exception e) {
                System.err.println("cleanup: failed to delete " + uid.getUidValue() + ": " + e);
            }
        }
        try { connector.dispose(); } catch (Exception ignore) {}
    }
}
