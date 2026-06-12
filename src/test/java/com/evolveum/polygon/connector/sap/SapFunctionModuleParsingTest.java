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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the function-module object-types parser
 * ({@link SapConfiguration#parseFunctionModuleDefinitions()}). No SAP connection required.
 *
 * <p>Verifies the {@code <READ_FM> as <ALIAS> [trigger <TRIGGER_FM>] [= <table>:<field>[:KEY|:IGNORE]...]}
 * syntax, the per-alias maps populated by the parser, idempotency under repeated calls, and the shared
 * alias-uniqueness guard with the existing {@code tables} configuration.
 */
public class SapFunctionModuleParsingTest {

    private SapConfiguration parse(String... defs) {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setFunctionModules(defs);
        cfg.parseFunctionModuleDefinitions();
        return cfg;
    }

    @Test
    public void minimalDefinition_readFmAndAliasOnly() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertNull(cfg.getFunctionModuleTriggerNames().get("PERSON"),
                "trigger should be absent when not declared");
        assertEquals(Collections.emptyMap(), cfg.getFunctionModuleKeys().get("PERSON"));
        assertEquals(Collections.emptyMap(), cfg.getFunctionModuleIgnores().get("PERSON"));
    }

    @Test
    public void withTriggerFunctionModule() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
    }

    @Test
    public void caseInsensitiveTriggerAndAsKeywords() {
        SapConfiguration cfg = parse("Z_IDM_READ_P AS PERSON TRIGGER Z_IDM_TRIGGER_P");
        assertEquals("PERSON",
                cfg.getFunctionModuleReadNames().keySet().iterator().next(),
                "alias preserved verbatim");
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
    }

    @Test
    public void perTableKeyOverride() {
        // PA1001 uses OBJID instead of PERNR; the user disambiguates with :KEY
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P = E_PA1001:OBJID:KEY");
        Map<String, List<String>> keys = cfg.getFunctionModuleKeys().get("PERSON");
        assertEquals(Collections.singletonList("OBJID"), keys.get("E_PA1001"));
        assertFalse(keys.containsKey("E_PA0000"), "no override expected for E_PA0000");
    }

    @Test
    public void perTableIgnoreOverride_multipleFieldsAcrossTables() {
        SapConfiguration cfg = parse(
                "Z_IDM_READ_P as PERSON = E_PA0000:MANDT:IGNORE,E_PA0000:SPRPS:IGNORE,E_PA0001:MANDT:IGNORE");
        Map<String, List<String>> ignores = cfg.getFunctionModuleIgnores().get("PERSON");
        assertEquals(Arrays.asList("MANDT", "SPRPS"), ignores.get("E_PA0000"));
        assertEquals(Collections.singletonList("MANDT"), ignores.get("E_PA0001"));
    }

    @Test
    public void mixedKeyAndIgnoreOverridesOnSameAlias() {
        SapConfiguration cfg = parse(
                "Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P = "
                        + "E_PA1001:OBJID:KEY,E_PA0000:FLAG1:IGNORE,E_PA0000:FLAG2:IGNORE");
        Map<String, List<String>> keys = cfg.getFunctionModuleKeys().get("PERSON");
        Map<String, List<String>> ignores = cfg.getFunctionModuleIgnores().get("PERSON");
        assertEquals(Collections.singletonList("OBJID"), keys.get("E_PA1001"));
        assertEquals(Arrays.asList("FLAG1", "FLAG2"), ignores.get("E_PA0000"));
    }

    @Test
    public void multipleAliases() {
        SapConfiguration cfg = parse(
                "Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P",
                "Z_IDM_READ_O as ORGUNIT trigger Z_IDM_TRIGGER_O");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_READ_O", cfg.getFunctionModuleReadNames().get("ORGUNIT"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_O", cfg.getFunctionModuleTriggerNames().get("ORGUNIT"));
    }

    @Test
    public void parsingIsIdempotent() {
        SapConfiguration cfg = parse("Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P");
        cfg.parseFunctionModuleDefinitions();
        cfg.parseFunctionModuleDefinitions();
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals(1, cfg.getFunctionModuleReadNames().size(),
                "re-parsing must not accumulate or report a false duplicate");
    }

    @Test
    public void duplicateAliasWithinFunctionModules_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON", "Z_IDM_READ_Q as PERSON"),
                "two function-module entries sharing one alias must be rejected");
    }

    @Test
    public void aliasCollidesWithTables_rejected() {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setTableReadFunction(SapConfiguration.FN_READ_TABLE);
        cfg.setTables(new String[]{"AGR_DEFINE as PERSON"});
        cfg.parseReadTableDefinitions();
        // Now configure a functionModules entry with the same alias - must be rejected at parse time.
        cfg.setFunctionModules(new String[]{"Z_IDM_READ_P as PERSON"});
        assertThrows(ConfigurationException.class, cfg::parseFunctionModuleDefinitions,
                "an alias already used by 'tables' must not be reused by 'functionModules'");
    }

    @Test
    public void missingAsClause_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P PERSON"),
                "missing 'as <ALIAS>' must be reported");
    }

    @Test
    public void missingReadFm_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse(" as PERSON"));
    }

    @Test
    public void missingAlias_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as "));
    }

    @Test
    public void missingTriggerName_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON trigger "));
    }

    @Test
    public void unknownFieldFlag_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON = E_PA0000:MANDT:WHAT"));
    }

    @Test
    public void overrideMissingFieldName_rejected() {
        assertThrows(ConfigurationException.class,
                () -> parse("Z_IDM_READ_P as PERSON = E_PA0000:"),
                "field override must have both table and field");
    }

    @Test
    public void leadingAndTrailingWhitespaceTolerated() {
        SapConfiguration cfg = parse("   Z_IDM_READ_P as PERSON trigger Z_IDM_TRIGGER_P   ");
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
    }

    @Test
    public void emptyAndBlankEntriesSkipped() {
        SapConfiguration cfg = parse("", "  ", "Z_IDM_READ_P as PERSON");
        assertEquals(1, cfg.getFunctionModuleReadNames().size());
        assertTrue(cfg.getFunctionModuleReadNames().containsKey("PERSON"));
    }
}
