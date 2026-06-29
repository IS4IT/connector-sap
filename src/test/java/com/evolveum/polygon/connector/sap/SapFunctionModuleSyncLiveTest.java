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
import org.identityconnectors.framework.common.objects.SyncDelta;
import org.identityconnectors.framework.common.objects.SyncDeltaType;
import org.identityconnectors.framework.common.objects.SyncToken;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Direct-JCo live test for the function-module sync path. Doesn't go through midPoint - midPoint
 * sync invocation requires synchronization tasks and is out of scope here. Instead, instantiates
 * {@link SapConnector} in-process, points it at the SAP system from {@code test.properties} with
 * a {@code functionModules} entry, and exercises {@link SapConnector#getLatestSyncToken} and
 * {@link SapConnector#sync} directly.
 *
 * <p>Skipped when {@code test.properties} is absent (so {@code mvn test} stays green without the
 * test rig). The TRIGGER FM {@code Z_IDM_TRIGGER_P} on J11 takes I_AEDAT (DATE); we pass the epoch
 * so every existing P object qualifies as "changed since" and is emitted.
 */
public class SapFunctionModuleSyncLiveTest {

    private static final String CONFIG_FILE = "test.properties";

    private static Properties props;
    /** Set in {@link #loadProps()}: true only when test.properties is present AND SAP is reachable. */
    private static boolean sapReachable;

    @BeforeAll
    static void loadProps() throws Exception {
        try (InputStream in = SapFunctionModuleSyncLiveTest.class.getClassLoader().getResourceAsStream(CONFIG_FILE)) {
            if (in == null) {
                return;
            }
            props = new Properties();
            props.load(in);
        }
        // test.properties being present only means we know HOW to reach SAP, not that SAP is up. Probe it
        // once so an unreachable SAP skips the tests instead of failing every connection below.
        sapReachable = SapLiveTestSupport.sapReachable(buildConfiguration(props));
    }

    @Test
    public void getLatestSyncTokenAndSyncEmitDeltasForFunctionModuleBackedClass() {
        assumeTrue(props != null && sapReachable, "live SAP system not available - skipping");

        SapConfiguration cfg = buildConfiguration(props);
        SapConnector connector = new SapConnector();
        try {
            connector.init(cfg);

            ObjectClass personClass = new ObjectClass("PERSON");

            SyncToken latest = connector.getLatestSyncToken(personClass);
            assertNotNull(latest, "getLatestSyncToken must return a token");
            assertTrue(latest.getValue() instanceof Long,
                    "FM sync token value must be Long ms-since-epoch, got: " + latest.getValue());

            List<SyncDelta> deltas = new ArrayList<>();
            // Anchor at the epoch so every existing P object qualifies as "modified since".
            connector.sync(personClass, new SyncToken(0L), d -> {
                deltas.add(d);
                return true;
            }, null);

            assertFalse(deltas.isEmpty(),
                    "TRIGGER FM Z_IDM_TRIGGER_P should report at least one P object since epoch on J11");
            for (SyncDelta d : deltas) {
                assertEquals(SyncDeltaType.CREATE_OR_UPDATE, d.getDeltaType(),
                        "FM sync only emits CREATE_OR_UPDATE deltas in v1; got: " + d.getDeltaType());
                assertNotNull(d.getUid(), "every delta must carry a Uid");
                assertNotNull(d.getObject(), "every delta must carry the rebuilt ConnectorObject");
                assertEquals("PERSON", d.getObject().getObjectClass().getObjectClassValue(),
                        "rebuilt object must be on the same FM-backed class");
            }
            // The known J11 P object - confirms the trigger -> read -> emit chain landed on a real row.
            assertTrue(deltas.stream().anyMatch(d -> "00000001".equals(d.getUid().getUidValue())),
                    "expected the J11 test P object (00000001) among the emitted deltas; got uids: "
                            + deltas.stream().map(d -> d.getUid().getUidValue()).toList());
        } finally {
            try {
                connector.dispose();
            } catch (Exception ignore) {
            }
        }
    }

    private static SapConfiguration buildConfiguration(Properties p) {
        SapConfiguration c = new SapConfiguration();
        if (p.containsKey("loadBalancing")) {
            c.setLoadBalancing(Boolean.parseBoolean(p.getProperty("loadBalancing")));
        }
        c.setHost(p.getProperty("host"));
        if (p.containsKey("port")) {
            c.setPort(p.getProperty("port"));
        }
        c.setUser(p.getProperty("user"));
        c.setPlainPassword(p.getProperty("password"));
        if (p.containsKey("logonGroup")) {
            c.setLogonGroup(p.getProperty("logonGroup"));
        }
        c.setSystemId(p.getProperty("r3name"));
        if (p.containsKey("systemNumber")) {
            c.setSystemNumber(p.getProperty("systemNumber"));
        }
        c.setClient(p.getProperty("client"));
        if (p.containsKey("lang")) {
            c.setLang(p.getProperty("lang"));
        }
        // The full BAPI_FUNCTION_LIST is not needed for this scoped sync test; just verify the
        // configured READ + TRIGGER FMs themselves resolve, which the connector schema build does
        // anyway. Skipping the BAPI permission probe keeps the test focused.
        c.setTestBapiFunctionPermission(Boolean.FALSE);
        c.setFunctionModules(new String[]{
                "Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P"
        });
        return c;
    }
}
