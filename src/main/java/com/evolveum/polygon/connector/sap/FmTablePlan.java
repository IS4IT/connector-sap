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

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Per-output-table plan for a function-module-backed object class, produced by
 * {@link AbstractSapConnector#planFunctionModuleTable}. It controls how one of the READ FM's TABLES
 * parameters is turned into ConnId attributes, in both the schema and the read path.
 *
 * <p>The default is {@link #flat()}: each DDIC field becomes one read-only multi-valued attribute
 * {@code <logicalTable>.<field>} (the connector's historical behaviour). Options a subclass can turn on:
 * <ul>
 *   <li><b>pivot</b> - split the table by a discriminator column (e.g. SAP HCM Infotype 0105
 *       {@code SUBTY}): each row's fields become {@code <logicalTable>.<columnValue>.<field>}.</li>
 *   <li><b>hidden fields</b> - metadata columns that are not surfaced as their own attributes (the
 *       connector still reads them). E.g. the HCM connector hides the infotype record key/validity fields
 *       {@code MANDT, PERNR/OBJID, SUBTY, OBJPS, SPRPS, BEGDA, ENDDA, SEQNR} so midPoint sees only payload.</li>
 *   <li><b>validity envelope</b> - when {@code beginDateField}/{@code endDateField} are set, each emitted
 *       value is wrapped as {@code <item><field>value</field><BEGDA>..</BEGDA><ENDDA>..</ENDDA></item>}
 *       so each record's validity travels with its value (the ACTIVITYGROUPS FROM_DAT/TO_DAT pattern),
 *       keeping time-sliced records coherent even though midPoint stores multi-values as an unordered set.</li>
 *   <li><b>writable fields</b> - emitted {@code createable}/{@code updateable}; everything else read-only.</li>
 * </ul>
 * A field named in {@code writableFields}/{@code hiddenFields} that is absent from a given table simply
 * has no effect.
 */
final class FmTablePlan {

    private final boolean pivot;
    private final String pivotColumn;          // null when flat
    private final List<String> pivotValues;    // schema enumeration of column values; empty when flat
    private final Set<String> writableFields;  // createable/updateable fields; empty = fully read-only
    private final Set<String> hiddenFields;    // metadata columns not surfaced as attributes
    private final String beginDateField;       // validity-begin field for the envelope; null = no envelope
    private final String endDateField;         // validity-end field for the envelope; null = no envelope

    private FmTablePlan(boolean pivot, String pivotColumn, List<String> pivotValues,
            Set<String> writableFields, Set<String> hiddenFields,
            String beginDateField, String endDateField) {
        this.pivot = pivot;
        this.pivotColumn = pivotColumn;
        this.pivotValues = pivotValues == null ? Collections.emptyList() : List.copyOf(pivotValues);
        this.writableFields = copy(writableFields);
        this.hiddenFields = copy(hiddenFields);
        this.beginDateField = beginDateField;
        this.endDateField = endDateField;
    }

    private static Set<String> copy(Set<String> s) {
        return s == null ? Collections.emptySet() : Collections.unmodifiableSet(new LinkedHashSet<>(s));
    }

    /** Flat, fully read-only: {@code <logicalTable>.<field>} (the historical behaviour). */
    static FmTablePlan flat() {
        return new FmTablePlan(false, null, null, null, null, null, null);
    }

    /**
     * Flat, with metadata {@code hiddenFields} dropped and (when {@code beginDateField}/
     * {@code endDateField} are set) each value wrapped in a validity envelope. {@code writableFields}
     * are emitted writable.
     */
    static FmTablePlan flat(Set<String> writableFields, Set<String> hiddenFields,
            String beginDateField, String endDateField) {
        return new FmTablePlan(false, null, null, writableFields, hiddenFields, beginDateField, endDateField);
    }

    /** Pivoted by {@code pivotColumn} over {@code pivotValues}, no hidden fields / no envelope. */
    static FmTablePlan pivot(String pivotColumn, List<String> pivotValues, Set<String> writableFields) {
        return pivot(pivotColumn, pivotValues, writableFields, null, null, null);
    }

    /** Pivoted, with metadata {@code hiddenFields} dropped and an optional validity envelope. */
    static FmTablePlan pivot(String pivotColumn, List<String> pivotValues, Set<String> writableFields,
            Set<String> hiddenFields, String beginDateField, String endDateField) {
        if (pivotColumn == null || pivotColumn.isEmpty()) {
            throw new IllegalArgumentException("pivotColumn must be set for a pivot plan");
        }
        return new FmTablePlan(true, pivotColumn, pivotValues, writableFields, hiddenFields,
                beginDateField, endDateField);
    }

    boolean isPivot() {
        return pivot;
    }

    String getPivotColumn() {
        return pivotColumn;
    }

    List<String> getPivotValues() {
        return pivotValues;
    }

    boolean isWritable(String field) {
        return writableFields.contains(field);
    }

    boolean isHidden(String field) {
        return hiddenFields.contains(field);
    }

    /** True when each emitted value should carry its record's validity as an {@code <item>} envelope. */
    boolean isEnveloped() {
        return beginDateField != null && endDateField != null;
    }

    String getBeginDateField() {
        return beginDateField;
    }

    String getEndDateField() {
        return endDateField;
    }

    @Override
    public String toString() {
        return "FmTablePlan{" + (pivot ? "pivot=" + pivotColumn + " over " + pivotValues : "flat")
                + ", writable=" + writableFields + ", hidden=" + hiddenFields
                + (isEnveloped() ? ", validity=" + beginDateField + "/" + endDateField : "") + '}';
    }
}
