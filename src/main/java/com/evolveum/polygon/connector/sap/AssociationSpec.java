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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One parsed entry from {@link SapConfiguration#getAssociations()}: a native, ConnId 1.6
 * {@code ConnectorObjectReference}-based association between two object classes managed by this
 * connector (USER, a {@code <cfg:tables>} alias, or a {@code <cfg:functionModules>} alias).
 *
 * <p>Created by the parser in {@code SapConfiguration#parseAssociationDefinitions}; consumed at
 * schema-build time to add an {@code AttributeInfo} of type {@code ConnectorObjectReference} to the
 * source class (and optionally a reverse {@code OBJECT}-role attribute on the target class), and at
 * read/write time to translate row values to/from references.
 */
public class AssociationSpec {

    private final String name;
    private final String sourceClass;
    private final String sourceField;
    private final String targetClass;
    private final String targetField;
    private final String reverseName;
    private final List<String> withFields;

    public AssociationSpec(String name, String sourceClass, String sourceField, String targetClass,
            String targetField, String reverseName, List<String> withFields) {
        this.name = name;
        this.sourceClass = sourceClass;
        this.sourceField = sourceField;
        this.targetClass = targetClass;
        this.targetField = targetField;
        this.reverseName = reverseName;
        this.withFields = withFields == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(withFields));
    }

    /** The attribute name (as declared by {@code as <NAME>}). The {@code ConnectorObjectReference}
     *  attribute on the source class. Unique across all forward and reverse names. */
    public String getName() {
        return name;
    }

    /** The source object class: {@code USER}, a {@code <cfg:tables>} alias, or a
     *  {@code <cfg:functionModules>} alias. */
    public String getSourceClass() {
        return sourceClass;
    }

    /**
     * Path within the source row to the key field, as a dot-separated identifier. For USER
     * association attributes this is {@code <table>.<keyField>} (e.g. {@code ACTIVITYGROUPS.AGR_NAME}).
     * For FM-backed sources it is {@code <outputTable>.<field>} (e.g. {@code E_PA0001.PLANS}).
     * For table-backed sources it is just {@code <field>}.
     */
    public String getSourceField() {
        return sourceField;
    }

    /** The target object class (the reference points at shadows of this class). */
    public String getTargetClass() {
        return targetClass;
    }

    /** The key field on the target class that the source field value matches. */
    public String getTargetField() {
        return targetField;
    }

    /**
     * Optional reverse-direction attribute name on the target class (null when no {@code reverse}
     * clause was given - forward-only association).
     *
     * <p>v1 limitation: when set, the connector adds the reverse {@code ConnectorObjectReference}
     * attribute to the target class's schema (so midPoint understands the relationship from the
     * target side and the GUI can offer navigation), but does NOT populate values. The forward
     * direction (source -&gt; target) carries the live data; reverse navigation goes through a
     * query on the source class. Reverse-value population is deferred to a future version because
     * cheap server-side lookups only exist for table-backed sources, while USER and FM-backed
     * sources would need substantial new code paths.
     */
    public String getReverseName() {
        return reverseName;
    }

    /** Sibling fields from the source row that are attached as ConnId 1.6 attributes-on-association
     *  values on each {@code ConnectorObjectReference}. Empty list = reference-only, no metadata. */
    public List<String> getWithFields() {
        return withFields;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(name).append('[')
                .append(sourceClass).append('.').append(sourceField)
                .append(" -> ")
                .append(targetClass).append('.').append(targetField);
        if (reverseName != null) {
            sb.append(", reverse=").append(reverseName);
        }
        if (!withFields.isEmpty()) {
            sb.append(", with=").append(withFields);
        }
        return sb.append(']').toString();
    }
}
