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
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Splits the attribute deltas of an account update into the two forms the SAP user BAPIs need:
 * <ul>
 *     <li>role assignments stay a delta ({@link #roleChange()}), because the {@link RoleAssignmentPlanner}
 *     has to know which assignments were really requested to change;</li>
 *     <li>everything else becomes complete new attribute values ({@link #toAttributes(Set)}).</li>
 * </ul>
 */
final class AccountDeltas {

    private final Map<String, AssociationSpec> associations;
    private final List<AttributeDelta> roleDeltas = new ArrayList<>();
    private final List<AttributeDelta> otherDeltas = new ArrayList<>();

    AccountDeltas(Set<AttributeDelta> deltas, Map<String, AssociationSpec> associations) {
        this.associations = associations;
        for (AttributeDelta delta : deltas) {
            (isRoleAttribute(delta.getName()) ? roleDeltas : otherDeltas).add(delta);
        }
    }

    private boolean isRoleAttribute(String name) {
        AssociationSpec association = associations.get(name);
        return SapConnector.ACTIVITYGROUPS.equals(name)
                || SapConnector.ACTIVITYGROUPS__ARG_NAME.equals(name)
                || association != null && association.isRoleAssociation();
    }

    /** The requested role changes of all role attributes combined. */
    Change roleChange() {
        List<RoleAssignment> add = new ArrayList<>();
        List<RoleAssignment> remove = new ArrayList<>();
        List<RoleAssignment> replace = null;
        for (AttributeDelta delta : roleDeltas) {
            if (delta.getValuesToReplace() != null) {
                if (replace == null) {
                    replace = new ArrayList<>();
                }
                replace.addAll(toRoleAssignments(delta.getName(), delta.getValuesToReplace()));
            } else {
                add.addAll(toRoleAssignments(delta.getName(), delta.getValuesToAdd()));
                remove.addAll(toRoleAssignments(delta.getName(), delta.getValuesToRemove()));
            }
        }
        return new Change(add, remove, replace);
    }

    private List<RoleAssignment> toRoleAssignments(String attributeName, List<Object> values) {
        if (values == null) {
            return List.of();
        }
        List<Object> legacyValues = values.stream()
                .map(value -> toLegacyValue(attributeName, value))
                .filter(Objects::nonNull)
                .toList();
        return toRoleAssignments(Set.of(AttributeBuilder.build(SapConnector.ACTIVITYGROUPS, legacyValues)));
    }

    /** Reads the role assignments from all {@code ACTIVITYGROUPS*} attributes. */
    static List<RoleAssignment> toRoleAssignments(Set<Attribute> attributes) {
        return parseRoles(attributes).getValues().stream().map(RoleAssignment::of).toList();
    }

    /** The complete new role list given by the {@code ACTIVITYGROUPS*} attributes, or no change if there are none. */
    static Change toRoleReplacement(Set<Attribute> attributes) {
        return parseRoles(attributes).isUpdate()
                ? Change.replaceWith(toRoleAssignments(attributes))
                : new Change(List.of(), List.of(), null);
    }

    private static Table parseRoles(Set<Attribute> attributes) {
        try {
            return new Table(attributes, SapConnector.ACTIVITYGROUPS);
        } catch (IOException | SAXException e) {
            throw new InvalidAttributeValueException("Not parsable ACTIVITYGROUPS in attributes " + attributes
                    + ", " + e, e);
        }
    }

    /** Whether {@link #toAttributes(Set)} needs the current attributes of the user. */
    boolean needsCurrentAttributes() {
        return otherDeltas.stream().anyMatch(delta -> delta.getValuesToReplace() == null);
    }

    /**
     * Returns the new values of all changed attributes except the role assignments. Attributes whose values
     * do not change are left out.
     *
     * @param currentAttributes the current attributes of the user; may be empty if they are not needed
     */
    Set<Attribute> toAttributes(Set<Attribute> currentAttributes) {
        Set<Attribute> result = new LinkedHashSet<>();
        for (AttributeDelta delta : otherDeltas) {
            String name = delta.getName();
            if (delta.getValuesToReplace() != null) {
                result.add(AttributeBuilder.build(name, delta.getValuesToReplace()));
                continue;
            }
            Attribute current = AttributeUtil.find(name, currentAttributes);
            List<Object> currentValues = current == null || current.getValue() == null
                    ? List.of() : current.getValue();
            List<Object> newValues = apply(delta, currentValues);
            if (!newValues.equals(currentValues)) {
                result.add(AttributeBuilder.build(name, newValues));
            }
        }
        return result;
    }

    private List<Object> apply(AttributeDelta delta, List<Object> currentValues) {
        List<Object> values = new ArrayList<>(currentValues);
        if (delta.getValuesToRemove() != null) {
            for (Object value : delta.getValuesToRemove()) {
                values.removeIf(existing -> isSameValue(delta.getName(), existing, value));
            }
        }
        if (delta.getValuesToAdd() != null) {
            for (Object value : delta.getValuesToAdd()) {
                if (values.stream().noneMatch(existing -> isSameValue(delta.getName(), existing, value))) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    /** References have no usable {@code equals()}, so they are compared by the value that is sent to SAP. */
    private boolean isSameValue(String attributeName, Object first, Object second) {
        return Objects.equals(toLegacyValue(attributeName, first), toLegacyValue(attributeName, second));
    }

    private Object toLegacyValue(String attributeName, Object value) {
        AssociationSpec association = associations.get(attributeName);
        if (association == null || !(value instanceof ConnectorObjectReference)) {
            return value;
        }
        String sourceField = association.getSourceField();
        return SapConnector.translateReferenceToLegacyItem(value, association,
                sourceField.substring(sourceField.indexOf('.') + 1));
    }
}
