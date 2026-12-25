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

import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.SyncToken;
import org.identityconnectors.framework.common.objects.Uid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests for changing role assignments with validity dates. Every test works on its own throw-away
 * {@code ZZTEST_ROLES} user, which is deleted afterwards. Role and group names are taken from the SAP system.
 * The tests with roles from HR use existing users instead and only add and remove direct roles.
 */
public class SapRoleAssignmentLiveTest {

    private static final ObjectClass ACCOUNT = ObjectClass.ACCOUNT;
    private static final String USER_NAME = "ZZTEST_ROLES";
    private static final String ASSOCIATION = "ACTGROUPS";
    private static final String ASSOCIATION_WITH_DATES = "ROLE_ASSIGNMENTS";
    private static final LocalDate TODAY = LocalDate.now();
    /** Composite role delivered by SAP. */
    private static final String COMPOSITE_ROLE = "SAP_BC_TWB_DEVELOPER";
    /**
     * Existing user that holds a position (relationship {@code S A008 US}). The position has a composite and a single
     * role ({@code S B007 AG}), which the SAP user comparison {@code PFCG_TIME_DEPENDENCY} has assigned to the user.
     */
    private static final String HR_POSITION_USER = "ZZTEST_HR";
    /** The same for a person on a position: the user is linked to the person by infotype 0105, subtype 0001. */
    private static final String HR_PERSON_USER = "ZZTEST_HR_P";

    private static boolean sapReachable;

    private SapConnector connector;
    private Uid uid;
    private String roleA;
    private String roleB;

    // the same role several times: two overlapping periods, one expired, one in the future
    private RoleAssignment first;
    private RoleAssignment overlapping;
    private RoleAssignment expired;
    private RoleAssignment future;

    @BeforeAll
    static void checkSap() throws Exception {
        SapAssociationLiveTest.loadProps();
        sapReachable = SapAssociationLiveTest.isSapReachable();
    }

    @BeforeEach
    void createUser() {
        assumeTrue(sapReachable, "live SAP system not available - skipping role assignment live test");
        connector = new SapConnector();
        connector.init(buildConfig());

        List<String> roles = firstNames("ACTIVITYGROUP", 2);
        roleA = roles.get(0);
        roleB = roles.get(1);
        first = assignment(roleA, -10, 100);
        overlapping = assignment(roleA, -5, 200);
        expired = assignment(roleA, -300, -200);
        future = assignment(roleA, 300, 400);

        uid = SapAssociationLiveTest.createBareUser(connector, USER_NAME);
    }

    @AfterEach
    void deleteUser() {
        if (connector != null) {
            SapAssociationLiveTest.cleanup(connector, uid);
        }
    }

    @Test
    public void addingAndRemovingOneAssignment_keepsAllOthers() {
        add(first, overlapping, expired, future);
        assertAssignments(first, overlapping, expired, future);

        // another role by name, as midPoint sends it for an association
        updateDelta(AttributeDeltaBuilder.build(ASSOCIATION,
                List.of(SapAssociationLiveTest.buildRoleReference(roleB)), null));
        RoleAssignment openEnded = RoleAssignment.of(roleB, TODAY.toString(), RoleAssignment.OPEN_END);
        assertAssignments(first, overlapping, expired, future, openEnded);

        // a role that is already there, by name
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS.AGR_NAME", List.of(roleA), null));
        assertAssignments(first, overlapping, expired, future, openEnded);

        // one row only
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", null, List.of(xml(overlapping))));
        assertAssignments(first, expired, future, openEnded);

        // new end date for one row
        RoleAssignment extended = assignment(roleA, -10, 150);
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", List.of(xml(extended)), List.of(xml(first))));
        assertAssignments(extended, expired, future, openEnded);

        // by name: all rows of the role
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS.AGR_NAME", null, List.of(roleA)));
        assertAssignments(openEnded);
    }

    @Test
    public void assignmentObjects_canBeAddedAndRemovedOneByOne() {
        RoleAssignment openEnded = RoleAssignment.of(roleA, TODAY.toString(), RoleAssignment.OPEN_END);
        updateDelta(AttributeDeltaBuilder.build(ASSOCIATION_WITH_DATES, List.of(
                SapAssociationLiveTest.buildRoleAssignment(ASSOCIATION_WITH_DATES, roleA, first.from(), first.to()),
                SapAssociationLiveTest.buildRoleAssignment(ASSOCIATION_WITH_DATES, roleA, openEnded.from(), null)),
                null));
        assertAssignments(first, openEnded);

        // remove one of them exactly as it was read
        List<Object> values = SapAssociationLiveTest.readUser(connector, uid)
                .getAttributeByName(ASSOCIATION_WITH_DATES).getValue();
        assertEquals(2, values.size());
        Object firstValue = values.stream()
                .filter(value -> ((ConnectorObjectReference) value).getValue().getAttributeByName("TO_DAT") != null)
                .findFirst().orElseThrow();
        updateDelta(AttributeDeltaBuilder.build(ASSOCIATION_WITH_DATES, null, List.of(firstValue)));
        assertAssignments(openEnded);
    }

