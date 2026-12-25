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

import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.AttributeInfoBuilder;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.BaseConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.ObjectClassInfoBuilder;
import org.identityconnectors.framework.common.objects.Uid;

import java.util.List;
import java.util.Set;

/**
 * Converts role assignments to and from objects of an own, embedded object class. It is used for associations
 * on {@code USER.ACTIVITYGROUPS} with a {@code with} clause, so that every assignment carries its own dates:
 * <pre>
 * USER --(association)--&gt; USER_&lt;association&gt; {FROM_DAT, TO_DAT, ORG_FLAG} --AGR_NAME--&gt; role
 * </pre>
 *
 * <p>midPoint compares these objects by content. So a value must look the same whether it was read from SAP or
 * built by a mapping: an open end is left out, and {@code ORG_FLAG} is only present on indirect assignments.
 */
final class RoleAssignmentObject {

    static final String FROM_DAT = "FROM_DAT";
    static final String TO_DAT = "TO_DAT";
    static final String ORG_FLAG = "ORG_FLAG";

    /** Without these, several assignments of the same role could not be told apart. */
    static final List<String> REQUIRED_FIELDS = List.of(FROM_DAT, TO_DAT);
    static final Set<String> SUPPORTED_FIELDS = Set.of(FROM_DAT, TO_DAT, ORG_FLAG);

    private static final String ID_SEPARATOR = "|";

    private RoleAssignmentObject() {
    }

    static ObjectClassInfo buildObjectClass(AssociationSpec association) {
        ObjectClassInfoBuilder builder = new ObjectClassInfoBuilder();
        builder.setType(association.getReferencedClass());
        builder.setEmbedded(true);
        for (String field : association.getWithFields()) {
            boolean writable = !ORG_FLAG.equals(field);
            builder.addAttributeInfo(new AttributeInfoBuilder(field, String.class)
                    .setCreateable(writable)
                    .setUpdateable(writable)
                    .build());
        }
        builder.addAttributeInfo(new AttributeInfoBuilder(SapConnector.AGR_NAME, ConnectorObjectReference.class)
                .setReferencedObjectClassName(association.getTargetClass())
                .setRoleInReference(AttributeInfo.RoleInReference.SUBJECT.toString())
                .build());
        return builder.build();
    }

    /** Converts a row of {@code ACTIVITYGROUPS}. */
    static ConnectorObjectReference toReference(String userName, Item row, AssociationSpec association) {
        RoleAssignment assignment = RoleAssignment.of(row);
        String id = String.join(ID_SEPARATOR, userName, assignment.role(),
                String.valueOf(assignment.from()), String.valueOf(assignment.to()));

        ConnectorObjectBuilder builder = new ConnectorObjectBuilder()
                .setObjectClass(new ObjectClass(association.getReferencedClass()))
                .setUid(id)
                .setName(id);
        if (assignment.from() != null) {
            builder.addAttribute(FROM_DAT, assignment.from());
        }
        if (assignment.to() != null && !RoleAssignment.OPEN_END.equals(assignment.to())) {
            builder.addAttribute(TO_DAT, assignment.to());
        }
        if (assignment.indirect() && association.getWithFields().contains(ORG_FLAG)) {
            builder.addAttribute(ORG_FLAG, row.getByAttribute(ORG_FLAG));
        }
        builder.addAttribute(AttributeBuilder.build(SapConnector.AGR_NAME,
                new ConnectorObjectReference(new ConnectorObjectIdentification(
                        new ObjectClass(association.getTargetClass()), Set.of(new Name(assignment.role()))))));
        ConnectorObject object = builder.build();
        return new ConnectorObjectReference(object);
    }

    /** Reads the role name from an assignment object. */
    static String getRoleName(BaseConnectorObject assignment) {
        Attribute role = assignment.getAttributeByName(SapConnector.AGR_NAME);
        Object value = role == null ? null : AttributeUtil.getSingleValue(role);
        if (value instanceof ConnectorObjectReference reference) {
            Set<Attribute> identifiers = reference.getValue().getAttributes();
            for (String identifier : List.of(Name.NAME, Uid.NAME)) {
                Attribute attribute = AttributeUtil.find(identifier, identifiers);
                if (attribute != null && attribute.getValue() != null && !attribute.getValue().isEmpty()) {
                    return AttributeUtil.getStringValue(attribute);
                }
            }
        }
        throw new InvalidAttributeValueException("Role assignment without a role: " + assignment);
    }
}
