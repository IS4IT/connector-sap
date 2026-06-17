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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the native-association parser
 * ({@link SapConfiguration#parseAssociationDefinitions()}). No SAP connection required.
 *
 * <p>Verifies the {@code <sourceClass>.<sourceField> -> <targetClass>.<targetField> as <NAME>
 * [reverse <REVNAME>] [with <field>[,<field>...]]} grammar, the resulting
 * {@link SapConfiguration#getAssociationSpecs()} map, idempotency under repeated calls,
 * and the cross-line uniqueness guard on forward and reverse names. Class-existence checks
 * (does the source/target class actually resolve to a {@code <cfg:tables>} or
 * {@code <cfg:functionModules>} alias?) are out of scope here - they belong to validate-time
 * resolution once the schema is known.
 */
public class SapAssociationParsingTest {

    private SapConfiguration parse(String... defs) {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setAssociations(defs);
        cfg.parseAssociationDefinitions();
        return cfg;
    }

    @Test
    public void minimalForwardOnly() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Map<String, AssociationSpec> specs = cfg.getAssociationSpecs();
        assertEquals(1, specs.size());
        AssociationSpec s = specs.get("ACTGROUPS");
        assertEquals("ACTGROUPS", s.getName());
        assertEquals("USER", s.getSourceClass());
        assertEquals("ACTIVITYGROUPS.AGR_NAME", s.getSourceField());
        assertEquals("ACTIVITYGROUP", s.getTargetClass());
        assertEquals("AGR_NAME", s.getTargetField());
        assertNull(s.getReverseName(), "no reverse clause declared");
        assertTrue(s.getWithFields().isEmpty(), "no with clause declared");
    }

    @Test
    public void withClauseOnly() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " with FROM_DAT, TO_DAT, AGR_TEXT, ORG_FLAG");
        AssociationSpec s = cfg.getAssociationSpecs().get("ACTGROUPS");
        assertEquals(Arrays.asList("FROM_DAT", "TO_DAT", "AGR_TEXT", "ORG_FLAG"), s.getWithFields());
        assertNull(s.getReverseName());
    }

    @Test
    public void reverseClauseOnly() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " reverse ACTGROUP_MEMBERS");
        AssociationSpec s = cfg.getAssociationSpecs().get("ACTGROUPS");
        assertEquals("ACTGROUP_MEMBERS", s.getReverseName());
        assertTrue(s.getWithFields().isEmpty());
    }

    @Test
    public void bothClauses_reverseBeforeWith() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " reverse ACTGROUP_MEMBERS with FROM_DAT, TO_DAT");
        AssociationSpec s = cfg.getAssociationSpecs().get("ACTGROUPS");
        assertEquals("ACTGROUP_MEMBERS", s.getReverseName());
        assertEquals(Arrays.asList("FROM_DAT", "TO_DAT"), s.getWithFields());
    }

    @Test
    public void fmBackedSource_dottedSourceField() {
        SapConfiguration cfg = parse(
                "PERSON.E_PA0001.PLANS -> POSITION.OBJID as currentPosition");
        AssociationSpec s = cfg.getAssociationSpecs().get("currentPosition");
        assertEquals("PERSON", s.getSourceClass());
        // The full attribute name within PERSON's schema, with the dot preserved.
        assertEquals("E_PA0001.PLANS", s.getSourceField());
        assertEquals("POSITION", s.getTargetClass());
        assertEquals("OBJID", s.getTargetField());
    }

    @Test
    public void tableBackedSource_singleSourceField() {
        SapConfiguration cfg = parse(
                "STAFF.MANAGER_ID -> STAFF.STAFF_ID as managerOf");
        AssociationSpec s = cfg.getAssociationSpecs().get("managerOf");
        assertEquals("STAFF", s.getSourceClass());
        assertEquals("MANAGER_ID", s.getSourceField());
        assertEquals("STAFF", s.getTargetClass());
        assertEquals("STAFF_ID", s.getTargetField());
    }

    @Test
    public void caseInsensitive_asReverseWithKeywords() {
        SapConfiguration cfg = parse(
                "USER.PROFILES.BAPIPROF -> PROFILE.BAPIPROF AS USRPROFILES"
                        + " REVERSE PROFILE_MEMBERS WITH BAPIPTEXT");
        AssociationSpec s = cfg.getAssociationSpecs().get("USRPROFILES");
        assertEquals("PROFILE_MEMBERS", s.getReverseName());
        assertEquals(Collections.singletonList("BAPIPTEXT"), s.getWithFields());
    }

    @Test
    public void multipleEntries() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS",
                "USER.PROFILES.BAPIPROF       -> PROFILE.BAPIPROF      as USRPROFILES",
                "USER.GROUPS.USERGROUP        -> GROUP.USERGROUP       as USRGROUPS");
        Map<String, AssociationSpec> specs = cfg.getAssociationSpecs();
        assertEquals(3, specs.size());
        assertTrue(specs.containsKey("ACTGROUPS"));
        assertTrue(specs.containsKey("USRPROFILES"));
        assertTrue(specs.containsKey("USRGROUPS"));
    }

    @Test
    public void parsingIsIdempotent() {
        SapConfiguration cfg = parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        cfg.parseAssociationDefinitions();
        cfg.parseAssociationDefinitions();
        assertEquals(1, cfg.getAssociationSpecs().size(),
                "re-parsing must not accumulate or report a false duplicate");
    }

    @Test
    public void duplicateForwardName_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS",
                "USER.PROFILES.BAPIPROF       -> PROFILE.BAPIPROF      as ACTGROUPS"),
                "two associations sharing one forward name must be rejected");
    }

    @Test
    public void duplicateReverseName_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS reverse MEMBERS",
                "USER.PROFILES.BAPIPROF       -> PROFILE.BAPIPROF      as USRPROFILES reverse MEMBERS"));
    }

    @Test
    public void forwardCollidesWithReverse_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS reverse MEMBERS",
                "USER.PROFILES.BAPIPROF       -> PROFILE.BAPIPROF      as MEMBERS"),
                "forward name colliding with an earlier reverse name must be rejected");
    }

    @Test
    public void reverseCollidesWithForward_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS",
                "USER.PROFILES.BAPIPROF       -> PROFILE.BAPIPROF      as USRPROFILES reverse ACTGROUPS"),
                "reverse name colliding with an earlier forward name must be rejected");
    }

    @Test
    public void missingArrow_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME ACTIVITYGROUP.AGR_NAME as ACTGROUPS"));
    }

    @Test
    public void missingAsClause_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME ACTGROUPS"));
    }

    @Test
    public void emptyName_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as "));
    }

    @Test
    public void emptySource_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                " -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"));
    }

    @Test
    public void emptyTarget_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME ->  as ACTGROUPS"));
    }

    @Test
    public void sourceWithoutDot_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"),
                "source must carry a dotted field path");
    }

    @Test
    public void targetWithoutDot_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP as ACTGROUPS"),
                "target must carry a dotted field path");
    }

    @Test
    public void emptyReverseName_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS reverse "));
    }

    @Test
    public void emptyWithClause_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with "));
    }

    @Test
    public void emptyFieldInWithList_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " with FROM_DAT,,TO_DAT"),
                "empty field between commas must be rejected");
    }

    @Test
    public void withBeforeReverse_rejected() {
        assertThrows(ConfigurationException.class, () -> parse(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " with FROM_DAT reverse MEMBERS"),
                "'reverse' must precede 'with' in v1");
    }

    @Test
    public void whitespaceTolerated() {
        SapConfiguration cfg = parse(
                "  USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS  "
                        + "  reverse  MEMBERS    with  FROM_DAT  ,  TO_DAT   ");
        AssociationSpec s = cfg.getAssociationSpecs().get("ACTGROUPS");
        assertEquals("MEMBERS", s.getReverseName());
        assertEquals(Arrays.asList("FROM_DAT", "TO_DAT"), s.getWithFields());
    }

    @Test
    public void emptyAndBlankEntriesSkipped() {
        SapConfiguration cfg = parse("", "  ",
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        assertEquals(1, cfg.getAssociationSpecs().size());
    }
}
