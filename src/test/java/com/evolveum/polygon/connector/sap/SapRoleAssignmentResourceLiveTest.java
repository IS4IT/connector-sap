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
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.Uid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Role assignments with validity dates through midPoint, on a resource in lifecycle state {@code active}. The
 * "SAP side" of each test is changed and checked directly with a connector instance.
 *
 * <p>Needs the Docker rig with midPoint 4.11 or later (see {@code docker/README.md}); skipped otherwise. The
 * SAP user is deleted after each test, the midPoint objects are left for inspection until the next run.
 */
public class SapRoleAssignmentResourceLiveTest {

    private static final String USER_NAME = "ZZTEST_MPROL";
    private static final String RESOURCE_OID = "5a900000-0000-4000-8000-000000000003";
    private static final String NS_COMMON = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String NS_TYPES = "http://prism.evolveum.com/xml/ns/public/types-3";
    private static final ObjectClass ACCOUNT = ObjectClass.ACCOUNT;
    private static final LocalDate TODAY = LocalDate.now();

    private static boolean rigAvailable;
    private static String roleA;
    private static String roleB;
    private static String roleOidA;
    private static String roleOidB;

    private SapConnector sap;
    private Uid uid;
    private String userOid;

    @BeforeAll
    static void prepareMidPoint() throws Exception {
        SapAssociationLiveTest.loadProps();
        SapResourceLiveTest.connectToRig(false);
        rigAvailable = SapAssociationLiveTest.isSapReachable() && SapResourceLiveTest.isRigAvailable()
                && isMidPoint411OrLater();
        if (!rigAvailable) {
            return;
        }
        deleteByName("users", USER_NAME);
        importObject("resources", resource("role-assignments-resource.xml")
                .replace("@TEMPLATE_OID@", SapResourceLiveTest.getTemplateOid()));
        String archetypes = resource("role-assignments-archetypes.xml");
        for (String archetype : archetypes.split("(?=<archetype )")) {
            if (archetype.startsWith("<archetype ")) {
                String xml = archetype.substring(0, archetype.indexOf("</archetype>") + "</archetype>".length())
                        .replaceFirst("<archetype ", "<archetype xmlns=\"" + NS_COMMON + "\" ");
                importObject("archetypes", xml);
            }
        }
        HttpResponse<String> test = send("POST", "/resources/" + RESOURCE_OID + "/test", null);
        assertEquals("success", SapResourceLiveTest.xpathString(SapResourceLiveTest.parse(test.body()),
                "/*/*[local-name()='status'][1]"), test.body());

        SapConnector connector = connect();
        try {
            List<String> roles = new ArrayList<>();
            connector.executeQuery(new ObjectClass("ACTIVITYGROUP"), null, object -> {
                roles.add(object.getName().getNameValue());
                return roles.size() < 2;
            }, null);
            roleA = roles.get(0);
            roleB = roles.get(1);
        } finally {
            connector.dispose();
        }
        roleOidA = importRole(roleA);
        roleOidB = importRole(roleB);
    }

    @BeforeEach
    void createSapUser() {
        assumeTrue(rigAvailable, "midPoint 4.11 test rig or SAP not available - skipping");
        sap = connect();
        uid = SapAssociationLiveTest.createBareUser(sap, USER_NAME);
    }

    @AfterEach
    void deleteUsers() throws Exception {
        if (rigAvailable) {
            deleteByName("users", USER_NAME);
        }
        if (sap != null) {
            SapAssociationLiveTest.cleanup(sap, uid);
        }
    }

    @Test
    public void overlappingAssignments_inBothDirections() throws Exception {
        RoleAssignment first = assignment(roleA, -10, 100);
        RoleAssignment overlapping = assignment(roleA, -5, 200);
        changeInSap(List.of(first, overlapping), List.of());

        importUser();
        assertInMidPoint("import", first, overlapping);
        assertInSap("import", first, overlapping);

        RoleAssignment third = assignment(roleB, -1, 50);
        modifyUser("add", "assignment", assignmentValue(roleOidB, third));
        assertInSap("add in midPoint", first, overlapping, third);
        assertInMidPoint("add in midPoint", first, overlapping, third);

        RoleAssignment extended = assignment(roleB, -1, 60);
        modifyUser("replace", "assignment[" + assignmentId(third) + "]/activation/validTo", validToValue(extended));
        assertInSap("change the end date in midPoint", first, overlapping, extended);
        assertInMidPoint("change the end date in midPoint", first, overlapping, extended);

        modifyUser("delete", "assignment", "<t:value id=\"" + assignmentId(overlapping) + "\"/>");
        assertInSap("delete in midPoint", first, extended);
        assertInMidPoint("delete in midPoint", first, extended);

        RoleAssignment openEnded = RoleAssignment.of(roleA, TODAY.minusDays(3).toString(), null);
        changeInSap(List.of(openEnded), List.of(first));
        for (int run = 1; run <= 3; run++) {
            importUser();
            assertInMidPoint("change in SAP, import " + run, extended, openEnded);
            assertInSap("change in SAP, import " + run, extended, openEnded);
        }
    }

