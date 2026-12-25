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

import org.identityconnectors.common.logging.Log;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Works out the complete list of direct role assignments that {@code BAPI_USER_ACTGROUPS_ASSIGN} needs.
 *
 * <p>That BAPI always replaces the whole list, so every assignment that is not part of a change has to be
 * sent back exactly as it was. Rows that keep their role and dates are left alone by SAP.
 *
 * <p>Indirect assignments are never copied into the result: SAP maintains them itself, and would turn
 * those from composite roles into direct ones.
 */
final class RoleAssignmentPlanner {

    private static final Log LOG = Log.getLog(RoleAssignmentPlanner.class);

    /** Values with dates first, so that a bare role name can be satisfied by a dated value of the same request. */
    private static final Comparator<RoleAssignment> DATED_FIRST =
            Comparator.comparing(RoleAssignment::isByNameOnly);

    private RoleAssignmentPlanner() {
    }

    /**
     * A requested change.
     *
     * @param add     assignments to add
     * @param remove  assignments to remove; a bare role name removes all direct assignments of that role
     * @param replace the complete new list, or {@code null} if the list is not replaced
     */
    record Change(List<RoleAssignment> add, List<RoleAssignment> remove, List<RoleAssignment> replace) {

        static Change replaceWith(List<RoleAssignment> assignments) {
            return new Change(List.of(), List.of(), assignments);
        }

        boolean isEmpty() {
            return add.isEmpty() && remove.isEmpty() && replace == null;
        }
    }

    /**
     * The outcome of planning.
     *
     * @param assignments all direct assignments the user should have afterwards
     * @param changed     whether that differs from what the user has now
     */
    record Plan(List<RoleAssignment> assignments, boolean changed) {
    }

    /**
     * @param current all assignments the user has now, direct and indirect
     * @param change  the requested change
     */
    static Plan plan(Collection<RoleAssignment> current, Change change) {
        Set<RoleAssignment> direct = new LinkedHashSet<>();
        List<RoleAssignment> indirect = new ArrayList<>();
        for (RoleAssignment row : current) {
            if (row.indirect()) {
                indirect.add(row);
            } else {
                direct.add(row);
            }
        }

        Set<RoleAssignment> target = change.replace() == null
                ? new LinkedHashSet<>(direct)
                : replace(direct, indirect, change.replace());
        remove(target, change);
        add(target, indirect, change);

        return new Plan(List.copyOf(target), !target.equals(direct));
    }

    private static Set<RoleAssignment> replace(Set<RoleAssignment> direct, List<RoleAssignment> indirect,
            List<RoleAssignment> requested) {
        Set<RoleAssignment> target = new LinkedHashSet<>();
        for (RoleAssignment value : directDatedFirst(requested)) {
            if (target.stream().anyMatch(value::matches)) {
                continue;
            }
            List<RoleAssignment> existing = direct.stream().filter(value::matches).toList();
            if (!existing.isEmpty()) {
                target.addAll(existing);
            } else if (indirect.stream().noneMatch(value::matches)) {
                target.add(value);
            } // else: a full list read from SAP names indirect roles as well; they must not become direct
        }
        return target;
    }

    private static void remove(Set<RoleAssignment> target, Change change) {
        for (RoleAssignment value : change.remove()) {
            if (value.indirect()) {
                LOG.warn("Ignoring removal of indirect role assignment {0}: it is maintained by SAP", value);
            } else if (change.add().contains(value)) {
                LOG.ok("Role assignment {0} is both removed and added, leaving it unchanged", value);
            } else if (!target.removeIf(value::matches)) {
                LOG.info("Role assignment {0} to be removed does not exist (any more)", value);
            }
        }
    }

    private static void add(Set<RoleAssignment> target, List<RoleAssignment> indirect, Change change) {
        for (RoleAssignment value : directDatedFirst(change.add())) {
            boolean exists = target.stream().anyMatch(value::matches)
                    // SAP does not create a direct row next to one from HR with the same dates
                    || !value.isByNameOnly() && indirect.stream()
                            .anyMatch(row -> row.origin() == RoleAssignment.Origin.HR && value.matches(row));
            if (!exists) {
                target.add(value);
            }
        }
    }

    private static List<RoleAssignment> directDatedFirst(List<RoleAssignment> values) {
        return values.stream().filter(value -> !value.indirect()).sorted(DATED_FIRST).toList();
    }

    /**
     * Compares what SAP has stored with the plan. For assignments planned without dates, any dates are accepted.
     *
     * @return description of the difference, or {@code null} if everything is as planned
     */
    static String findDifference(List<RoleAssignment> planned, Collection<RoleAssignment> actual) {
        List<RoleAssignment> unexpected = new ArrayList<>(actual.stream().filter(row -> !row.indirect()).toList());
        List<RoleAssignment> missing = new ArrayList<>();
        for (RoleAssignment value : directDatedFirst(planned)) {
            RoleAssignment row = unexpected.stream().filter(value::matches).findFirst().orElse(null);
            if (row == null) {
                missing.add(value);
            } else {
                unexpected.remove(row);
            }
        }
        if (missing.isEmpty() && unexpected.isEmpty()) {
            return null;
        }
        return "missing: " + missing + ", unexpected: " + unexpected;
    }
}
