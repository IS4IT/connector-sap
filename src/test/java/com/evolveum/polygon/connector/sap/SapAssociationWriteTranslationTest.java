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

import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObjectIdentification;
import org.identityconnectors.framework.common.objects.ConnectorObjectReference;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline unit tests for {@link SapConnector#translateAssociationAttributesToLegacy} - the inbound
 * write-side translation that converts ConnId 1.6 {@code ConnectorObjectReference} values on
 * native-association attributes into the legacy multi-valued string attributes the existing
 * {@code assignActivityGroups} / {@code assignProfiles} / generic table-update channels consume.
 *
 * <p>No SAP connection required. Constructs {@link ConnectorObjectReference} values directly,
 * calls the static helper, and asserts on the resulting attribute set.
 */
public class SapAssociationWriteTranslationTest {

    private static Map<String, AssociationSpec> parsedSpecs(String... entries) {
        SapConfiguration cfg = new SapConfiguration();
        cfg.setAssociations(entries);
        cfg.parseAssociationDefinitions();
        return cfg.getAssociationSpecs();
    }

    private static ConnectorObjectReference refTo(String targetClass, String name, Attribute... extras) {
        Set<Attribute> attrs = new LinkedHashSet<>();
        attrs.add(new Name(name));
        if (extras != null) {
            attrs.addAll(Arrays.asList(extras));
        }
        return new ConnectorObjectReference(new ConnectorObjectIdentification(new ObjectClass(targetClass), attrs));
    }

    private static Map<String, Attribute> byName(Set<Attribute> attrs) {
        Map<String, Attribute> map = new LinkedHashMap<>();
        for (Attribute a : attrs) {
            map.put(a.getName(), a);
        }
        return map;
    }

    @Test
    public void noSpecs_returnsInputUnchanged() {
        Set<Attribute> in = Collections.singleton(AttributeBuilder.build("foo", "bar"));
        Set<Attribute> out = SapConnector.translateAssociationAttributesToLegacy(in, Collections.emptyMap());
        assertEquals(in, out, "no associations configured -> input unchanged");
    }

    @Test
    public void noAssociationAttrsInInput_returnsInputUnchanged() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Set<Attribute> in = new LinkedHashSet<>(Arrays.asList(
                AttributeBuilder.build(Name.NAME, "user1"),
                AttributeBuilder.build("ADDRESS.FIRSTNAME", "Alice")));
        Set<Attribute> out = SapConnector.translateAssociationAttributesToLegacy(in, specs);
        assertEquals(in, out, "no inbound association attr -> set returned unchanged");
    }

    @Test
    public void singleReferenceNoMetadata_emitsBareKey() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS",
                Collections.singletonList(refTo("ACTIVITYGROUP", "SAP_AUDITOR_A")));
        Set<Attribute> in = new LinkedHashSet<>(Collections.singletonList(actGroups));

        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(in, specs));
        assertNull(out.get("ACTGROUPS"), "native attr must be removed from translated set");
        Attribute legacy = out.get("ACTIVITYGROUPS");
        assertNotNull(legacy, "legacy ACTIVITYGROUPS attribute must be synthesised");
        assertEquals(Collections.singletonList("SAP_AUDITOR_A"), legacy.getValue(),
                "no with-fields -> bare key string");
    }

    @Test
    public void multipleReferencesNoMetadata_emitsBareKeys() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Arrays.asList(
                refTo("ACTIVITYGROUP", "ROLE_A"),
                refTo("ACTIVITYGROUP", "ROLE_B")));
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs));
        assertEquals(Arrays.asList("ROLE_A", "ROLE_B"), out.get("ACTIVITYGROUPS").getValue());
    }

    @Test
    public void referenceWithMetadata_emitsXmlEnvelope() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " with FROM_DAT, TO_DAT, AGR_TEXT");
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                refTo("ACTIVITYGROUP", "ROLE_X",
                        AttributeBuilder.build("FROM_DAT", "20260101"),
                        AttributeBuilder.build("TO_DAT", "99991231"),
                        AttributeBuilder.build("AGR_TEXT", "Audit role"))));
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs));
        Attribute legacy = out.get("ACTIVITYGROUPS");
        assertNotNull(legacy);
        assertEquals(1, legacy.getValue().size());
        String xml = (String) legacy.getValue().get(0);
        assertTrue(xml.startsWith("<?xml"), "envelope must start with the XML declaration so the legacy Item parser switches to XML mode: " + xml);
        assertTrue(xml.contains("<AGR_NAME>ROLE_X</AGR_NAME>"), "missing key field element: " + xml);
        assertTrue(xml.contains("<FROM_DAT>20260101</FROM_DAT>"), "missing FROM_DAT: " + xml);
        assertTrue(xml.contains("<TO_DAT>99991231</TO_DAT>"), "missing TO_DAT: " + xml);
        assertTrue(xml.contains("<AGR_TEXT>Audit role</AGR_TEXT>"), "missing AGR_TEXT: " + xml);
    }

    @Test
    public void absentWithFieldsAreOmitted() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS"
                        + " with FROM_DAT, TO_DAT");
        // No FROM_DAT/TO_DAT on the reference - the helper must still emit the key, just no metadata elements.
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                refTo("ACTIVITYGROUP", "ROLE_Y")));
        String xml = (String) byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs)).get("ACTIVITYGROUPS").getValue().get(0);
        assertTrue(xml.contains("<AGR_NAME>ROLE_Y</AGR_NAME>"));
        assertTrue(!xml.contains("FROM_DAT"), "FROM_DAT absent on reference -> must not appear in xml: " + xml);
        assertTrue(!xml.contains("TO_DAT"), "TO_DAT absent on reference -> must not appear in xml: " + xml);
    }

    @Test
    public void xmlEscapingOnSpecialChars() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with AGR_TEXT");
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                refTo("ACTIVITYGROUP", "ROLE_<&>",
                        AttributeBuilder.build("AGR_TEXT", "M&Ms \"finance\" team"))));
        String xml = (String) byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs)).get("ACTIVITYGROUPS").getValue().get(0);
        assertTrue(xml.contains("ROLE_&lt;&amp;&gt;"), "key value must be escaped: " + xml);
        assertTrue(xml.contains("M&amp;Ms &quot;finance&quot; team"), "AGR_TEXT must be escaped: " + xml);
    }

    @Test
    public void emptyInboundAssociation_emitsEmptyLegacyAttribute() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        // empty list = midPoint signalling "clear assignment". Legacy code path needs to see the
        // legacy attribute present (Table.isUpdate() trip), even if it holds no values.
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Collections.emptyList());
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs));
        assertNull(out.get("ACTGROUPS"), "native attr must be removed");
        Attribute legacy = out.get("ACTIVITYGROUPS");
        assertNotNull(legacy, "legacy attribute must be synthesised even for empty inbound");
        assertTrue(legacy.getValue() == null || legacy.getValue().isEmpty(),
                "synthesised legacy must be empty: " + legacy.getValue());
    }

    @Test
    public void mergesWithExistingLegacyValues() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Set<Attribute> in = new LinkedHashSet<>(Arrays.asList(
                AttributeBuilder.build("ACTIVITYGROUPS", "EXISTING_ROLE"),
                AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                        refTo("ACTIVITYGROUP", "NEW_ROLE")))));
        List<Object> values = byName(SapConnector.translateAssociationAttributesToLegacy(in, specs))
                .get("ACTIVITYGROUPS").getValue();
        assertEquals(Arrays.asList("EXISTING_ROLE", "NEW_ROLE"), values,
                "existing legacy values must be merged with translated ones");
    }

    @Test
    public void multipleSpecs_eachLandsInItsOwnLegacyTable() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS",
                "USER.PROFILES.BAPIPROF -> PROFILE.BAPIPROF as USRPROFILES");
        Set<Attribute> in = new LinkedHashSet<>(Arrays.asList(
                AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                        refTo("ACTIVITYGROUP", "ROLE_1"))),
                AttributeBuilder.build("USRPROFILES", Collections.singletonList(
                        refTo("PROFILE", "PROFILE_1")))));
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(in, specs));
        assertNull(out.get("ACTGROUPS"));
        assertNull(out.get("USRPROFILES"));
        assertEquals(Collections.singletonList("ROLE_1"), out.get("ACTIVITYGROUPS").getValue());
        assertEquals(Collections.singletonList("PROFILE_1"), out.get("PROFILES").getValue());
    }

    @Test
    public void specsWithNonUserSourceAreIgnored() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "PERSON.E_PA0001.PLANS -> POSITION.OBJID as currentPosition",
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        Set<Attribute> in = new LinkedHashSet<>(Arrays.asList(
                AttributeBuilder.build("currentPosition", Collections.singletonList(
                        refTo("POSITION", "POS_42"))),
                AttributeBuilder.build("ACTGROUPS", Collections.singletonList(
                        refTo("ACTIVITYGROUP", "ROLE_Z")))));
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(in, specs));
        // currentPosition must pass through untouched because its source is PERSON, not USER -
        // the write path on USER must not consume PERSON's association.
        assertNotNull(out.get("currentPosition"));
        // ACTGROUPS must be translated.
        assertNull(out.get("ACTGROUPS"));
        assertEquals(Collections.singletonList("ROLE_Z"), out.get("ACTIVITYGROUPS").getValue());
    }

    @Test
    public void referenceWithoutNameIsSkipped() {
        Map<String, AssociationSpec> specs = parsedSpecs(
                "USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS");
        // Reference with no Name attribute (only a non-identifying attribute) - the helper must
        // skip it rather than emit a malformed legacy value. ConnId requires at least one
        // attribute on a ConnectorObjectIdentification, so we use a placeholder that is NOT Name.
        ConnectorObjectReference bad = new ConnectorObjectReference(new ConnectorObjectIdentification(
                new ObjectClass("ACTIVITYGROUP"),
                Collections.singleton(AttributeBuilder.build("placeholder", "x"))));
        Attribute actGroups = AttributeBuilder.build("ACTGROUPS", Arrays.asList(
                bad, refTo("ACTIVITYGROUP", "ROLE_OK")));
        Map<String, Attribute> out = byName(SapConnector.translateAssociationAttributesToLegacy(
                Collections.singleton(actGroups), specs));
        assertEquals(Collections.singletonList("ROLE_OK"), out.get("ACTIVITYGROUPS").getValue(),
                "reference without Name must be silently skipped");
    }
}
