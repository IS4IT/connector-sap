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
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests for changing role assignments with validity dates. Every test works on its own throw-away
 * {@code ZZTEST_ROLES} user, which is deleted afterwards. Role and group names are taken from the SAP system.
 */
public class SapRoleAssignmentLiveTest {

    private static final ObjectClass ACCOUNT = ObjectClass.ACCOUNT;
    private static final String USER_NAME = "ZZTEST_ROLES";
    private static final String ASSOCIATION = "ACTGROUPS";
    private static final String ASSOCIATION_WITH_DATES = "ROLE_ASSIGNMENTS";
    private static final LocalDate TODAY = LocalDate.now();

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
        connector.init(SapAssociationLiveTest.buildConfig(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as " + ASSOCIATION,
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as " + ASSOCIATION_WITH_DATES
                        + " with FROM_DAT, TO_DAT, ORG_FLAG"));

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
        Attribute stored = SapAssociationLiveTest.readUser(connector, uid).getAttributeByName("ACTIVITYGROUPS");
        List<RoleAssignment> actual = AccountDeltas.toRoleAssignments(Set.of(stored));
        assertEquals(expected.length, actual.size(), actual.toString());
        assertEquals(Set.of(expected), Set.copyOf(actual));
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
