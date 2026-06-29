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

import org.identityconnectors.framework.common.objects.ObjectClass;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for {@link SapGenericConfiguration} (read-only connector). No SAP connection required.
 *
 * <p>Verifies that the generic configuration inherits the shared table / function-module read parsing from
 * {@link AbstractSapConfiguration}, that {@code validate()} parses that read config without needing any
 * SAP-UM parameters, and - the point of the read-only connector - that it exposes none of the SAP-UM
 * ({@code BAPI_USER_*}) configuration properties.
 */
public class SapGenericConfigurationParsingTest {

    private SapGenericConfiguration minimalConnection() {
        SapGenericConfiguration cfg = new SapGenericConfiguration();
        cfg.setHost("sap.example.test");
        cfg.setUser("idm");
        cfg.setPlainPassword("secret");
        cfg.setClient("100");
        return cfg;
    }

    @Test
    public void inheritsTableParsing() {
        SapGenericConfiguration cfg = new SapGenericConfiguration();
        cfg.setTables(new String[]{"AGR_DEFINE as ACTIVITYGROUP=MANDT:3:IGNORE,AGR_NAME:30:KEY,PARENT_AGR:30"});
        cfg.parseTableDefinitions();
        assertEquals("AGR_DEFINE", cfg.getTableNames().get("ACTIVITYGROUP"));
        assertEquals(Collections.singletonList("AGR_NAME"), cfg.getTableKeys().get("ACTIVITYGROUP"));
    }

    @Test
    public void inheritsFunctionModuleParsing() {
        SapGenericConfiguration cfg = new SapGenericConfiguration();
        cfg.setFunctionModules(new String[]{"Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P"});
        cfg.parseFunctionModuleDefinitions();
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
        assertEquals("Z_IDM_TRIGGER_P", cfg.getFunctionModuleTriggerNames().get("PERSON"));
        assertEquals(Arrays.asList("PERNR", "OBJID"), cfg.getFunctionModuleKeyCandidates().get("PERSON"));
    }

    @Test
    public void validateParsesReadConfigWithoutUmParams() {
        SapGenericConfiguration cfg = minimalConnection();
        cfg.setFunctionModules(new String[]{"Z_IDM_READ_P as PERSON keys PERNR"});
        cfg.validate();
        assertEquals("Z_IDM_READ_P", cfg.getFunctionModuleReadNames().get("PERSON"));
    }

    @Test
    public void accountClassNameIsFrameworkDefault() {
        // the generic connector has no account object class; the shared base returns the framework default
        assertEquals(ObjectClass.ACCOUNT_NAME, new SapGenericConfiguration().getAccountClassName());
    }

    @Test
    public void hasNoSapUmConfigurationProperties() throws Exception {
        // The point of the read-only connector: none of the SAP-UM (BAPI_USER_*) params are exposed here.
        for (String umGetter : new String[]{"getUseTransaction", "getTableParameterNames",
                "getChangePasswordAtNextLogon", "getAlsoReadLoginInfo", "getReadOnlyParams",
                "getHideIndirectActivitygroups", "getBaseAccountQuery", "getUseNativeClassNames",
                "getConsiderGlobalLock", "getPwdChangeErrorIsFatal",
                // these two were moved to the UM config because only the SAP-UM account/profile paths use them
                "getUseNativeNames", "getFailWhenTruncating"}) {
            assertThrows(NoSuchMethodException.class,
                    () -> SapGenericConfiguration.class.getMethod(umGetter),
                    umGetter + " must NOT be exposed by the generic (read-only) configuration");
        }
        // ...but the shared connection + read params ARE inherited.
        assertNotNull(SapGenericConfiguration.class.getMethod("getFunctionModules"));
        assertNotNull(SapGenericConfiguration.class.getMethod("getTables"));
        assertNotNull(SapGenericConfiguration.class.getMethod("getHost"));
    }
}