    @Test
    public void expiredAndFutureAssignments_areKept() throws Exception {
        RoleAssignment expired = assignment(roleA, -100, -50);
        RoleAssignment future = assignment(roleA, 50, 100);
        changeInSap(List.of(expired, future), List.of());

        importUser();
        assertInMidPoint("import", expired, future);

        RoleAssignment current = assignment(roleA, -1, 10);
        modifyUser("add", "assignment", assignmentValue(roleOidA, current));
        assertInSap("add in midPoint", expired, future, current);
        assertInMidPoint("add in midPoint", expired, future, current);

        modifyUser("delete", "assignment", "<t:value id=\"" + assignmentId(future) + "\"/>");
        assertInSap("delete the future assignment in midPoint", expired, current);
        assertInMidPoint("delete the future assignment in midPoint", expired, current);
    }

    /** The outbound mapping owns all assignments, so midPoint must read those from SAP before it writes. */
    @Test
    public void assignmentAddedInSapSinceLastImport_survivesChangeInMidPoint() throws Exception {
        RoleAssignment imported = assignment(roleA, -10, 100);
        changeInSap(List.of(imported), List.of());
        importUser();
        assertInMidPoint("import", imported);

        RoleAssignment addedInSap = assignment(roleA, -5, 200);
        changeInSap(List.of(addedInSap), List.of());

        RoleAssignment addedInMidPoint = assignment(roleB, -1, 50);
        modifyUser("add", "assignment", assignmentValue(roleOidB, addedInMidPoint));
        assertInSap("add in midPoint", imported, addedInSap, addedInMidPoint);
        assertInMidPoint("add in midPoint", imported, addedInSap, addedInMidPoint);
    }

    /** SAP would use the current date as start, and midPoint could not match the two assignments afterwards. */
    @Test
    public void assignmentWithoutStartDate_isRejected() throws Exception {
        RoleAssignment imported = assignment(roleA, -10, 100);
        changeInSap(List.of(imported), List.of());
        importUser();

        AssertionError error = assertThrows(AssertionError.class, () -> modifyUser("add", "assignment",
                "<t:value><c:targetRef oid=\"" + roleOidB + "\" type=\"c:RoleType\"/></t:value>"));
        assertTrue(error.getMessage().contains("from-outbound"), error.getMessage());
        assertInSap("add without start date", imported);
        assertInMidPoint("add without start date", imported);
    }

    @Test
    public void openEndedAssignment_canBeLimitedInMidPoint() throws Exception {
        RoleAssignment openEnded = RoleAssignment.of(roleA, TODAY.minusDays(10).toString(), null);
        changeInSap(List.of(openEnded), List.of());
        importUser();
        assertInMidPoint("import", openEnded);

        RoleAssignment limited = assignment(roleA, -10, 30);
        modifyUser("replace", "assignment[" + assignmentId(openEnded) + "]/activation/validTo", validToValue(limited));
        assertInSap("limit in midPoint", limited);
        assertInMidPoint("limit in midPoint", limited);
    }

    @Test
    public void startDate_canBeChangedInMidPoint() throws Exception {
        RoleAssignment imported = assignment(roleA, -10, 100);
        RoleAssignment other = assignment(roleB, -10, 100);
        changeInSap(List.of(imported, other), List.of());
        importUser();

        RoleAssignment later = assignment(roleA, -5, 100);
        modifyUser("replace", "assignment[" + assignmentId(imported) + "]/activation/validFrom",
                "<t:value xsi:type=\"xsd:dateTime\">" + later.from() + "T00:00:00Z</t:value>");
        assertInSap("change the start date in midPoint", later, other);
        assertInMidPoint("change the start date in midPoint", later, other);

        importUser();
        assertInSap("import", later, other);
        assertInMidPoint("import", later, other);
    }

