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

import org.identityconnectors.common.StringUtil;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;

/**
 * One role assignment of a user (a row of {@code ACTIVITYGROUPS}), or a request that refers to such rows.
 *
 * <p>SAP identifies an assignment by role, from date and to date; a user can hold the same role several
 * times with different dates. Dates are kept as {@code yyyy-MM-dd}, or {@code null} when not specified.
 *
 * <p>A value without any date refers to the role by name only. If just the from date is given, the
 * assignment is open-ended ({@link #OPEN_END}), which is what SAP assumes as well.
 *
 * @param role     role name ({@code AGR_NAME})
 * @param from     first day of validity, or {@code null}
 * @param to       last day of validity, or {@code null}
 * @param origin   where the assignment comes from ({@code ORG_FLAG}); only direct ones can be changed on the user
 */
record RoleAssignment(String role, String from, String to, Origin origin) {

    /** Where SAP got an assignment from. */
    enum Origin {
        /** Assigned to the user itself. */
        DIRECT,
        /** Derived from a composite role of the user. SAP makes the row direct if it is also assigned directly. */
        COMPOSITE,
        /** Derived from HR. SAP ignores a direct assignment with the same dates. */
        HR;

        private static Origin ofOrgFlag(String orgFlag) {
            if (StringUtil.isBlank(orgFlag)) {
                return DIRECT;
            }
            return "C".equals(orgFlag.trim()) ? COMPOSITE : HR;
        }
    }

    static final String OPEN_END = "9999-12-31";

    private static final DateTimeFormatter SAP_DATE =
            DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT);

    RoleAssignment {
        if (StringUtil.isBlank(role)) {
            throw new InvalidAttributeValueException("Role assignment without a role name");
        }
        role = role.trim();
        from = normalizeDate(from);
        to = normalizeDate(to);
        if (from != null && to == null) {
            to = OPEN_END;
        }
    }

    static RoleAssignment of(String role, String from, String to) {
        return new RoleAssignment(role, from, to, Origin.DIRECT);
    }

    static RoleAssignment byName(String role) {
        return of(role, null, null);
    }

    /** Reads a table row or a parsed attribute value (bare role name or {@code <item>} envelope). */
    static RoleAssignment of(Item item) {
        return new RoleAssignment(item.getByAttribute(SapConnector.AGR_NAME),
                item.getByAttribute(RoleAssignmentObject.FROM_DAT),
                item.getByAttribute(RoleAssignmentObject.TO_DAT),
                Origin.ofOrgFlag(item.getByAttribute(RoleAssignmentObject.ORG_FLAG)));
    }

    /** Whether SAP derived the assignment from HR or from a composite role. */
    boolean indirect() {
        return origin != Origin.DIRECT;
    }

    boolean isByNameOnly() {
        return from == null && to == null;
    }

    /** Whether this request refers to the given existing row. Dates that are not specified match any date. */
    boolean matches(RoleAssignment row) {
        return role.equals(row.role)
                && (from == null || from.equals(row.from))
                && (to == null || to.equals(row.to));
    }

    /** Accepts {@code yyyy-MM-dd} and {@code yyyyMMdd}; an empty or initial SAP date means "not specified". */
    private static String normalizeDate(String date) {
        if (StringUtil.isBlank(date)) {
            return null;
        }
        String digits = date.trim().replace("-", "");
        if ("00000000".equals(digits)) {
            return null;
        }
        try {
            return LocalDate.parse(digits, SAP_DATE).toString();
        } catch (DateTimeParseException e) {
            throw new InvalidAttributeValueException("Invalid date '" + date
                    + "' in role assignment, expected yyyy-MM-dd or yyyyMMdd", e);
        }
    }

    @Override
    public String toString() {
        return isByNameOnly() ? role : role + " (" + (from == null ? "?" : from) + " to " + to + ")";
    }
}
