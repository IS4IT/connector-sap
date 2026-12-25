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
    private static final String BUSINESS_ROLE_OID = "5a900000-0000-4000-8000-000000000004";
    /** Includes the business role and role B. */
    private static final String JOB_ROLE_OID = "5a900000-0000-4000-8000-000000000006";
    /** Includes the job role, so role A is three levels down. */
    private static final String DEPARTMENT_ROLE_OID = "5a900000-0000-4000-8000-000000000007";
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
        importObject("functionLibraries", resource("role-assignments-library.xml"));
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
        importIncludingRole(BUSINESS_ROLE_OID, "business", roleOidA);
        importIncludingRole(JOB_ROLE_OID, "job", BUSINESS_ROLE_OID, roleOidB);
        importIncludingRole(DEPARTMENT_ROLE_OID, "department", JOB_ROLE_OID);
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

    // --- business roles: the business role includes role A ---

    @Test
    public void businessRole_isAssignedAndRemoved() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        assertInSap("add the business role", business);
        for (int run = 1; run <= 2; run++) {
            importUser();
            assertInSap("import " + run, business);
            assertInMidPoint("import " + run);
            assertHasBusinessRole("import " + run, business);
        }

        removeBusinessRole();
        assertInSap("remove the business role");
        assertInMidPoint("remove the business role");
    }

    @Test
    public void businessRole_datesCanBeChanged() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));

        RoleAssignment shorter = assignment(roleA, -10, 50);
        modifyUser("replace", "assignment[" + businessAssignmentId() + "]/activation/validTo", validToValue(shorter));
        assertInSap("change the end date", shorter);
        importUser();
        assertInSap("import", shorter);
        assertInMidPoint("import");
        assertHasBusinessRole("import", shorter);
    }

    @Test
    public void businessRole_doesNotTouchDirectAssignmentsOfTheSameRole() throws Exception {
        RoleAssignment direct = assignment(roleA, -5, 200);
        changeInSap(List.of(direct), List.of());
        importUser();
        assertInMidPoint("import", direct);

        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        assertInSap("add the business role", direct, business);
        assertInMidPoint("add the business role", direct);

        removeBusinessRole();
        assertInSap("remove the business role", direct);
        assertInMidPoint("remove the business role", direct);
    }

    @Test
    public void businessRole_directAssignmentAddedInSap_isImported() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        RoleAssignment direct = assignment(roleA, -5, 200);
        changeInSap(List.of(direct), List.of());
        for (int run = 1; run <= 2; run++) {
            importUser();
            assertInSap("import " + run, business, direct);
            assertInMidPoint("import " + run, direct);
            assertHasBusinessRole("import " + run, business);
        }

        removeBusinessRole();
        assertInSap("remove the business role", direct);
        assertInMidPoint("remove the business role", direct);
    }

    /** SAP has only one assignment then, which has to stay until both are gone. */
    @Test
    public void businessRole_andDirectAssignmentWithTheSameDates() throws Exception {
        importUser();
        RoleAssignment same = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, same));
        modifyUser("add", "assignment", assignmentValue(roleOidA, same));
        assertInSap("add both", same);
        importUser();
        assertInMidPoint("import", same);
        assertHasBusinessRole("import", same);

        removeBusinessRole();
        assertInSap("remove the business role", same);
        assertInMidPoint("remove the business role", same);

        modifyUser("delete", "assignment", "<t:value id=\"" + assignmentId(same) + "\"/>");
        assertInSap("remove the direct assignment");
        assertInMidPoint("remove the direct assignment");
    }

    @Test
    public void businessRole_assignmentRemovedInSap_isRestored() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        importUser();

        changeInSap(List.of(), List.of(business));
        importUser();
        assertHasBusinessRole("import", business);
        assertInMidPoint("import");
        reconcileUser();
        assertInSap("reconciliation", business);
        assertInMidPoint("reconciliation");
        assertHasBusinessRole("reconciliation", business);
    }

    @Test
    public void businessRole_inTheFutureOrExpired() throws Exception {
        importUser();
        for (RoleAssignment business : List.of(assignment(roleA, 20, 100), assignment(roleA, -100, -20))) {
            modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
            assertInMidPoint("add " + business);
            for (int run = 1; run <= 2; run++) {
                importUser();
                assertInMidPoint("import " + run + " with " + business);
                assertHasBusinessRole("import " + run, business);
            }
            removeBusinessRole();
            assertInSap("remove " + business);
            assertInMidPoint("remove " + business);
        }
    }

    @Test
    public void nestedBusinessRole_withSeveralSapRoles() throws Exception {
        importUser();
        RoleAssignment a = assignment(roleA, -10, 100);
        RoleAssignment b = assignment(roleB, -10, 100);
        modifyUser("add", "assignment", assignmentValue(DEPARTMENT_ROLE_OID, a));
        RoleAssignment direct = assignment(roleB, -5, 200);
        changeInSap(List.of(direct), List.of());
        for (int run = 1; run <= 2; run++) {
            importUser();
            assertInSap("import " + run, a, b, direct);
            assertInMidPoint("import " + run, direct);
        }

        removeAssignmentOf(DEPARTMENT_ROLE_OID);
        assertInSap("remove the department role", direct);
        assertInMidPoint("remove the department role", direct);
    }

    @Test
    public void twoBusinessRoles_withTheSameSapRole() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        RoleAssignment job = assignment(roleA, -5, 50);
        RoleAssignment jobB = assignment(roleB, -5, 50);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        modifyUser("add", "assignment", assignmentValue(JOB_ROLE_OID, job));
        importUser();
        assertInSap("add both", business, job, jobB);
        assertInMidPoint("add both");

        removeBusinessRole();
        assertInSap("remove the business role", job, jobB);
        importUser();
        assertInMidPoint("remove the business role");

        removeAssignmentOf(JOB_ROLE_OID);
        assertInSap("remove the job role");
        assertInMidPoint("remove the job role");
    }

    @Test
    public void businessRole_startDateCanBeChanged() throws Exception {
        importUser();
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, assignment(roleA, -10, 100)));
        RoleAssignment later = assignment(roleA, 5, 100);
        modifyUser("replace", "assignment[" + businessAssignmentId() + "]/activation/validFrom",
                "<t:value xsi:type=\"xsd:dateTime\">" + later.from() + "T00:00:00Z</t:value>");
        // midPoint removes an assignment that is no longer valid and adds it again with the next import
        importUser();
        assertInSap("import", later);
        assertInMidPoint("import");
        assertHasBusinessRole("import", later);
    }

    /** SAP has the assignment already, but midPoint has not imported it yet. */
    @Test
    public void businessRole_directAssignmentAddedOnBothSides() throws Exception {
        importUser();
        RoleAssignment business = assignment(roleA, -10, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        RoleAssignment direct = assignment(roleA, -5, 200);
        changeInSap(List.of(direct), List.of());
        modifyUser("add", "assignment", assignmentValue(roleOidA, direct));
        importUser();
        assertInSap("add in midPoint", business, direct);
        assertInMidPoint("add in midPoint", direct);
    }

    /** SAP user names are upper case. */
    @Test
    public void businessRole_userNameInLowerCase() throws Exception {
        importUser();
        modifyUser("replace", "name", "<t:value>" + USER_NAME.toLowerCase() + "</t:value>");
        RoleAssignment business = assignment(roleA, 20, 100);
        modifyUser("add", "assignment", assignmentValue(BUSINESS_ROLE_OID, business));
        RoleAssignment direct = assignment(roleA, -5, 200);
        changeInSap(List.of(direct), List.of());
        reconcileUser();
        reconcileUser();
        assertInSap("reconcile", business, direct);
        assertInMidPoint("reconcile", direct);
        modifyUser("replace", "name", "<t:value>" + USER_NAME + "</t:value>");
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

    private static void importIncludingRole(String oid, String name, String... includedRoleOids) throws Exception {
        StringBuilder xml = new StringBuilder("<role xmlns=\"" + NS_COMMON + "\" oid=\"" + oid + "\">"
                + "<name>zz-test-sap-" + name + "-role</name>");
        for (String included : includedRoleOids) {
            xml.append("<inducement><targetRef oid=\"").append(included).append("\" type=\"RoleType\"/></inducement>");
        }
        importObject("roles", xml.append("</role>").toString());
    }

    private static void importShadow(String objectClass, String name) throws Exception {
        String shadowOid = findOid("shadows", "resourceRef matches (oid = \"" + RESOURCE_OID
                + "\") and objectClass = \"ri:" + objectClass + "\" and attributes/icfs:name = \"" + name + "\"");
        assertNotNull(shadowOid, objectClass + " " + name + " was not found on the resource");
        assertSuccess(send("POST", "/shadows/" + shadowOid + "/import", null));
    }

    private void assertInMidPoint(String step, RoleAssignment... expected) throws Exception {
        assertEquals(0, SapResourceLiveTest.xpathNodes(getUser(),
                "/*/*[local-name()='assignment'][not(*[local-name()='targetRef'])]").getLength(),
                "empty assignments in midPoint after: " + step);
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
            Element assignment = (Element) nodes.item(i);
            if (Set.of(roleOidA, roleOidB).contains(targetOid(assignment))) {
                assignments.add(assignment);
            }
        }
        return assignments;
    }

    private Element businessAssignment(String businessRoleOid) throws Exception {
        NodeList nodes = SapResourceLiveTest.xpathNodes(getUser(), "/*/*[local-name()='assignment']"
                + "[*[local-name()='targetRef'][@oid='" + businessRoleOid + "']]");
        assertEquals(1, nodes.getLength(), "assignments of the business role");
        return (Element) nodes.item(0);
    }

    private String businessAssignmentId() throws Exception {
        return businessAssignment(BUSINESS_ROLE_OID).getAttribute("id");
    }

    private void removeBusinessRole() throws Exception {
        removeAssignmentOf(BUSINESS_ROLE_OID);
    }

    private void removeAssignmentOf(String businessRoleOid) throws Exception {
        modifyUser("delete", "assignment",
                "<t:value id=\"" + businessAssignment(businessRoleOid).getAttribute("id") + "\"/>");
    }

    private void assertHasBusinessRole(String step, RoleAssignment expected) throws Exception {
        Element assignment = businessAssignment(BUSINESS_ROLE_OID);
        assertEquals(expected.from(), date(assignment, "validFrom"), "start of the business role after: " + step);
        assertEquals(expected.to(), date(assignment, "validTo"), "end of the business role after: " + step);
    }

    private static String targetOid(Element assignment) {
        return ((Element) assignment.getElementsByTagNameNS("*", "targetRef").item(0)).getAttribute("oid");
    }

    private Document getUser() throws Exception {
        HttpResponse<String> response = send("GET", "/users/" + userOid, null);
        assertEquals(200, response.statusCode(), response.body());
        return SapResourceLiveTest.parse(response.body());
    }

    private static RoleAssignment toRoleAssignment(Element assignment) {
        String role = targetOid(assignment).equals(roleOidA) ? roleA : roleB;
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
        patchUser("", "<itemDelta><t:modificationType>" + type + "</t:modificationType><t:path>c:"
                + path.replace("/", "/c:") + "</t:path>" + value + "</itemDelta>");
    }

    private void reconcileUser() throws Exception {
        patchUser("?options=reconcile", "");
    }

    private void patchUser(String options, String itemDelta) throws Exception {
        assertSuccess(send("PATCH", "/users/" + userOid + options, "<objectModification"
                + " xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/api-types-3\""
                + " xmlns:c=\"" + NS_COMMON + "\" xmlns:t=\"" + NS_TYPES + "\""
                + " xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\""
                + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + itemDelta + "</objectModification>"));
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
