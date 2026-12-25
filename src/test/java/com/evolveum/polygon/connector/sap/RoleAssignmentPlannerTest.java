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
import com.evolveum.polygon.connector.sap.RoleAssignmentPlanner.Plan;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for {@link RoleAssignmentPlanner} and {@link RoleAssignment}; no SAP system needed. */
public class RoleAssignmentPlannerTest {

    // the same role twice, with overlapping periods
    private static final RoleAssignment A1 = RoleAssignment.of("ROLE_A", "2026-01-01", "2027-06-30");
    private static final RoleAssignment A2 = RoleAssignment.of("ROLE_A", "2026-06-01", "2028-12-31");
    private static final RoleAssignment B = RoleAssignment.of("ROLE_B", "2025-01-01", "9999-12-31");
    private static final RoleAssignment HR =
            new RoleAssignment("ROLE_HR", "2026-01-01", "9999-12-31", RoleAssignment.Origin.HR);
    // B is a composite role that contains CHILD
    private static final RoleAssignment CHILD =
            new RoleAssignment("ROLE_CHILD", "2025-01-01", "9999-12-31", RoleAssignment.Origin.COMPOSITE);
    private static final List<RoleAssignment> CURRENT = List.of(A1, A2, B, HR, CHILD);

    private static Change add(RoleAssignment... values) {
        return new Change(List.of(values), List.of(), null);
    }

    private static Change remove(RoleAssignment... values) {
        return new Change(List.of(), List.of(values), null);
    }

    private static Change replace(RoleAssignment... values) {
        return Change.replaceWith(List.of(values));
    }

    private static void assertPlan(Change change, RoleAssignment... expected) {
        Plan plan = RoleAssignmentPlanner.plan(CURRENT, change);
        assertEquals(Set.of(expected), Set.copyOf(plan.assignments()));
        assertEquals(expected.length, plan.assignments().size());
        assertEquals(!Set.of(expected).equals(Set.of(A1, A2, B)), plan.changed());
    }

    @Test
    public void addOtherRole_keepsAllExistingRows() {
        RoleAssignment c = RoleAssignment.of("ROLE_C", "2026-03-01", "2026-04-30");
        assertPlan(add(c), A1, A2, B, c);
        assertPlan(add(RoleAssignment.byName("ROLE_C")), A1, A2, B, RoleAssignment.byName("ROLE_C"));
    }

    @Test
    public void addThirdPeriodOfSameRole() {
        RoleAssignment a3 = RoleAssignment.of("ROLE_A", "2029-01-01", "2029-12-31");
        assertPlan(add(a3), A1, A2, B, a3);
    }

    @Test
    public void addExisting_changesNothing() {
        assertPlan(add(A1), A1, A2, B);
        assertPlan(add(RoleAssignment.byName("ROLE_A")), A1, A2, B);
        assertPlan(add(RoleAssignment.of("ROLE_A", "20260101", "20270630")), A1, A2, B);
    }

    @Test
    public void addSameRowAsHr_changesNothing_butByNameCreatesDirectRow() {
        assertPlan(add(RoleAssignment.of("ROLE_HR", "2026-01-01", null)), A1, A2, B);
        assertPlan(add(RoleAssignment.byName("ROLE_HR")), A1, A2, B, RoleAssignment.byName("ROLE_HR"));
    }

    @Test
    public void addSameRowAsFromComposite_makesItDirect() {
        RoleAssignment direct = RoleAssignment.of("ROLE_CHILD", "2025-01-01", null);
        assertPlan(add(direct), A1, A2, B, direct);
        // otherwise the user would lose the role together with the composite role
        assertPlan(new Change(List.of(direct), List.of(B), null), A1, A2, direct);
    }

    @Test
    public void removeWithDates_removesOnlyThatRow() {
        assertPlan(remove(A1), A2, B);
    }

    @Test
    public void removeByName_removesAllDirectRowsOfTheRole() {
        assertPlan(remove(RoleAssignment.byName("ROLE_A")), B);
    }

    @Test
    public void removeMissingOrIndirect_changesNothing() {
        assertPlan(remove(RoleAssignment.of("ROLE_A", "2020-01-01", "2020-12-31")), A1, A2, B);
        assertPlan(remove(HR), A1, A2, B);
        assertPlan(remove(RoleAssignment.byName("ROLE_HR")), A1, A2, B);
        assertPlan(remove(CHILD), A1, A2, B);
        assertPlan(remove(RoleAssignment.byName("ROLE_CHILD")), A1, A2, B);
    }

    @Test
    public void changeDates_isRemovePlusAdd() {
        RoleAssignment extended = RoleAssignment.of("ROLE_A", "2026-01-01", "2027-12-31");
        assertPlan(new Change(List.of(extended), List.of(A1), null), extended, A2, B);
    }

    @Test
    public void removeAndAddOfTheSameValue_keepsDates() {
        RoleAssignment byName = RoleAssignment.byName("ROLE_A");
        assertPlan(new Change(List.of(byName), List.of(byName), null), A1, A2, B);
    }

    @Test
    public void replaceByName_keepsDatesAndDuplicates_andDropsTheRest() {
        assertPlan(replace(RoleAssignment.byName("ROLE_A"), RoleAssignment.byName("ROLE_A")), A1, A2);
    }

    @Test
    public void replaceWithDates_isExact() {
        assertPlan(replace(A2, B), A2, B);
        assertPlan(replace(A1, A2, B), A1, A2, B);
        assertPlan(replace());
    }

    @Test
    public void replaceWithDatedValueAndBareName_datedValueWins() {
        assertPlan(replace(RoleAssignment.byName("ROLE_A"), A1), A1);
    }

    @Test
    public void replace_neverTurnsIndirectRolesIntoDirectOnes() {
        assertPlan(replace(A1, A2, B, HR, CHILD), A1, A2, B);
        assertPlan(replace(A1, A2, B, RoleAssignment.byName("ROLE_CHILD")), A1, A2, B);
        assertPlan(replace(A1, A2, B, RoleAssignment.byName("ROLE_HR")), A1, A2, B);
    }

    @Test
    public void datesAreNormalized() {
        assertEquals(A1, RoleAssignment.of(" ROLE_A ", "20260101", "20270630"));
        assertEquals(RoleAssignment.byName("X"), RoleAssignment.of("X", "0000-00-00", ""));
        assertEquals("9999-12-31", RoleAssignment.of("X", "2026-01-01", null).to());
        assertThrows(InvalidAttributeValueException.class, () -> RoleAssignment.of("X", "2026-02-30", null));
        assertThrows(InvalidAttributeValueException.class, () -> RoleAssignment.of("X", "01.02.2026", null));
        assertThrows(InvalidAttributeValueException.class, () -> RoleAssignment.byName(" "));
    }

    @Test
    public void onlyEndDate_matchesAnyBeginning() {
        assertPlan(remove(RoleAssignment.of("ROLE_A", null, "2028-12-31")), A1, B);
    }

    @Test
    public void findDifference() {
        assertNull(RoleAssignmentPlanner.findDifference(List.of(A1, A2, B), CURRENT));
        assertNull(RoleAssignmentPlanner.findDifference(
                List.of(RoleAssignment.byName("ROLE_B"), A1, A2), CURRENT));
        String missing = RoleAssignmentPlanner.findDifference(List.of(A1, A2, B), List.of(A1, B));
        assertTrue(missing.contains("missing: [" + A2 + "]"), missing);
        String unexpected = RoleAssignmentPlanner.findDifference(List.of(A1, B), List.of(A1, A2, B));
        assertTrue(unexpected.contains("unexpected: [" + A2 + "]"), unexpected);
    }
}
