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

import com.evolveum.polygon.connector.sap.RoleAssignmentPlanner.Change;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for {@link AccountDeltas}; no SAP system needed. */
public class AccountDeltasTest {

    private static final String ROW = "<item><AGR_NAME>ROLE_A</AGR_NAME><FROM_DAT>2026-01-01</FROM_DAT>"
            + "<TO_DAT>2026-12-31</TO_DAT><AGR_TEXT>ignored</AGR_TEXT><ORG_FLAG></ORG_FLAG></item>";
    private static final RoleAssignment ROW_ASSIGNMENT = RoleAssignment.of("ROLE_A", "2026-01-01", "2026-12-31");

    private static AccountDeltas deltas(AttributeDelta... deltas) {
        SapConfiguration configuration = new SapConfiguration();
        configuration.setAssociations(new String[]{
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ROLE_REF",
                "USER.PROFILES.BAPIPROF -> PROFILE.BAPIPROF as PROFILE_REF"});
        configuration.parseAssociationDefinitions();
        return new AccountDeltas(Set.of(deltas), configuration.getAssociationSpecs());
    }

    private static AttributeDelta delta(String name, List<?> add, List<?> remove) {
        return AttributeDeltaBuilder.build(name, add, remove);
    }

    private static ConnectorObjectReference ref(String objectClass, String name) {
        return new ConnectorObjectReference(
                new ConnectorObjectIdentification(new ObjectClass(objectClass), Set.of(new Name(name))));
    }

    /** Applies the delta to the given current values; returns null if the attribute is not to be changed. */
    private static List<Object> apply(AttributeDelta delta, Object... current) {
        AccountDeltas deltas = deltas(delta);
        assertTrue(deltas.needsCurrentAttributes());
        assertTrue(deltas.roleChange().isEmpty());
        Set<Attribute> result = deltas.toAttributes(
                Set.of(AttributeBuilder.build(delta.getName(), Arrays.asList(current))));
        return result.isEmpty() ? null : result.iterator().next().getValue();
    }

    @Test
    public void replacedValues_areTakenAsTheyAre_withoutReadingTheUser() {
        AccountDeltas deltas = deltas(AttributeDeltaBuilder.build("ADDRESS.LASTNAME", "Smith"));
        assertFalse(deltas.needsCurrentAttributes());
        assertEquals(Set.of(AttributeBuilder.build("ADDRESS.LASTNAME", "Smith")), deltas.toAttributes(Set.of()));
    }

    @Test
    public void clearedValue_staysInTheResult() {
        Set<Attribute> result = deltas(AttributeDeltaBuilder.build("ADDRESS.LASTNAME", List.of()))
                .toAttributes(Set.of());
        assertEquals(1, result.size());
        assertEquals(List.of(), result.iterator().next().getValue());
    }

    @Test
    public void addAndRemove_keepOtherValues() {
        for (String name : List.of("PROFILES.BAPIPROF", "GROUPS.USERGROUP", "PARAMETER")) {
            assertEquals(List.of("A", "B", "C"), apply(delta(name, List.of("C"), null), "A", "B"), name);
            assertEquals(List.of("B"), apply(delta(name, null, List.of("A")), "A", "B"), name);
            assertEquals(List.of("B", "C"), apply(delta(name, List.of("C"), List.of("A")), "A", "B"), name);
        }
    }

    @Test
    public void removingTheLastValue_clearsTheAttribute() {
        assertEquals(List.of(), apply(delta("GROUPS.USERGROUP", null, List.of("A")), "A"));
    }

    @Test
    public void deltaWithoutEffect_isLeftOut() {
        assertNull(apply(delta("GROUPS.USERGROUP", List.of("A"), List.of("X")), "A", "B"));
        assertEquals(Set.of(), deltas(delta("GROUPS.USERGROUP", null, List.of("X"))).toAttributes(Set.of()));
    }

    @Test
    public void references_areComparedByTarget() {
        List<Object> result = apply(delta("PROFILE_REF", List.of(ref("PROFILE", "P2"), ref("PROFILE", "P3")),
                List.of(ref("PROFILE", "P1"))), ref("PROFILE", "P1"), ref("PROFILE", "P2"));
        assertEquals(List.of("P2", "P3"), result.stream()
                .map(value -> ((ConnectorObjectReference) value).getValue().getAttributeByName(Name.NAME)
                        .getValue().get(0)).toList());
    }

    @Test
    public void roleDeltas_ofAllRoleAttributesAreCombined() {
        AccountDeltas deltas = deltas(
                delta("ACTIVITYGROUPS", List.of(ROW), null),
                delta("ACTIVITYGROUPS.AGR_NAME", null, List.of("ROLE_B")),
                delta("ROLE_REF", List.of(ref("ACTIVITYGROUP", "ROLE_C")), null));
        Change change = deltas.roleChange();
        assertEquals(Set.of(ROW_ASSIGNMENT, RoleAssignment.byName("ROLE_C")), Set.copyOf(change.add()));
        assertEquals(List.of(RoleAssignment.byName("ROLE_B")), change.remove());
        assertNull(change.replace());

        assertFalse(deltas.needsCurrentAttributes());
        assertEquals(Set.of(), deltas.toAttributes(Set.of()));
    }

    @Test
    public void replacedRoles() {
        assertEquals(List.of(ROW_ASSIGNMENT),
                deltas(AttributeDeltaBuilder.build("ACTIVITYGROUPS", ROW)).roleChange().replace());
        assertEquals(List.of(), deltas(AttributeDeltaBuilder.build("ROLE_REF", List.of())).roleChange().replace());
    }

    @Test
    public void rolesInXmlForm_withAndWithoutXmlDeclaration() {
        String withDeclaration = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + ROW;
        assertEquals(List.of(ROW_ASSIGNMENT, ROW_ASSIGNMENT), AccountDeltas.toRoleAssignments(
                Set.of(AttributeBuilder.build("ACTIVITYGROUPS", ROW, withDeclaration))));
        assertThrows(InvalidAttributeValueException.class, () -> AccountDeltas.toRoleAssignments(
                Set.of(AttributeBuilder.build("ACTIVITYGROUPS", "<item><AGR_NAME>"))));
    }

    @Test
    public void roleReplacement_onlyIfARoleAttributeIsPresent() {
        assertTrue(AccountDeltas.toRoleReplacement(Set.of(AttributeBuilder.build("GROUPS", "A"))).isEmpty());
        assertEquals(List.of(), AccountDeltas.toRoleReplacement(
                Set.of(AttributeBuilder.build("ACTIVITYGROUPS"))).replace());
    }
}