    // --- SAP side --------------------------------------------------------------------------------

    private static SapConnector connect() {
        SapConnector connector = new SapConnector();
        connector.init(SapAssociationLiveTest.buildConfig());
        return connector;
    }

    private void changeInSap(List<RoleAssignment> add, List<RoleAssignment> remove) {
        sap.updateDelta(ACCOUNT, uid, Set.of(AttributeDeltaBuilder.build("ACTIVITYGROUPS",
                add.stream().map(SapRoleAssignmentResourceLiveTest::toItem).toList(),
                remove.stream().map(SapRoleAssignmentResourceLiveTest::toItem).toList())), null);
    }

    private static String toItem(RoleAssignment assignment) {
        return "<item><AGR_NAME>" + assignment.role() + "</AGR_NAME><FROM_DAT>" + assignment.from()
                + "</FROM_DAT><TO_DAT>" + assignment.to() + "</TO_DAT></item>";
    }

    private void assertInSap(String step, RoleAssignment... expected) {
        Attribute stored = SapAssociationLiveTest.readUser(sap, uid).getAttributeByName("ACTIVITYGROUPS");
        assertAssignments("SAP after: " + step, AccountDeltas.toRoleAssignments(Set.of(stored)), expected);
    }

    private static void assertAssignments(String message, List<RoleAssignment> actual, RoleAssignment... expected) {
        assertEquals(Set.of(expected), Set.copyOf(actual), message);
        assertEquals(expected.length, actual.size(), message + ", duplicates in " + actual);
    }

    // --- midPoint side ---------------------------------------------------------------------------

    private void importUser() throws Exception {
        importShadow("USER", USER_NAME);
        userOid = findOidByName("users", USER_NAME);
        assertNotNull(userOid, "user was not created by the import");
    }

    private static String importRole(String role) throws Exception {
        importShadow("ACTIVITYGROUP", role);
        String oid = findOidByName("roles", role);
        assertNotNull(oid, "role " + role + " was not created by the import");
        return oid;
    }

    private static void importShadow(String objectClass, String name) throws Exception {
        String shadowOid = findOid("shadows", "resourceRef matches (oid = \"" + RESOURCE_OID
                + "\") and objectClass = \"ri:" + objectClass + "\" and attributes/icfs:name = \"" + name + "\"");
        assertNotNull(shadowOid, objectClass + " " + name + " was not found on the resource");
        assertSuccess(send("POST", "/shadows/" + shadowOid + "/import", null));
    }

    private void assertInMidPoint(String step, RoleAssignment... expected) throws Exception {
        List<RoleAssignment> actual = new ArrayList<>();
        for (Element assignment : roleAssignments()) {
            actual.add(toRoleAssignment(assignment));
        }
        assertAssignments("midPoint after: " + step, actual, expected);
    }

    private String assignmentId(RoleAssignment wanted) throws Exception {
        for (Element assignment : roleAssignments()) {
            if (toRoleAssignment(assignment).equals(wanted)) {
                return assignment.getAttribute("id");
            }
        }
        throw new AssertionError("no assignment for " + wanted);
    }

