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

import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the function-module object-types parser
 * ({@link SapConfiguration#parseFunctionModuleDefinitions()}). No SAP connection required.
 *
 * <p>Verifies the {@code <READ_FM> as <ALIAS> keys <keySpec>[,...]  [trigger <TRIGGER_FM>]} syntax
 * (where each {@code <keySpec>} is {@code [<table>.]<field>}), the per-alias maps populated by the
 * parser, idempotency under repeated calls, and the shared alias-uniqueness guard with the existing
 * {@code tables} configuration.
 */
public class SapFunctionModuleParsingTest {

    private SapConfiguration parse(String... defs) {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setFunctionModules(defs);
        cfg.parseFunctionModuleDefinitions();
        return cfg;
    }

    @Test
    public void minimalDefinition_singleAliasWideCandidate() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON keys PERNR");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertNull(cfg.getFunctionModuleTriggerNames().get("PERSON"),
                "trigger should be absent when not declared");
        assertEquals(Collections.singletonList("PERNR"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
        assertTrue(cfg.getFunctionModuleStrictKeys().get("PERSON").isEmpty(),
                "no strict per-table assignments declared");
    }

    @Test
    public void withTriggerFunctionModule() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON keys PERNR trigger Z_IDM_TRIGGER_P");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
    }

    @Test
    public void aliasWideCandidates_inDeclarationOrder() {
        // The Z_IDM_READ_P case: PERNR for most output tables, OBJID for the relationships table.
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P");
        assertEquals(Arrays.asList("PERNR", "OBJID"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
        assertTrue(cfg.getFunctionModuleStrictKeys().get("PERSON").isEmpty());
    }

    @Test
    public void strictPerTableAssignment() {
        SapConfiguration cfg = parse(
                "Z_HR_READ as STAFF keys T_INFO.PERSNO,T_HISTORY.OLD_PERSNO trigger Z_HR_TRIGGER");
        Map<String, List<String>> strict = cfg.getFunctionModuleStrictKeys().get("STAFF");
        assertEquals(Collections.singletonList("PERSNO"), strict.get("T_INFO"));
        assertEquals(Collections.singletonList("OLD_PERSNO"), strict.get("T_HISTORY"));
        assertTrue(cfg.getFunctionModuleKeyCandidates().get("STAFF").isEmpty(),
                "no alias-wide candidates declared");
    }

    @Test
    public void mixedStrictAndCandidates() {
        // PERSNO/EMPID as alias-wide candidates; T_HISTORY explicitly uses OLD_PERSNO.
        SapConfiguration cfg = parse(
                "Z_HR_READ as STAFF keys PERSNO,EMPID,T_HISTORY.OLD_PERSNO trigger Z_HR_TRIGGER");
        assertEquals(Arrays.asList("PERSNO", "EMPID"), cfg.getFunctionModuleKeyCandidates().get("STAFF"));
        Map<String, List<String>> strict = cfg.getFunctionModuleStrictKeys().get("STAFF");
        assertEquals(Collections.singletonList("OLD_PERSNO"), strict.get("T_HISTORY"));
    }

    @Test
    public void compositeStrictKeyOnSameTable() {
        // Two strict entries for the same table -> composite key (list of fields).
        SapConfiguration cfg = parse("Z_FM as OBJ keys T.F1,T.F2");
        assertEquals(Arrays.asList("F1", "F2"), cfg.getFunctionModuleStrictKeys().get("OBJ").get("T"));
    }

    @Test
    public void caseInsensitive_KeysAsTriggerKeywords() {
        SapConfiguration cfg = parse("Z_IDM_READ_P AS PERSON KEYS PERNR,OBJID TRIGGER Z_IDM_TRIGGER_P");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
        assertEquals(Arrays.asList("PERNR", "OBJID"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
    }

    @Test
    public void multipleAliases() {
        SapConfiguration cfg = parse(
                "Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P",
                "Z_IDM_READ_O as ORGUNIT keys OBJID trigger Z_IDM_TRIGGER_O");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_READ_O", cfg.getFunctionModuleReadNames().get("ORGUNIT"));
        assertEquals(Arrays.asList("PERNR", "OBJID"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
        assertEquals(Collections.singletonList("OBJID"), cfg.getFunctionModuleKeyCandidates().get("ORGUNIT"));
    }

    @Test
    public void parsingIsIdempotent() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P");
        cfg.parseFunctionModuleDefinitions();
        cfg.parseFunctionModuleDefinitions();
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals(1, cfg.getFunctionModuleReadNames().size(),
                "re-parsing must not accumulate or report a false duplicate");
    }

    @Test
    public void duplicateAliasWithinFunctionModules_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys PERNR", "Z_IDM_READ_Q as PERSON keys OBJID"),
                "two function-module entries sharing one alias must be rejected");
    }

    @Test
    public void aliasCollidesWithTables_rejected() {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setTableReadFunction(SapConfiguration.FN_READ_TABLE);
        cfg.setTables(new String[]{"AGR_DEFINE as PERSON"});
        cfg.parseReadTableDefinitions();
        cfg.setFunctionModules(new String[]{"Z_IDM_READ_P as PERSON keys PERNR"});
        assertThrows(ConfigurationException.class, cfg::parseFunctionModuleDefinitions,
                "an alias already used by 'tables' must not be reused by 'functionModules'");
    }

    @Test
    public void missingKeysClause_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON"),
                "the 'keys' clause is mandatory");
    }

    @Test
    public void missingKeysClause_evenIfTriggerPresent_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P"),
                "the 'keys' clause is mandatory even when trigger is configured");
    }

    @Test
    public void emptyKeysClause_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys "),
                "empty 'keys' clause must be reported");
    }

    @Test
    public void missingAsClause_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P PERSON keys PERNR"),
                "missing 'as <ALIAS>' must be reported");
    }

    @Test
    public void missingReadFm_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse(" as PERSON keys PERNR"));
    }

    @Test
    public void missingAlias_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as  keys PERNR"));
    }

    @Test
    public void missingTriggerName_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys PERNR trigger "));
    }

    @Test
    public void emptyKeySpec_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys PERNR,,OBJID"),
                "empty key spec between commas must be reported");
    }

    @Test
    public void malformedKeySpec_emptyTableOrField_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys .PERNR"),
                "key spec with empty table prefix must be reported");
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON keys T."),
                "key spec with empty field must be reported");
    }

    @Test
    public void leadingAndTrailingWhitespaceTolerated() {
        SapConfiguration cfg = parse("   Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P   ");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals(Arrays.asList("PERNR", "OBJID"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
    }

    @Test
    public void emptyAndBlankEntriesSkipped() {
        SapConfiguration cfg = parse("", "  ", "Z_IDM_READ_P as PERSON keys PERNR");
        assertEquals(1, cfg.getFunctionModuleReadNames().size());
        assertTrue(cfg.getFunctionModuleReadNames().containsKey("PERSON"));
    }
}