    @Test
    public void replacingByName_keepsDates() {
        add(first, overlapping, expired, future);

        connector.update(ACCOUNT, uid, Set.of(AttributeBuilder.build("ACTIVITYGROUPS.AGR_NAME", roleA, roleB)), null);
        assertAssignments(first, overlapping, expired, future,
                RoleAssignment.of(roleB, TODAY.toString(), RoleAssignment.OPEN_END));

        connector.update(ACCOUNT, uid, Set.of(AttributeBuilder.build("ACTIVITYGROUPS")), null);
        assertAssignments();
    }

    @Test
    public void rolesFromComposite_areKeptBySap() {
        assumeTrue(exists(new ObjectClass("ACTIVITYGROUP"), new SapFilter(COMPOSITE_ROLE)), "no composite role " + COMPOSITE_ROLE + " in SAP");
        RoleAssignment composite = assignment(COMPOSITE_ROLE, -10, 100);
        add(composite);
        Set<RoleAssignment> children = indirectAssignments();
        assertFalse(children.isEmpty(), "SAP must assign the roles of the composite role");
        assertDirectAndIndirect(children, composite);

        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", List.of(xml(first)), null));
        assertDirectAndIndirect(children, composite, first);

        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", null, List.of(xml(first))));
        assertDirectAndIndirect(children, composite);

        // the composite role is replaced by one of its roles, with the same dates
        RoleAssignment child = assignment(children.iterator().next().role(), -10, 100);
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", List.of(xml(child)), List.of(xml(composite))));
        assertDirectAndIndirect(Set.of(), child);
    }

    @Test
    public void hiddenIndirectRoles_areKeptAsWell() {
        assumeTrue(exists(new ObjectClass("ACTIVITYGROUP"), new SapFilter(COMPOSITE_ROLE)), "no composite role " + COMPOSITE_ROLE + " in SAP");
        RoleAssignment composite = assignment(COMPOSITE_ROLE, -10, 100);
        add(composite);
        Set<RoleAssignment> children = indirectAssignments();
        assertFalse(children.isEmpty(), "SAP must assign the roles of the composite role");

        SapConnector visible = connector;
        SapConfiguration hiding = buildConfig();
        hiding.setHideIndirectActivitygroups(true);
        connector = new SapConnector();
        try {
            connector.init(hiding);
            add(first);
            assertAssignments(composite, first);
        } finally {
            connector.dispose();
            connector = visible;
        }
        assertDirectAndIndirect(children, composite, first);
    }

    @Test
    public void rolesFromHr_areKeptForUserOnPosition() {
        assertHrRolesAreKept(HR_POSITION_USER);
    }

    @Test
    public void rolesFromHr_areKeptForUserOfPerson() {
        assertHrRolesAreKept(HR_PERSON_USER);
    }

    private void assertHrRolesAreKept(String userName) {
        SapFilter hrUser = new SapFilter();
        hrUser.setByUsernameEquals(userName);
        assumeTrue(exists(ACCOUNT, hrUser), "no user " + userName + " in SAP");
        Uid throwAwayUser = uid;
        uid = new Uid(userName);
        try {
            Set<RoleAssignment> indirect = indirectAssignments();
            assumeTrue(indirect.stream().anyMatch(row -> row.origin() == RoleAssignment.Origin.HR),
                    "user " + userName + " has no roles from HR");
            assertDirectAndIndirect(indirect);

            add(first, overlapping);
            assertDirectAndIndirect(indirect, first, overlapping);

            updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", null, List.of(xml(first))));
            assertDirectAndIndirect(indirect, overlapping);

            updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS.AGR_NAME", null, List.of(roleA)));
            assertDirectAndIndirect(indirect);
        } finally {
            try {
                // removes the direct roles only
                connector.update(ACCOUNT, uid, Set.of(AttributeBuilder.build("ACTIVITYGROUPS")), null);
            } finally {
                uid = throwAwayUser;
            }
        }
    }