    private List<Element> roleAssignments() throws Exception {
        NodeList nodes = SapResourceLiveTest.xpathNodes(getUser(),
                "/*/*[local-name()='assignment'][*[local-name()='targetRef'][contains(@type,'RoleType')]]");
        List<Element> assignments = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            assignments.add((Element) nodes.item(i));
        }
        return assignments;
    }

    private Document getUser() throws Exception {
        HttpResponse<String> response = send("GET", "/users/" + userOid, null);
        assertEquals(200, response.statusCode(), response.body());
        return SapResourceLiveTest.parse(response.body());
    }

    private static RoleAssignment toRoleAssignment(Element assignment) {
        Element targetRef = (Element) assignment.getElementsByTagNameNS("*", "targetRef").item(0);
        String role = targetRef.getAttribute("oid").equals(roleOidA) ? roleA : roleB;
        return RoleAssignment.of(role, date(assignment, "validFrom"), date(assignment, "validTo"));
    }

    private static String date(Element assignment, String name) {
        NodeList nodes = assignment.getElementsByTagNameNS(NS_COMMON, name);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent().substring(0, 10);
    }

    private static String assignmentValue(String roleOid, RoleAssignment assignment) {
        return "<t:value><c:targetRef oid=\"" + roleOid + "\" type=\"c:RoleType\"/><c:activation><c:validFrom>"
                + assignment.from() + "T00:00:00Z</c:validFrom><c:validTo>" + assignment.to()
                + "T23:59:59Z</c:validTo></c:activation></t:value>";
    }

    private static String validToValue(RoleAssignment assignment) {
        return "<t:value xsi:type=\"xsd:dateTime\">" + assignment.to() + "T23:59:59Z</t:value>";
    }

    private void modifyUser(String type, String path, String value) throws Exception {
        assertSuccess(send("PATCH", "/users/" + userOid, "<objectModification"
                + " xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/api-types-3\""
                + " xmlns:c=\"" + NS_COMMON + "\" xmlns:t=\"" + NS_TYPES + "\""
                + " xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\""
                + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<itemDelta><t:modificationType>" + type + "</t:modificationType><t:path>c:" + path.replace("/", "/c:") + "</t:path>"
                + value + "</itemDelta></objectModification>"));
    }

    /** The example configuration uses MEL scripts, which midPoint 4.10 does not know. */
    private static boolean isMidPoint411OrLater() throws Exception {
        HttpResponse<String> response = send("GET", "/nodes", null);
        assertEquals(200, response.statusCode(), response.body());
        String version = SapResourceLiveTest.xpathString(SapResourceLiveTest.parse(response.body()),
                "string(//*[local-name()='build']/*[local-name()='version'])");
        String[] parts = version.split("[.-]");
        int major = Integer.parseInt(parts[0]);
        return major > 4 || major == 4 && Integer.parseInt(parts[1]) >= 11;
    }

    // --- REST helpers ----------------------------------------------------------------------------

    private static RoleAssignment assignment(String role, int fromDays, int toDays) {
        return RoleAssignment.of(role, TODAY.plusDays(fromDays).toString(), TODAY.plusDays(toDays).toString());
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        return SapResourceLiveTest.send(method, path, body, body == null ? null : "application/xml");
    }

    /** midPoint reports a partial or handled error with HTTP status 250 or 240. */
    private static void assertSuccess(HttpResponse<String> response) throws Exception {
        if (!Set.of(200, 201, 204).contains(response.statusCode())) {
            NodeList messages = SapResourceLiveTest.xpathNodes(SapResourceLiveTest.parse(response.body()),
                    "//*[local-name()='message']");
            Set<String> texts = new LinkedHashSet<>();
            for (int i = 0; i < messages.getLength(); i++) {
                texts.add(messages.item(i).getTextContent());
            }
            fail("HTTP " + response.statusCode() + " - " + String.join("\n", texts));
        }
    }

    private static void importObject(String type, String xml) throws Exception {
        HttpResponse<String> response = send("POST", "/" + type + "?options=overwrite", xml);
        // resource and archetypes refer to each other, so the first import reports a missing reference (240)
        if (response.statusCode() != 240) {
            assertSuccess(response);
        }
    }

    private static void deleteByName(String type, String name) throws Exception {
        String oid = findOidByName(type, name);
        if (oid != null) {
            // raw: the SAP user is already gone, so nothing is to be provisioned
            send("DELETE", "/" + type + "/" + oid + "?options=raw", null);
        }
    }

    private static String findOidByName(String type, String name) throws Exception {
        return findOid(type, "name = \"" + name + "\"");
    }

    private static String findOid(String type, String filter) throws Exception {
        String query = "<query xmlns=\"http://prism.evolveum.com/xml/ns/public/query-3\""
                + " xmlns:ri=\"http://midpoint.evolveum.com/xml/ns/public/resource/instance-3\""
                + " xmlns:icfs=\"http://midpoint.evolveum.com/xml/ns/public/connector/icf-1/resource-schema-3\">"
                + "<filter><text>" + filter + "</text></filter></query>";
        HttpResponse<String> response = send("POST", "/" + type + "/search", query);
        assertEquals(200, response.statusCode(), response.body());
        String oid = SapResourceLiveTest.xpathString(SapResourceLiveTest.parse(response.body()),
                "string(//*[local-name()='object']/@oid)");
        return oid.isEmpty() ? null : oid;
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = SapRoleAssignmentResourceLiveTest.class.getResourceAsStream("/midpoint/" + name)) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
