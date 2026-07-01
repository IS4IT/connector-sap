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

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link SapHCMConfiguration#validate()} - specifically that {@code RFC_READ_TABLE} is
 * required only when the IT0105 subtypes are not configured explicitly (otherwise HCM can run over the
 * supported BAPIs alone) - and for {@link SapHCMConnector#cleanSubtypes}. No SAP connection is needed.
 */
public class SapHCMConfigurationTest {

    private SapHCMConfiguration config() {
        SapHCMConfiguration c = new SapHCMConfiguration();
        c.setHost("sap.example.com");
        c.setUser("IDM");
        c.setPassword(new GuardedString("secret".toCharArray()));
        c.setClient("100");
        return c;
    }

    @Test
    public void testDefaultsAreReadTableAndTransactionOn() {
        SapHCMConfiguration hcm = new SapHCMConfiguration();
        assertEquals(SapHCMConfiguration.FN_READ_TABLE, hcm.getTableReadFunction());
        assertTrue(hcm.isReadTableMode());
        assertEquals(Boolean.TRUE, hcm.getUseTransaction());

        // the base default `tables` is empty; the SAP-UM role/group tables live on SapConfiguration, so
        // neither HCM nor the read-only connector inherits them
        assertEquals(0, hcm.getTables().length);
        assertEquals(0, new SapGenericConfiguration().getTables().length);

        // the read-only connector shares the RFC_READ_TABLE default
        assertEquals(SapHCMConfiguration.FN_READ_TABLE, new SapGenericConfiguration().getTableReadFunction());

        // SAP-UM is unchanged: legacy table-read default and its two role/group default tables
        assertEquals(SapHCMConfiguration.FN_GET_TABLE_ENTRIES, new SapConfiguration().getTableReadFunction());
        assertEquals(2, new SapConfiguration().getTables().length);
    }

    @Test
    public void testLegacyModeRejectedWhenSubtypesNotConfigured() {
        SapHCMConfiguration c = config();
        c.setTableReadFunction(SapHCMConfiguration.FN_GET_TABLE_ENTRIES); // force the legacy path
        ConfigurationException ex = assertThrows(ConfigurationException.class, c::validate);
        assertTrue(ex.getMessage().contains("infotype105Subtypes"));
    }

    @Test
    public void testReadTableModeAllowsT591ADiscovery() {
        SapHCMConfiguration c = config(); // RFC_READ_TABLE by default
        c.validate(); // no exception: subtypes can be read from T591A
    }

    @Test
    public void testConfiguredSubtypesAllowBapiOnlyMode() {
        SapHCMConfiguration c = config();
        c.setTableReadFunction(SapHCMConfiguration.FN_GET_TABLE_ENTRIES); // legacy / BAPI-only
        c.setInfotype105Subtypes(new String[]{"0010", "0001"});
        c.validate(); // no exception: T591A is not needed, so RFC_READ_TABLE is not required
    }

    @Test
    public void testEmptyMultivalueIsTreatedAsUnset() {
        SapHCMConfiguration c = config();
        c.setTableReadFunction(SapHCMConfiguration.FN_GET_TABLE_ENTRIES);
        c.setInfotype105Subtypes(new String[]{""}); // ConnId's empty multivalue
        assertThrows(ConfigurationException.class, c::validate);
    }

    @Test
    public void testCleanSubtypes() {
        assertEquals(List.of(), SapHCMConnector.cleanSubtypes(null));
        assertEquals(List.of(), SapHCMConnector.cleanSubtypes(new String[]{"", "  "}));
        assertEquals(Arrays.asList("0010", "0001"),
                SapHCMConnector.cleanSubtypes(new String[]{" 0010 ", "0001", "0010", ""}));
    }
}