    @Test
    public void roleOnlyChange_isReportedByLiveSync() {
        SyncToken token = connector.getLatestSyncToken(ACCOUNT);
        // the user was created just now, so wait until only the role change is newer than the token
        while (isReportedSince(token)) {
            pause();
            token = connector.getLatestSyncToken(ACCOUNT);
        }
        add(first);
        assertTrue(isReportedSince(token), "live sync must report a user whose roles were changed");
    }

    @Test
    public void groupsAndNameCanBeChangedTogetherWithRoles() {
        String group = firstNames("GROUP", 1).get(0);
        updateDelta(AttributeDeltaBuilder.build("GROUPS.USERGROUP", List.of(group), null),
                AttributeDeltaBuilder.build("ADDRESS.LASTNAME", "Changed"),
                AttributeDeltaBuilder.build("ACTIVITYGROUPS", List.of(xml(first)), null));
        ConnectorObject user = SapAssociationLiveTest.readUser(connector, uid);
        assertEquals(List.of(group), user.getAttributeByName("GROUPS.USERGROUP").getValue());
        assertEquals(List.of("Changed"), user.getAttributeByName("ADDRESS.LASTNAME").getValue());
        assertAssignments(first);

        updateDelta(AttributeDeltaBuilder.build("GROUPS.USERGROUP", null, List.of(group)));
        user = SapAssociationLiveTest.readUser(connector, uid);
        assertEquals(List.of(), user.getAttributeByName("GROUPS.USERGROUP").getValue());
        assertAssignments(first);
    }

    private static SapConfiguration buildConfig() {
        return SapAssociationLiveTest.buildConfig(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as " + ASSOCIATION,
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as " + ASSOCIATION_WITH_DATES
                        + " with FROM_DAT, TO_DAT, ORG_FLAG");
    }

    private void add(RoleAssignment... assignments) {
        List<String> values = new ArrayList<>();
        for (RoleAssignment assignment : assignments) {
            values.add(xml(assignment));
        }
        updateDelta(AttributeDeltaBuilder.build("ACTIVITYGROUPS", values, null));
    }

    private void updateDelta(AttributeDelta... deltas) {
        connector.updateDelta(ACCOUNT, uid, Set.of(deltas), null);
    }

    private void assertAssignments(RoleAssignment... expected) {
        assertDirectAndIndirect(Set.of(), expected);
    }

    private void assertDirectAndIndirect(Set<RoleAssignment> indirect, RoleAssignment... direct) {
        List<RoleAssignment> actual = readAssignments();
        Set<RoleAssignment> expected = new HashSet<>(indirect);
        expected.addAll(List.of(direct));
        assertEquals(expected.size(), actual.size(), actual.toString());
        assertEquals(expected, Set.copyOf(actual));
    }

    private Set<RoleAssignment> indirectAssignments() {
        return readAssignments().stream().filter(RoleAssignment::indirect).collect(Collectors.toSet());
    }

    private List<RoleAssignment> readAssignments() {
        Attribute stored = SapAssociationLiveTest.readUser(connector, uid).getAttributeByName("ACTIVITYGROUPS");
        return AccountDeltas.toRoleAssignments(Set.of(stored));
    }

    private boolean exists(ObjectClass objectClass, SapFilter filter) {
        List<ConnectorObject> found = new ArrayList<>();
        try {
            connector.executeQuery(objectClass, filter, found::add, null);
        } catch (UnknownUidException e) {
            return false;
        }
        return !found.isEmpty();
    }

    private boolean isReportedSince(SyncToken token) {
        List<String> changed = new ArrayList<>();
        connector.sync(ACCOUNT, token, delta -> changed.add(delta.getUid().getUidValue()), null);
        return changed.contains(USER_NAME);
    }

    private static void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private List<String> firstNames(String objectClass, int count) {
        List<String> names = new ArrayList<>();
        connector.executeQuery(new ObjectClass(objectClass), null, object -> {
            names.add(object.getName().getNameValue());
            return names.size() < count;
        }, null);
        assumeTrue(names.size() >= count, "not enough objects of class " + objectClass + " in SAP");
        return names.subList(0, count);
    }

    private static RoleAssignment assignment(String role, int fromDays, int toDays) {
        return RoleAssignment.of(role, TODAY.plusDays(fromDays).toString(), TODAY.plusDays(toDays).toString());
    }

    private static String xml(RoleAssignment assignment) {
        return "<item><AGR_NAME>" + assignment.role() + "</AGR_NAME><FROM_DAT>" + assignment.from()
                + "</FROM_DAT><TO_DAT>" + assignment.to() + "</TO_DAT></item>";
    }
}
