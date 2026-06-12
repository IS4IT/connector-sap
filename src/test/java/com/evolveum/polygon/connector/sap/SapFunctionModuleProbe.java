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

import com.sap.conn.jco.JCoDestination;
import com.sap.conn.jco.JCoDestinationManager;
import com.sap.conn.jco.JCoFunction;
import com.sap.conn.jco.JCoFunctionTemplate;
import com.sap.conn.jco.JCoListMetaData;
import com.sap.conn.jco.JCoMetaData;
import com.sap.conn.jco.JCoRecordMetaData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Throwaway live introspection probe for the function-module object-types feature plan.
 * Dumps the JCo signature of {@code Z_IDM_READ_P} and {@code Z_IDM_TRIGGER_P} on the configured
 * SAP system so we can confirm what the auto-detect algorithm will see (parameter optionality,
 * types DATE/TIME/CHAR/STRING, output TABLES, output field types, DDIC isKey flags).
 *
 * <p>Not part of the regular suite contract - this is a research probe to validate the design
 * assumptions before writing feature code. Safe to leave in the tree (it just dumps metadata,
 * skips when test.properties is absent, executes nothing on the SAP side beyond
 * {@code destination.ping()} + repository lookups).
 */
public class SapFunctionModuleProbe {

    private static final String CONFIG_FILE = "test.properties";
    private static final String[] FMS_TO_PROBE = {"Z_IDM_READ_P", "Z_IDM_TRIGGER_P"};

    private static Properties props;

    @BeforeAll
    static void loadProps() throws Exception {
        try (InputStream in = SapFunctionModuleProbe.class.getClassLoader().getResourceAsStream(CONFIG_FILE)) {
            if (in == null) {
                return;
            }
            props = new Properties();
            props.load(in);
        }
    }

    @Test
    public void probeFunctionModules() throws Exception {
        assumeTrue(props != null, CONFIG_FILE + " not found - skipping probe");

        SapConfiguration cfg = buildMinimalConfiguration(props);
        SapConnector connector = new SapConnector();
        try {
            connector.init(cfg);
            JCoDestination destination = JCoDestinationManager.getDestination(cfg.getFinalDestinationName());

            for (String fmName : FMS_TO_PROBE) {
                System.out.println();
                System.out.println("========================================================================");
                System.out.println("Function module: " + fmName);
                System.out.println("========================================================================");

                JCoFunctionTemplate tpl = destination.getRepository().getFunctionTemplate(fmName);
                if (tpl == null) {
                    System.out.println("  NOT FOUND in repository (FM is not installed or not RFC-enabled)");
                    continue;
                }
                JCoFunction fn = tpl.getFunction();
                assertNotNull(fn, "function created from template");

                dumpParameterList("IMPORT", fn.getImportParameterList() == null ? null
                        : fn.getImportParameterList().getListMetaData());
                dumpParameterList("EXPORT", fn.getExportParameterList() == null ? null
                        : fn.getExportParameterList().getListMetaData());
                dumpParameterList("CHANGING", fn.getChangingParameterList() == null ? null
                        : fn.getChangingParameterList().getListMetaData());

                // TABLES (the output rows for READ FMs / OBJID list for TRIGGER FMs)
                JCoListMetaData tablesMeta = fn.getTableParameterList() == null ? null
                        : fn.getTableParameterList().getListMetaData();
                if (tablesMeta == null || tablesMeta.getFieldCount() == 0) {
                    System.out.println("  TABLES: (none)");
                } else {
                    System.out.println("  TABLES (" + tablesMeta.getFieldCount() + "):");
                    for (int i = 0; i < tablesMeta.getFieldCount(); i++) {
                        String tName = tablesMeta.getName(i);
                        System.out.println("    " + tName
                                + "   optional=" + tablesMeta.isOptional(i)
                                + "   typeName=" + typeName(tablesMeta.getType(i)));
                        JCoRecordMetaData rmd = fn.getTableParameterList().getTable(tName).getRecordMetaData();
                        if (rmd == null) {
                            System.out.println("      (no record metadata)");
                            continue;
                        }
                        System.out.println("      fields (" + rmd.getFieldCount() + "):");
                        for (int f = 0; f < rmd.getFieldCount(); f++) {
                            System.out.printf("        %-20s type=%-10s len=%-4d class=%s%n",
                                    rmd.getName(f),
                                    typeName(rmd.getType(f)),
                                    rmd.getLength(f),
                                    safeClassName(rmd, f));
                        }
                    }
                }
            }
        } finally {
            try {
                connector.dispose();
            } catch (Exception ignore) {
            }
        }
    }

    private static void dumpParameterList(String label, JCoListMetaData md) {
        if (md == null || md.getFieldCount() == 0) {
            System.out.println("  " + label + ": (none)");
            return;
        }
        System.out.println("  " + label + " (" + md.getFieldCount() + "):");
        for (int i = 0; i < md.getFieldCount(); i++) {
            System.out.printf("    %-22s type=%-10s optional=%-5s isStructure=%-5s default=%s%n",
                    md.getName(i),
                    typeName(md.getType(i)),
                    md.isOptional(i),
                    md.isStructure(i),
                    md.getDefault(i));
        }
    }

    private static String typeName(int type) {
        switch (type) {
            case JCoMetaData.TYPE_CHAR:      return "CHAR";
            case JCoMetaData.TYPE_DATE:      return "DATE";
            case JCoMetaData.TYPE_TIME:      return "TIME";
            case JCoMetaData.TYPE_NUM:       return "NUM";
            case JCoMetaData.TYPE_BCD:       return "BCD";
            case JCoMetaData.TYPE_FLOAT:     return "FLOAT";
            case JCoMetaData.TYPE_INT:       return "INT";
            case JCoMetaData.TYPE_INT2:      return "INT2";
            case JCoMetaData.TYPE_INT1:      return "INT1";
            case JCoMetaData.TYPE_INT8:      return "INT8";
            case JCoMetaData.TYPE_BYTE:      return "BYTE";
            case JCoMetaData.TYPE_ITAB:      return "ITAB";
            case JCoMetaData.TYPE_STRUCTURE: return "STRUCTURE";
            case JCoMetaData.TYPE_STRING:    return "STRING";
            case JCoMetaData.TYPE_XSTRING:   return "XSTRING";
            case JCoMetaData.TYPE_DECF16:    return "DECF16";
            case JCoMetaData.TYPE_DECF34:    return "DECF34";
            case JCoMetaData.TYPE_UTCLONG:   return "UTCLONG";
            case JCoMetaData.TYPE_UTCSECOND: return "UTCSECOND";
            default:                         return "?(" + type + ")";
        }
    }

    private static String safeClassName(JCoRecordMetaData rmd, int i) {
        try {
            return rmd.getClassNameOfField(i);
        } catch (Throwable t) {
            return "n/a";
        }
    }

    private static SapConfiguration buildMinimalConfiguration(Properties p) {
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
        // The connector's test() helper checks BAPI_FUNCTION_LIST availability; we don't run it here.
        c.setTestBapiFunctionPermission(Boolean.FALSE);
        return c;
    }
}
