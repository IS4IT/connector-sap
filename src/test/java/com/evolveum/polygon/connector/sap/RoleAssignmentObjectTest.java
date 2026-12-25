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
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.junit.jupiter.api.Test;

import javax.xml.transform.TransformerException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for role assignments as objects ({@link RoleAssignmentObject}); no SAP system needed. */
public class RoleAssignmentObjectTest {

    private static final String ASSOCIATION =
            "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with ";

    private static SapConfiguration configuration(String fields) {
        SapConfiguration configuration = new SapConfiguration();
        configuration.setAssociations(new String[]{ASSOCIATION + fields});
        configuration.parseAssociationDefinitions();
        return configuration;
    }

    private static AssociationSpec association() {
        return configuration("FROM_DAT, TO_DAT, ORG_FLAG").getAssociationSpecs().get("ACTGROUPS");
    }

    private static ConnectorObjectReference read(String role, String from, String to, String orgFlag)
            throws TransformerException {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("AGR_NAME", role);
        row.put("FROM_DAT", from);
        row.put("TO_DAT", to);
        row.put("AGR_TEXT", "some text");
        row.put("ORG_FLAG", orgFlag);
        return RoleAssignmentObject.toReference("USER1", new Item(row), association());
    }

    /** A value as midPoint sends it: no UID or name of the assignment itself. */
    private static ConnectorObjectReference fromMidPoint(String role, Attribute... fields) {
        Set<Attribute> attributes = new LinkedHashSet<>(List.of(fields));
        if (role != null) {
            attributes.add(AttributeBuilder.build("AGR_NAME", new ConnectorObjectReference(
                    new ConnectorObjectIdentification(new ObjectClass("ACTIVITYGROUP"), Set.of(new Name(role))))));
        }
        return new ConnectorObjectReference(
                new ConnectorObjectIdentification(new ObjectClass("USER_ACTGROUPS"), attributes));
    }

    private static Change change(List<?> add, List<?> remove) {
        return new AccountDeltas(Set.of(AttributeDeltaBuilder.build("ACTGROUPS", add, remove)),
                Map.of("ACTGROUPS", association())).roleChange();
    }

    @Test
    public void objectClass_isEmbeddedAndRefersToTheRole() {
        ObjectClassInfo info = RoleAssignmentObject.buildObjectClass(association());
        assertEquals("USER_ACTGROUPS", info.getType());
        assertTrue(info.isEmbedded());
        Map<String, AttributeInfo> attributes = info.getAttributeInfo().stream()
                .collect(Collectors.toMap(AttributeInfo::getName, attribute -> attribute));
        assertEquals("ACTIVITYGROUP", attributes.get("AGR_NAME").getReferencedObjectClassName());
        assertTrue(attributes.get("FROM_DAT").isUpdateable());
        assertFalse(attributes.get("ORG_FLAG").isUpdateable());
    }

    @Test
    public void readValue_containsDatesAndRole_andIsAFullObject() throws Exception {
        ConnectorObjectReference reference = read("ROLE_A", "2026-01-01", "2026-12-31", "");
        // midPoint reads all attributes only from a full object, not from an identification
        ConnectorObject assignment = assertInstanceOf(ConnectorObject.class, reference.getValue());
        assertEquals("USER1|ROLE_A|2026-01-01|2026-12-31", assignment.getUid().getUidValue());
        assertEquals(List.of("2026-01-01"), assignment.getAttributeByName("FROM_DAT").getValue());
        assertEquals(List.of("2026-12-31"), assignment.getAttributeByName("TO_DAT").getValue());
        assertEquals("ROLE_A", RoleAssignmentObject.getRoleName(assignment));
    }

    @Test
    public void readValue_leavesOutOpenEndAndEmptyFlag() throws Exception {
        ConnectorObject assignment = (ConnectorObject) read("ROLE_A", "2026-01-01", "9999-12-31", "").getValue();
        assertNull(assignment.getAttributeByName("TO_DAT"));
        assertNull(assignment.getAttributeByName("ORG_FLAG"));
        assertNull(assignment.getAttributeByName("AGR_TEXT"));

        ConnectorObject indirect = (ConnectorObject) read("ROLE_A", "2026-01-01", "9999-12-31", "X").getValue();
        assertEquals(List.of("X"), indirect.getAttributeByName("ORG_FLAG").getValue());
    }

    @Test
    public void overlappingAssignmentsOfOneRole_haveDifferentIds() throws Exception {
        assertNotEquals(((ConnectorObject) read("ROLE_A", "2026-01-01", "2027-06-30", "").getValue()).getUid(),
                ((ConnectorObject) read("ROLE_A", "2026-06-01", "2028-12-31", "").getValue()).getUid());
    }

    @Test
    public void valuesFromMidPoint_becomeRoleChanges() {
        Attribute from = AttributeBuilder.build("FROM_DAT", "2026-01-01");
        Change change = change(
                List.of(fromMidPoint("ROLE_A", from), fromMidPoint("ROLE_B")),
                List.of(fromMidPoint("ROLE_C", from, AttributeBuilder.build("TO_DAT", "2026-12-31"))));
        assertEquals(List.of(RoleAssignment.of("ROLE_A", "2026-01-01", "9999-12-31"), RoleAssignment.byName("ROLE_B")),
                change.add());
        assertEquals(List.of(RoleAssignment.of("ROLE_C", "2026-01-01", "2026-12-31")), change.remove());
    }

    @Test
    public void valueReadBefore_canBeRemoved() throws Exception {
        assertEquals(List.of(RoleAssignment.of("ROLE_A", "2026-01-01", "9999-12-31")),
                change(null, List.of(read("ROLE_A", "2026-01-01", "9999-12-31", ""))).remove());
    }

    @Test
    public void valueWithoutRole_isRejected() {
        assertThrows(InvalidAttributeValueException.class, () -> change(List.of(fromMidPoint(null,
                AttributeBuilder.build("FROM_DAT", "2026-01-01"))), null));
    }

    @Test
    public void withClause_needsBothDates_andAllowsOnlyTheFlagInAddition() {
        configuration("FROM_DAT, TO_DAT").checkRoleAssignmentAssociations();
        configuration("FROM_DAT, TO_DAT, ORG_FLAG").checkRoleAssignmentAssociations();
        for (String fields : List.of("FROM_DAT", "ORG_FLAG", "FROM_DAT, TO_DAT, AGR_TEXT")) {
            assertThrows(ConfigurationException.class,
                    () -> configuration(fields).checkRoleAssignmentAssociations(), fields);
        }
    }
}
