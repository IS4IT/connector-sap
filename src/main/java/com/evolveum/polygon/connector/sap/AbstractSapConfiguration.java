/*
 * Copyright (c) 2010-2016 Evolveum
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

import com.sap.conn.jco.JCo;
import com.sap.conn.jco.ext.DestinationDataProvider;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.spi.AbstractConfiguration;
import org.identityconnectors.framework.spi.ConfigurationProperty;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.identityconnectors.common.StringUtil.isBlank;
import static org.identityconnectors.common.StringUtil.isNotEmpty;

/**
 * Shared configuration base for every connector in this bundle: SAP connection settings plus the generic
 * table / function-module read configuration (and the native associations feature). Concrete subclasses add
 * their own connector-specific properties - {@link SapConfiguration} (SAP-UM accounts) adds the
 * {@code BAPI_USER_*} knobs; {@link SapGenericConfiguration} (read-only) adds nothing.
 * <p>
 * ConnId enumerates {@code @ConfigurationProperty} getters including inherited ones, so the properties
 * declared here appear in every subclass's configuration schema. The {@code order} values follow functional
 * bands so the GUI groups them sensibly:
 * <ul>
 *   <li>{@code 10-59} - connection (server/logon, authentication, SNC, connection pool, tracing)</li>
 *   <li>{@code 60-79} - general behaviour (truncation/warning handling, test probe, naming, non-fatal codes)</li>
 *   <li>{@code 100-199} - the concrete connector's object-type parameters. Left free in this base so that
 *       SAP-UM ({@link SapConfiguration}) and a future SAP-HCM configuration occupy the same slot - after
 *       the connection settings and before the shared read "helpers".</li>
 *   <li>{@code 200-299} - the shared table / function-module read configuration (the "helper" object types,
 *       which are secondary to a writing connector's own object type).</li>
 * </ul>
 * Existing resources reference configuration properties by name, not by {@code order}, so re-banding the
 * order only changes the GUI grouping and never affects stored resources.
 */
public abstract class AbstractSapConfiguration extends AbstractConfiguration {

    private Boolean loadBalancing = false;

    private String host;

    private String port = "3334";

    private String user;

    private GuardedString password;

    private String logonGroup = "SPACE"; // default logon group shipped with every SAP NW application server

    /**
     * r3Name in SAP
     */
    private String systemId;

    private String systemNumber = "00";

    private String client;

    private String destinationName;

    private String lang = "EN";

    private String poolCapacity = "1";

    private String peakLimit = "0";

    private String sncLibrary = null;

    private String sncMode = "0";

    public static final String SNC_MODE_ON = "1";

    private String sncMyName = null;

    private String sncPartnerName = null;

    private String sncQoP = null;

    private String x509Cert = null;

    private String cpicTrace = null;

    private String trace = null;

    private String traceLevel = "0";

    private String tracePath = null;

    /**
     * throw exception when data will be truncated in SAP and not fit to actual atribute size
     */
    private Boolean failWhenTruncating = true;

    /**
     * throw exception when SAP return a warning message after BAPI call
     */
    private Boolean failWhenWarning = true;

    /**
     * test BAPI functions visibility when test connection
     */
    private Boolean testBapiFunctionPermission = true;

    /**
     * newer ConnId framework support native names instead of icfs:UID & icfs:NAME
     */
    private Boolean useNativeNames = false;

    /**
     * definition of any tables in SAP to read his data, for example:
     * * AGR_DEFINE as ACTIVITYGROUP - AGR_DEFINE is table name in SAP, ACTIVITYGROUP is his alias in connector
     * * MANDT:3:IGNORE - MANDT is his first column with length 3 and in connector is ignored
     * * AGR_NAME:30:KEY - AGR_NAME is his second column with length 30 and is his key (icfs:UID and also his icfs:NAME)
     * * PARENT_AGR:30 - PARENT_AGR is his third column with length 30 characters
     * * next columns are ignored
     */
    private String[] tables = {"AGR_DEFINE as ACTIVITYGROUP=MANDT:3:IGNORE,AGR_NAME:30:KEY,PARENT_AGR:30", "USGRP as GROUP=MANDT:3:IGNORE,USERGROUP:12:KEY"};

    /**
     * SAP function module used to read the tables defined above.
     * <ul>
     *     <li>{@code RFC_GET_TABLE_ENTRIES} (default) keeps the legacy behaviour: each table line must
     *         use the positional {@code col:len[:KEY|:IGNORE]} syntax and lengths are mandatory.</li>
     *     <li>{@code RFC_READ_TABLE} (or {@code BBP_RFC_READ_TABLE} / a custom Z-FM with the same
     *         OPTIONS/FIELDS/DATA/ET_DATA interface) enables the self-describing path: column lengths
     *         are read from SAP, keys default to the DDIC primary key (MANDT excluded), an optional
     *         trailing {@code WHERE <clause>} is passed as OPTIONS, and ET_DATA / server-side sort are
     *         used automatically when the target system supports them.</li>
     * </ul>
     * Legacy table lines keep working when switching to RFC_READ_TABLE (lengths are ignored, :KEY becomes
     * a key override, :IGNORE still drops the column). The reverse switch may break, because RFC_READ_TABLE
     * lines do not have to carry lengths.
     */
    public static final String FN_GET_TABLE_ENTRIES = "RFC_GET_TABLE_ENTRIES";
    public static final String FN_READ_TABLE = "RFC_READ_TABLE";
    public static final String FN_BBP_READ_TABLE = "BBP_RFC_READ_TABLE";

    private String tableReadFunction = FN_GET_TABLE_ENTRIES;

    /** matches the optional trailing " WHERE <clause>" in a table definition (RFC_READ_TABLE mode) */
    private static final Pattern TABLE_WHERE_PATTERN = Pattern.compile("(?i)\\s+WHERE\\s+");
    /** matches the mandatory " keys " clause head in a function-module definition */
    private static final Pattern FM_KEYS_PATTERN = Pattern.compile("(?i)\\s+keys\\s+");
    /** matches the optional " trigger <FM>" in a function-module definition */
    private static final Pattern FM_TRIGGER_PATTERN = Pattern.compile("(?i)\\s+trigger\\s+");

    /** matches the mandatory " as <NAME>" clause head in an association definition */
    private static final Pattern ASSOC_AS_PATTERN = Pattern.compile("(?i)\\s+as\\s+");
    /** matches the optional " with <field>[,<field>...]" clause head in an association definition */
    private static final Pattern ASSOC_WITH_PATTERN = Pattern.compile("(?i)\\s+with\\s+");

    /**
     * Defines additional tables, that should be queried for each table result.
     * <br/>
     * The {@code for <rootAlias>} part references the object class (the "tables" alias), not the SAP table
     * name, so a sub-table attaches to exactly one object type even when several share a SAP table. With
     * {@code tables = AGR_DEFINE as ACTIVITYGROUP} the sub-table reads {@code ... for ACTIVITYGROUP ...}.
     * <br/>
     * In RFC_READ_TABLE mode (see {@code tableReadFunction}) the same definitions are reused, but the
     * fixed-width {@code :<size>} of each column is ignored (data is read by field name, not by offset),
     * so you only need the MATCH and filter columns plus the OUTPUT columns; an optional trailing
     * {@code WHERE <clause>} may be appended for extra filtering. The MATCH columns become a server-side
     * join on the root row value and the {@code ("value")} filter constants become WHERE equalities, e.g.
     * {@code AGR_TEXTS for ACTIVITYGROUP format TSV as ShortDescription=AGR_NAME:MATCH,SPRAS("E"):IGNORE,LINE("00000"):IGNORE,TEXT}.
     * <br/>
     * Since a {@code ("value")} filter is just a static condition, you can equivalently write it in the
     * trailing WHERE instead, in which case the filtered columns need not be listed at all - the example
     * above is the same as
     * {@code AGR_TEXTS for ACTIVITYGROUP format TSV as ShortDescription=AGR_NAME:MATCH,TEXT WHERE SPRAS = 'E' AND LINE = '00000'}.
     * <br/>
     * The WHERE may also reference a root field as {@code <rootAlias>.<field>}; it is replaced with that
     * field's value from the current root row before the sub-query runs. This expresses the join directly
     * and, unlike a MATCH column, works across fields with different names in the two tables (SAP often
     * names the same logical content differently, e.g. VALIDFROM vs BEGDA or PERNR vs OBJID), e.g.
     * {@code AGR_TEXTS for ACTIVITYGROUP format TSV as ShortDescription=TEXT WHERE AGR_NAME = ACTIVITYGROUP.AGR_NAME AND SPRAS = 'E' AND LINE = '00000'}
     * or, for a root {@code HRP1000 as ORGUNITS}, {@code HRP1001 for ORGUNITS ... =STEXT WHERE OBJID = ORGUNITS.PERNR}.
     * <br/>
     * Each config item has this pattern:
     * <br/>
     * {@code <tableDefinition>=<columnDefinition>[;<columnDefinition>[...]]}
     * <br/>
     * The {@code tableDefinition} uses this pattern:
     * {@code <tableName> for <rootAlias>[ format <formatType>][ as <virtualColumnName>]}
     * <br/>
     * The {@code columnDefinition} uses this pattern:
     * {@code <columnName>:<size>[("<filterValue>")][:<syncMode>]}
     * <br/>
     * See the connector documentation for the full grammar and examples.
     */
    private String[] subTables = {};

    // The maps below are keyed by ALIAS (the object class), not by SAP table name, so the same SAP table
    // can back several object types (e.g. AGR_DEFINE as ACTIVITYGROUP and AGR_DEFINE as AUDITROLES with
    // different WHERE clauses). The underlying SAP table for an alias is in tableNames.
    /**
     * per object class (alias): its columns and their length (legacy RFC_GET_TABLE_ENTRIES mode)
     */
    private Map<String, Map<String, Integer>> tableMetadatas = new LinkedHashMap<String, Map<String, Integer>>();
    /**
     * per object class (alias): which columns are the key
     */
    private Map<String, List<String>> tableKeys = new LinkedHashMap<String, List<String>>();
    /**
     * per object class (alias): which columns are ignored
     */
    private Map<String, List<String>> tableIgnores = new LinkedHashMap<String, List<String>>();
    /**
     * midPoint objectClass (alias) to SAP table name mapping
     */
    private Map<String, String> tableNames = new LinkedHashMap<String, String>();

    /**
     * optional WHERE clause per object class (alias), passed as RFC_READ_TABLE OPTIONS (RFC_READ_TABLE mode only)
     */
    private Map<String, String> tableWhere = new LinkedHashMap<String, String>();

    /**
     * Extra tables, that should be fetched for each table row. Keyed by the root SAP table name.
     */
    private Map<String, List<SubTableMetadata>> subTablesMetadata = new LinkedHashMap<>();

    /**
     * Declares object classes whose data is read via custom SAP function modules. Each value:
     * <pre>{@code <READ_FM> as <ALIAS> keys <keySpec>[,<keySpec>...] [trigger <TRIGGER_FM>]}</pre>
     * where each {@code <keySpec>} is {@code [<table>.]<field>}. A specifier with a table prefix
     * ({@code <table>.<field>}) is a <em>strict per-table</em> assignment - that field becomes the key
     * for that specific output table. A specifier without a table prefix ({@code <field>}) is an
     * <em>alias-wide candidate</em>: for any output table where a field with that name exists, it
     * becomes the key for that table. Strict assignments win over candidates; candidates are tried in
     * declaration order (first match wins per table).
     *
     * <p>The mandatory READ FM is called without input parameter (find-all) or with the auto-detected
     * single optional key input parameter (find-by-key). The optional TRIGGER FM enables sync: called
     * with the auto-detected DATE (and optional TIME) input parameter to obtain a list of OBJIDs
     * modified since the last sync token. Output-table fields become multi-valued ConnId attributes
     * named {@code <tableName>.<fieldName>}, matching the {@code <table>.<field>} convention used by
     * subtables and BAPI structures elsewhere in this connector. Example:
     * <pre>{@code Z_IDM_READ_P as PERSON keys PERNR,OBJID trigger Z_IDM_TRIGGER_P}</pre>
     */
    private String[] functionModules = {};

    // The maps below are keyed by ALIAS (the object class). Populated by parseFunctionModuleDefinitions().
    /** per alias: name of the mandatory READ function module */
    private Map<String, String> functionModuleReadNames = new LinkedHashMap<>();
    /** per alias: name of the optional TRIGGER function module (alias absent from map = no trigger) */
    private Map<String, String> functionModuleTriggerNames = new LinkedHashMap<>();
    /** per alias and output table: strict key columns ({@code <table>.<field>} entries). */
    private Map<String, Map<String, List<String>>> functionModuleStrictKeys = new LinkedHashMap<>();
    /** per alias: alias-wide candidate key field names ({@code <field>} entries, in declaration order). */
    private Map<String, List<String>> functionModuleKeyCandidates = new LinkedHashMap<>();

    /**
     * Declares native ConnId 1.6 {@code ConnectorObjectReference}-based associations between object
     * classes managed by this connector. Each value:
     * <pre>{@code <sourceClass>.<sourceField> -> <targetClass>.<targetField> as <NAME>
     *                                 [with <field1>, <field2>, ...]}</pre>
     * Source and target classes can be {@code USER}, any {@code <cfg:tables>} alias, or any
     * {@code <cfg:functionModules>} alias. {@code <sourceField>} is the dot-separated path within
     * the source row to the identifier field (e.g. {@code ACTIVITYGROUPS.AGR_NAME} on USER,
     * {@code E_PA0001.PLANS} on an FM-backed source, or just a column name on a table-backed source).
     *
     * <p>An empty list (the default) preserves today's behaviour: roles/profiles/groups are exposed
     * only as the legacy multi-valued XML/key string attributes. Every line in {@code associations}
     * adds one native reference attribute on top of - or instead of, when the {@code <NAME>} collides
     * with a legacy attribute - the existing schema. Per-row metadata fields are opt-in via the
     * {@code with} clause; omitted = reference-only.
     *
     * <p>Example:
     * <pre>{@code USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with FROM_DAT, TO_DAT, AGR_TEXT, ORG_FLAG}</pre>
     */
    private String[] associations = {};

    /** Parsed entries from {@link #associations}, keyed by the forward {@code <NAME>}. */
    private Map<String, AssociationSpec> associationSpecs = new LinkedHashMap<>();

    /**
     * which SAP error codes are considered as non-fatal, for example 025 (Company address cannot be selected), 410 (Maintenance of user user1 locked by user midpoint)
     */
    private String[] nonFatalErrorCodes = {};

    /**
     * Validates the connection settings and parses the shared table / function-module / association
     * definitions. Subclasses override this to call {@code super.validate()} first and then parse their
     * own connector-specific configuration. All {@code parse*} helpers {@code clear()} first, so calling
     * {@code validate()} repeatedly (which midPoint and the tests do) is idempotent.
     */
    @Override
    public void validate() {
        if (isBlank(host)) {
            throw new ConfigurationException("host is empty");
        }
        if (isBlank(x509Cert)) {
            if (isBlank(user)) {
                throw new ConfigurationException("username is empty");
            }
            if (isBlank(getPlainPassword())) {
                throw new ConfigurationException("password is empty");
            }
        }
        if (client == null) {
            throw new ConfigurationException("client is empty");
        }

        if (isReadTableMode()) {
            parseReadTableDefinitions();
        } else {
            parseTableDefinitions();
        }
        parseSubTableDefinitions();
        parseFunctionModuleDefinitions();
        parseAssociationDefinitions();
    }

    void parseTableDefinitions() {
        clearTableMaps();
        // if empty, update length
        if (tables != null && tables.length == 1 && "".equals(tables[0])) {
            tables = new String[0];
        }

        if (tables != null) {
            for (String tableDef : tables) {
                String[] table = tableDef.split("=");
                if (table == null || table.length != 2) {
                    throw new ConfigurationException("please use correct read only table definition, for example: 'AGR_DEFINE as ACTIVITYGROUP=MANDT:3:IGNORE,AGR_NAME:30:KEY,PARENT_AGR:30', got: " + table);
                }
                String tableName = table[0];
                String tableAlias = table[0];
                // table has alias
                if (table[0].contains(" as ")) {
                    String[] tableAs = table[0].split(" as ");
                    tableName = tableAs[0];
                    tableAlias = tableAs[1];
                }

                String[] columnsMetaDatas = table[1].split(",");
                if (columnsMetaDatas == null || columnsMetaDatas.length == 0) {
                    throw new ConfigurationException("please put at least one column definition, for example: 'AGR_DEFINE=MANDT:3' (MANDT:3), got: " + columnsMetaDatas);
                }

                Map<String, Integer> tableMetadata = new LinkedHashMap<String, Integer>();
                List<String> keys = new LinkedList<String>();
                List<String> ignore = new LinkedList<String>();
                for (String columnsMetaData : columnsMetaDatas) {
                    String[] column = columnsMetaData.split(":");
                    if (column == null || column.length < 2) {
                        throw new ConfigurationException("please put correct column definition columnName:length, for example: 'AGR_DEFINE=MANDT:3' (MANDT:3), got: " + column);
                    }
                    String columnName = column[0];
                    Integer columnLength = 0;
                    try {
                        columnLength = Integer.valueOf(column[1]);
                    } catch (NumberFormatException ex) {
                        throw new ConfigurationException("please put correct column length, for example: 'AGR_DEFINE=MANDT:3' (3), got: " + column[1]);
                    }

                    tableMetadata.put(columnName, columnLength);
                    // actual column is a key?
                    if (column.length == 3) {
                        String key = column[2];
                        if ("KEY".equalsIgnoreCase(key)) {
                            keys.add(columnName);
                        } else if ("IGNORE".equalsIgnoreCase(key)) {
                            ignore.add(columnName);
                        }
                    }
                }

                if (keys.size() == 0) {
                    throw new ConfigurationException("please select at least one column as a KEY for example: 'AGR_NAME:30:KEY'");
                }

                registerObjectType(tableAlias, tableName);
                tableMetadatas.put(tableAlias, tableMetadata);
                tableKeys.put(tableAlias, keys);
                tableIgnores.put(tableAlias, ignore);
            }
        }
    }

    /** Registers an alias -&gt; SAP table mapping, rejecting a duplicate alias (it would shadow an object class). */
    private void registerObjectType(String alias, String tableName) {
        ensureAliasFree(alias, "the 'tables' configuration");
        tableNames.put(alias, tableName);
    }

    /** Same uniqueness guarantee as registerObjectType but for function-module-backed aliases. */
    private void registerFunctionModuleObjectType(String alias, String readFmName) {
        ensureAliasFree(alias, "the 'functionModules' configuration");
        functionModuleReadNames.put(alias, readFmName);
    }

    /** Aliases must be unique across both 'tables' and 'functionModules' (each becomes one object class). */
    private void ensureAliasFree(String alias, String contextDescription) {
        if (tableNames.containsKey(alias) || functionModuleReadNames.containsKey(alias)) {
            throw new ConfigurationException("duplicate object type alias '" + alias
                    + "' in " + contextDescription + "; each alias (object class) must be unique across "
                    + "the 'tables' and 'functionModules' configurations");
        }
    }

    /** Resets the per-object-class table maps so parsing (hence validate()) can be repeated idempotently. */
    private void clearTableMaps() {
        tableNames.clear();
        tableMetadatas.clear();
        tableKeys.clear();
        tableIgnores.clear();
        tableWhere.clear();
        functionModuleReadNames.clear();
        functionModuleTriggerNames.clear();
        functionModuleStrictKeys.clear();
        functionModuleKeyCandidates.clear();
    }

    void parseSubTableDefinitions() {
        subTablesMetadata.clear();
        if (subTables == null) {
            subTables = new String[0];
        }

        // runs after parseTableDefinitions()/parseReadTableDefinitions() in validate(), so tableNames
        // (alias -> SAP table) is populated and the root alias can be checked
        for (String def : subTables) {
            SubTableMetadata metadata = SubTableMetadata.parseConfig(def, isReadTableMode());

            if (!tableNames.containsKey(metadata.getRootAlias())) {
                throw new ConfigurationException("sub-table '" + def + "' refers to root object class '"
                        + metadata.getRootAlias() + "' (after 'for'), which is not defined in 'tables'; "
                        + "use one of " + tableNames.keySet());
            }
            subTablesMetadata.computeIfAbsent(metadata.getRootAlias(), a -> new ArrayList<>()).add(metadata);
        }
    }

    public boolean isReadTableMode() {
        return tableReadFunction != null && !FN_GET_TABLE_ENTRIES.equalsIgnoreCase(tableReadFunction.trim());
    }

    /**
     * Lenient parser used in RFC_READ_TABLE mode. Grammar per line:
     * <pre>TABLE [as ALIAS] [= col[:len][:KEY|:IGNORE], ...] [WHERE &lt;clause&gt;]</pre>
     * Column lengths are ignored (read from SAP), {@code :KEY} overrides the DDIC key, {@code :IGNORE}
     * drops a column. Legacy RFC_GET_TABLE_ENTRIES table lines are accepted unchanged.
     */
    void parseReadTableDefinitions() {
        clearTableMaps();
        if (tables != null && tables.length == 1 && "".equals(tables[0])) {
            tables = new String[0];
        }
        if (tables == null) {
            return;
        }
        for (String tableDef : tables) {
            String def = tableDef.trim();

            // 1) split off optional trailing WHERE first, so '=' inside the clause is safe
            String where = null;
            Matcher m = TABLE_WHERE_PATTERN.matcher(def);
            if (m.find()) {
                where = def.substring(m.end()).trim();
                def = def.substring(0, m.start()).trim();
            }

            // 2) split off optional "= columns"
            String left = def;
            String columnsPart = null;
            int eq = def.indexOf('=');
            if (eq >= 0) {
                left = def.substring(0, eq).trim();
                columnsPart = def.substring(eq + 1).trim();
            }

            // 3) table name and optional alias
            String tableName = left;
            String tableAlias = left;
            int asIdx = indexOfIgnoreCase(left, " as ");
            if (asIdx >= 0) {
                tableName = left.substring(0, asIdx).trim();
                tableAlias = left.substring(asIdx + 4).trim();
            }
            if (tableName.isEmpty()) {
                throw new ConfigurationException("empty table name in tables definition: " + tableDef);
            }
            if (tableAlias.isEmpty()) {
                tableAlias = tableName;
            }

            // 4) optional columns: lengths ignored, KEY/IGNORE honored
            List<String> keys = new LinkedList<String>();
            List<String> ignore = new LinkedList<String>();
            if (columnsPart != null && !columnsPart.isEmpty()) {
                for (String columnDef : columnsPart.split(",")) {
                    String[] parts = columnDef.trim().split(":");
                    if (parts.length == 0 || parts[0].trim().isEmpty()) {
                        continue;
                    }
                    String columnName = parts[0].trim();
                    for (int i = 1; i < parts.length; i++) {
                        String flag = parts[i].trim();
                        if ("KEY".equalsIgnoreCase(flag)) {
                            keys.add(columnName);
                        } else if ("IGNORE".equalsIgnoreCase(flag)) {
                            ignore.add(columnName);
                        }
                        // a numeric length is intentionally ignored in RFC_READ_TABLE mode
                    }
                }
            }

            registerObjectType(tableAlias, tableName);
            tableKeys.put(tableAlias, keys);
            tableIgnores.put(tableAlias, ignore);
            if (where != null && !where.isEmpty()) {
                tableWhere.put(tableAlias, where);
            }
            // tableMetadatas is intentionally left empty in this mode; columns/lengths are read from SAP
        }
    }

    private static int indexOfIgnoreCase(String haystack, String needle) {
        return haystack.toLowerCase().indexOf(needle.toLowerCase());
    }

    /**
     * Parses {@link #functionModules}. Each entry has the form
     * <pre>{@code <READ_FM> as <ALIAS> keys <keySpec>[,<keySpec>...] [trigger <TRIGGER_FM>]}</pre>
     * where each {@code <keySpec>} is {@code [<table>.]<field>}. Strict per-table assignments
     * ({@code <table>.<field>}) populate {@link #functionModuleStrictKeys}; alias-wide candidates
     * ({@code <field>} without a table prefix) populate {@link #functionModuleKeyCandidates} in
     * declaration order. The alias is registered against the shared per-alias guard so it cannot
     * clash with any {@code tables} alias.
     */
    void parseFunctionModuleDefinitions() {
        // Per-alias FM maps cleared here (not via clearTableMaps, which the table parsers own).
        // Idempotent: a standalone re-call must rebuild without flagging the existing aliases as duplicates.
        functionModuleReadNames.clear();
        functionModuleTriggerNames.clear();
        functionModuleStrictKeys.clear();
        functionModuleKeyCandidates.clear();
        if (functionModules != null && functionModules.length == 1 && "".equals(functionModules[0])) {
            functionModules = new String[0];
        }
        if (functionModules == null || functionModules.length == 0) {
            return;
        }

        for (String raw : functionModules) {
            String def = raw == null ? "" : raw.trim();
            if (def.isEmpty()) {
                continue;
            }

            // 1) Locate the mandatory " keys " clause head - everything after is keys (optionally
            //    followed by " trigger <FM>").
            Matcher km = FM_KEYS_PATTERN.matcher(def);
            if (!km.find()) {
                throw new ConfigurationException("missing mandatory 'keys <field>[,...]' clause in '" + raw
                        + "'; expected '<READ_FM> as <ALIAS> keys [<table>.]<field>[,[<table>.]<field>...]"
                        + " [trigger <TRIGGER_FM>]'");
            }
            String header = def.substring(0, km.start()).trim();
            String tail = def.substring(km.end()).trim();

            // 2) From the tail, split off the optional " trigger <TRIGGER_FM>" (must come after the keys list).
            String keysPart = tail;
            String triggerFm = null;
            Matcher tm = FM_TRIGGER_PATTERN.matcher(tail);
            if (tm.find()) {
                keysPart = tail.substring(0, tm.start()).trim();
                triggerFm = tail.substring(tm.end()).trim();
                if (triggerFm.isEmpty()) {
                    throw new ConfigurationException("missing TRIGGER function module name after 'trigger' in '"
                            + raw + "'");
                }
                if (triggerFm.contains(" ")) {
                    throw new ConfigurationException("trailing tokens after the TRIGGER function module name in '"
                            + raw + "'; expected a single function module identifier");
                }
            }
            if (keysPart.isEmpty()) {
                throw new ConfigurationException("empty 'keys' clause in '" + raw + "'; "
                        + "expected at least one [<table>.]<field>");
            }

            // 3) From the header, split into <READ_FM> and <ALIAS> on " as "
            int asIdx = indexOfIgnoreCase(header, " as ");
            if (asIdx < 0) {
                throw new ConfigurationException("missing 'as <ALIAS>' in functionModules entry '" + raw
                        + "'; expected '<READ_FM> as <ALIAS> keys [<table>.]<field>[,[<table>.]<field>...]"
                        + " [trigger <TRIGGER_FM>]'");
            }
            String readFm = header.substring(0, asIdx).trim();
            String alias = header.substring(asIdx + 4).trim();
            if (readFm.isEmpty()) {
                throw new ConfigurationException("missing READ function module name in '" + raw + "'");
            }
            if (alias.isEmpty()) {
                throw new ConfigurationException("missing alias after 'as' in '" + raw + "'");
            }
            if (readFm.contains(" ") || alias.contains(" ")) {
                throw new ConfigurationException("unexpected whitespace inside READ FM name or alias in '" + raw
                        + "'; expected single identifiers");
            }

            // 4) Register alias (also guards against collision with 'tables' aliases)
            registerFunctionModuleObjectType(alias, readFm);
            if (triggerFm != null) {
                functionModuleTriggerNames.put(alias, triggerFm);
            }

            // 5) Parse the keys clause: comma-separated [<table>.]<field> entries.
            Map<String, List<String>> strictByTable = new LinkedHashMap<>();
            List<String> candidates = new LinkedList<>();
            for (String item : keysPart.split(",")) {
                String spec = item.trim();
                if (spec.isEmpty()) {
                    throw new ConfigurationException("empty key spec in '" + raw
                            + "'; expected [<table>.]<field>");
                }
                int dot = spec.indexOf('.');
                if (dot < 0) {
                    // alias-wide candidate: just a field name
                    if (spec.contains(" ")) {
                        throw new ConfigurationException("unexpected whitespace in key spec '" + spec
                                + "' in '" + raw + "'");
                    }
                    candidates.add(spec);
                } else {
                    String tableName = spec.substring(0, dot).trim();
                    String fieldName = spec.substring(dot + 1).trim();
                    if (tableName.isEmpty() || fieldName.isEmpty()) {
                        throw new ConfigurationException("empty table or field name in key spec '" + spec
                                + "' in '" + raw + "'");
                    }
                    if (fieldName.contains(".") || fieldName.contains(" ")
                            || tableName.contains(" ")) {
                        throw new ConfigurationException("malformed key spec '" + spec + "' in '" + raw
                                + "'; expected [<table>.]<field>");
                    }
                    strictByTable.computeIfAbsent(tableName, k -> new LinkedList<>()).add(fieldName);
                }
            }
            if (strictByTable.isEmpty() && candidates.isEmpty()) {
                // unreachable if keysPart was non-empty; defensive
                throw new ConfigurationException("no usable key specifiers parsed in '" + raw + "'");
            }
            functionModuleStrictKeys.put(alias, strictByTable);
            functionModuleKeyCandidates.put(alias, candidates);
        }
    }

    /**
     * Parses {@link #associations}. Each entry has the form
     * <pre>{@code <sourceClass>.<sourceField> -> <targetClass>.<targetField> as <NAME>
     *                                 [with <field1>, <field2>, ...]}</pre>
     * Source and target classes are not resolved against the configured {@code tables} /
     * {@code functionModules} aliases here - that needs the full schema, so it happens at
     * schema-build time. The parser checks only syntactic well-formedness and uniqueness of every
     * {@code <NAME>} across all association lines.
     */
    void parseAssociationDefinitions() {
        // Idempotent: a standalone re-call must rebuild without flagging the existing entries as duplicates.
        associationSpecs.clear();
        if (associations != null && associations.length == 1 && "".equals(associations[0])) {
            associations = new String[0];
        }
        if (associations == null || associations.length == 0) {
            return;
        }

        Set<String> usedNames = new LinkedHashSet<>();

        for (String raw : associations) {
            String def = raw == null ? "" : raw.trim();
            if (def.isEmpty()) {
                continue;
            }

            // 1) Locate the mandatory '->' separator.
            int arrowIdx = def.indexOf("->");
            if (arrowIdx < 0) {
                throw new ConfigurationException("missing '->' in association entry '" + raw
                        + "'; expected '<sourceClass>.<sourceField> -> <targetClass>.<targetField> as <NAME>"
                        + " [with <field>[,<field>...]]'");
            }
            String sourceSpec = def.substring(0, arrowIdx).trim();
            String tail = def.substring(arrowIdx + 2).trim();
            if (sourceSpec.isEmpty()) {
                throw new ConfigurationException("empty source spec in '" + raw + "'");
            }
            if (tail.isEmpty()) {
                throw new ConfigurationException("empty target spec after '->' in '" + raw + "'");
            }

            // 2) Locate the mandatory ' as ' clause head on the right of '->'.
            Matcher asMatcher = ASSOC_AS_PATTERN.matcher(tail);
            if (!asMatcher.find()) {
                throw new ConfigurationException("missing 'as <NAME>' in association entry '" + raw + "'");
            }
            String targetSpec = tail.substring(0, asMatcher.start()).trim();
            String afterAs = tail.substring(asMatcher.end()).trim();
            if (targetSpec.isEmpty()) {
                throw new ConfigurationException("empty target spec before 'as' in '" + raw + "'");
            }
            if (afterAs.isEmpty()) {
                throw new ConfigurationException("missing <NAME> after 'as' in '" + raw + "'");
            }

            // 3) Within 'after as': <NAME> [with <fields>]
            Matcher withMatcher = ASSOC_WITH_PATTERN.matcher(afterAs);
            int withStart = withMatcher.find() ? withMatcher.start() : -1;
            int withEnd = withStart >= 0 ? withMatcher.end() : -1;

            String namePart;
            String withPart = null;
            if (withStart >= 0) {
                namePart = afterAs.substring(0, withStart).trim();
                withPart = afterAs.substring(withEnd).trim();
            } else {
                namePart = afterAs;
            }

            // 4) Validate the <NAME>.
            if (namePart.isEmpty()) {
                throw new ConfigurationException("missing <NAME> after 'as' in '" + raw + "'");
            }
            if (namePart.contains(" ")) {
                throw new ConfigurationException("whitespace in <NAME> '" + namePart + "' in '" + raw
                        + "'; expected a single identifier");
            }

            // 5) Parse the source spec: first '.' splits class from the dotted field path.
            int sourceDot = sourceSpec.indexOf('.');
            if (sourceDot < 0) {
                throw new ConfigurationException("missing '.' between source class and source field in '"
                        + sourceSpec + "' (entry '" + raw + "')");
            }
            String sourceClass = sourceSpec.substring(0, sourceDot).trim();
            String sourceField = sourceSpec.substring(sourceDot + 1).trim();
            if (sourceClass.isEmpty() || sourceField.isEmpty()) {
                throw new ConfigurationException("empty source class or field in '" + sourceSpec
                        + "' (entry '" + raw + "')");
            }
            if (sourceClass.contains(" ") || sourceField.contains(" ")) {
                throw new ConfigurationException("whitespace in source class or field in '" + sourceSpec
                        + "' (entry '" + raw + "')");
            }

            // 6) Parse the target spec: same rule (first '.').
            int targetDot = targetSpec.indexOf('.');
            if (targetDot < 0) {
                throw new ConfigurationException("missing '.' between target class and target field in '"
                        + targetSpec + "' (entry '" + raw + "')");
            }
            String targetClass = targetSpec.substring(0, targetDot).trim();
            String targetField = targetSpec.substring(targetDot + 1).trim();
            if (targetClass.isEmpty() || targetField.isEmpty()) {
                throw new ConfigurationException("empty target class or field in '" + targetSpec
                        + "' (entry '" + raw + "')");
            }
            if (targetClass.contains(" ") || targetField.contains(" ")) {
                throw new ConfigurationException("whitespace in target class or field in '" + targetSpec
                        + "' (entry '" + raw + "')");
            }

            // 7) Validate and split the with-fields list.
            List<String> withFields = new ArrayList<>();
            if (withPart != null) {
                if (withPart.isEmpty()) {
                    throw new ConfigurationException("empty 'with' clause in '" + raw
                            + "'; expected at least one field name");
                }
                for (String f : withPart.split(",")) {
                    String fieldName = f.trim();
                    if (fieldName.isEmpty()) {
                        throw new ConfigurationException("empty 'with' field in '" + raw + "'");
                    }
                    if (fieldName.contains(" ")) {
                        throw new ConfigurationException("whitespace in 'with' field '" + fieldName
                                + "' in '" + raw + "'");
                    }
                    withFields.add(fieldName);
                }
            }

            // 8) Uniqueness check across all association names in this configuration.
            if (!usedNames.add(namePart)) {
                throw new ConfigurationException("duplicate association name '" + namePart + "' in '"
                        + raw + "'");
            }

            associationSpecs.put(namePart, new AssociationSpec(namePart, sourceClass, sourceField,
                    targetClass, targetField, withFields));
        }
    }

    /**
     * The ConnId object-class name the connector uses for accounts. The base returns the framework default
     * {@code __ACCOUNT__} (which never matches a table/FM alias), so the shared association/schema code can
     * call this uniformly. {@link SapConfiguration} overrides it to honour {@code useNativeClassNames}.
     */
    public String getAccountClassName() {
        return ObjectClass.ACCOUNT_NAME;
    }

    @ConfigurationProperty(order = 10, displayMessageKey = "sap.config.loadBalancing",
            helpMessageKey = "sap.config.loadBalancing.help")
    public Boolean getLoadBalancing() {
        return loadBalancing;
    }

    public void setLoadBalancing(Boolean loadBalancing) {
        this.loadBalancing = loadBalancing;
    }

    @ConfigurationProperty(order = 11, displayMessageKey = "sap.config.host",
            helpMessageKey = "sap.config.host.help")
    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    @ConfigurationProperty(order = 12, displayMessageKey = "sap.config.port",
            helpMessageKey = "sap.config.port.help")
    public String getPort() {
        return port;
    }

    public void setPort(String port) {
        this.port = port;
    }

    @ConfigurationProperty(order = 20, displayMessageKey = "sap.config.user",
            helpMessageKey = "sap.config.user.help")
    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    @ConfigurationProperty(order = 21, displayMessageKey = "sap.config.password",
            helpMessageKey = "sap.config.password.help")
    public GuardedString getPassword() {
        return password;
    }

    public void setPassword(GuardedString password) {
        this.password = password;
    }

    void setPlainPassword(String plainPassword) {
        this.password = new GuardedString(plainPassword.toCharArray());
    }

    @ConfigurationProperty(order = 13, displayMessageKey = "sap.config.logonGroup",
            helpMessageKey = "sap.config.logonGroup.help")
    public String getLogonGroup() {
        return logonGroup;
    }

    public void setLogonGroup(String logonGroup) {
        this.logonGroup = logonGroup;
    }

    @ConfigurationProperty(order = 14, displayMessageKey = "sap.config.systemId",
            helpMessageKey = "sap.config.systemId.help")
    public String getSystemId() {
        return systemId;
    }

    public void setSystemId(String systemId) {
        this.systemId = systemId;
    }

    @ConfigurationProperty(order = 15, displayMessageKey = "sap.config.systemNumber",
            helpMessageKey = "sap.config.systemNumber.help")
    public String getSystemNumber() {
        return systemNumber;
    }

    public void setSystemNumber(String systemNumber) {
        this.systemNumber = systemNumber;
    }

    @ConfigurationProperty(order = 16, displayMessageKey = "sap.config.client",
            helpMessageKey = "sap.config.client.help")
    public String getClient() {
        return client;
    }

    public void setClient(String client) {
        this.client = client;
    }

    @ConfigurationProperty(order = 18, displayMessageKey = "sap.config.destinationName",
            helpMessageKey = "sap.config.destinationName.help")
    public String getDestinationName() {
        return destinationName;
    }

    public String getFinalDestinationName() {
        if (isNotEmpty(destinationName))
            return destinationName;

        return getSystemId() + getSystemNumber() + getClient() + getUser();
    }

    public void setDestinationName(String destinationName) {
        this.destinationName = destinationName;
    }

    @ConfigurationProperty(order = 17, displayMessageKey = "sap.config.lang",
            helpMessageKey = "sap.config.lang.help")
    public String getLang() {
        return lang;
    }

    public void setLang(String lang) {
        this.lang = lang;
    }

    @ConfigurationProperty(order = 60, displayMessageKey = "sap.config.failWhenTruncating",
            helpMessageKey = "sap.config.failWhenTruncating.help")
    public Boolean getFailWhenTruncating() {
        return failWhenTruncating;
    }

    public void setFailWhenTruncating(Boolean failWhenTruncating) {
        this.failWhenTruncating = failWhenTruncating;
    }

    @ConfigurationProperty(order = 61, displayMessageKey = "sap.config.failWhenWarning",
            helpMessageKey = "sap.config.failWhenWarning.help")
    public Boolean getFailWhenWarning() {
        return failWhenWarning;
    }

    public void setFailWhenWarning(Boolean failWhenWarning) {
        this.failWhenWarning = failWhenWarning;
    }

    @ConfigurationProperty(order = 63, displayMessageKey = "sap.config.testBapiFunctionPermission",
            helpMessageKey = "sap.config.testBapiFunctionPermission.help")
    public Boolean getTestBapiFunctionPermission() {
        return testBapiFunctionPermission;
    }

    public void setTestBapiFunctionPermission(Boolean testBapiFunctionPermission) {
        this.testBapiFunctionPermission = testBapiFunctionPermission;
    }

    @ConfigurationProperty(order = 200, displayMessageKey = "sap.config.tables",
            helpMessageKey = "sap.config.tables.help")
    public String[] getTables() {
        return tables;
    }

    public void setTables(String[] tables) {
        this.tables = tables;
    }

    @ConfigurationProperty(order = 64, displayMessageKey = "sap.config.useNativeNames",
            helpMessageKey = "sap.config.useNativeNames.help")
    public Boolean getUseNativeNames() {
        return useNativeNames;
    }

    public void setUseNativeNames(Boolean useNativeNames) {
        this.useNativeNames = useNativeNames;
    }

    @ConfigurationProperty(order = 40, displayMessageKey = "sap.config.poolCapacity",
            helpMessageKey = "sap.config.poolCapacity.help")
    public String getPoolCapacity() {
        return poolCapacity;
    }

    public void setPoolCapacity(String poolCapacity) {
        this.poolCapacity = poolCapacity;
    }

    @ConfigurationProperty(order = 41, displayMessageKey = "sap.config.peakLimit",
            helpMessageKey = "sap.config.peakLimit.help")
    public String getPeakLimit() {
        return peakLimit;
    }

    public void setPeakLimit(String peakLimit) {
        this.peakLimit = peakLimit;
    }

    @ConfigurationProperty(order = 31, displayMessageKey = "sap.config.sncLibrary",
            helpMessageKey = "sap.config.sncLibrary.help")
    public String getSncLibrary() {
        return sncLibrary;
    }

    public void setSncLibrary(String sncLibrary) {
        this.sncLibrary = sncLibrary;
    }

    @ConfigurationProperty(order = 30, displayMessageKey = "sap.config.sncMode",
            helpMessageKey = "sap.config.sncMode.help")
    public String getSncMode() {
        return sncMode;
    }

    public void setSncMode(String sncMode) {
        this.sncMode = sncMode;
    }

    @ConfigurationProperty(order = 32, displayMessageKey = "sap.config.sncMyName",
            helpMessageKey = "sap.config.sncMyName.help")
    public String getSncMyName() {
        return sncMyName;
    }

    public void setSncMyName(String sncMyName) {
        this.sncMyName = sncMyName;
    }

    @ConfigurationProperty(order = 33, displayMessageKey = "sap.config.sncPartnerName",
            helpMessageKey = "sap.config.sncPartnerName.help")
    public String getSncPartnerName() {
        return sncPartnerName;
    }

    public void setSncPartnerName(String sncPartnerName) {
        this.sncPartnerName = sncPartnerName;
    }

    @ConfigurationProperty(order = 34, displayMessageKey = "sap.config.sncQoP",
            helpMessageKey = "sap.config.sncQoP.help")
    public String getSncQoP() {
        return sncQoP;
    }

    public void setSncQoP(String sncQoP) {
        this.sncQoP = sncQoP;
    }

    @ConfigurationProperty(order = 22, displayMessageKey = "sap.config.x509Cert",
            helpMessageKey = "sap.config.x509Cert.help")
    public String getX509Cert() {
        return x509Cert;
    }

    public void setX509Cert(String x509Cert) {
        this.x509Cert = x509Cert;
    }

    @ConfigurationProperty(order = 53, displayMessageKey = "sap.config.cpicTrace",
            helpMessageKey = "sap.config.cpicTrace.help")
    public String getCpicTrace() {
        return cpicTrace;
    }

    public void setCpicTrace(String cpicTrace) {
        this.cpicTrace = cpicTrace;
    }

    @ConfigurationProperty(order = 50, displayMessageKey = "sap.config.trace",
            helpMessageKey = "sap.config.trace.help")
    public String getTrace() {
        return trace;
    }

    public void setTrace(String trace) {
        this.trace = trace;
    }

    @ConfigurationProperty(order = 51, displayMessageKey = "sap.config.traceLevel",
            helpMessageKey = "sap.config.traceLevel.help")
    public String getTraceLevel() {
        return traceLevel;
    }

    public void setTraceLevel(String traceLevel) {
        this.traceLevel = traceLevel;
    }

    @ConfigurationProperty(order = 52, displayMessageKey = "sap.config.tracePath",
            helpMessageKey = "sap.config.tracePath.help")
    public String getTracePath() {
        return tracePath;
    }

    public void setTracePath(String tracePath) {
        this.tracePath = tracePath;
    }

    @ConfigurationProperty(order = 62, displayMessageKey = "sap.config.nonFatalErrorCodes",
            helpMessageKey = "sap.config.nonFatalErrorCodes.help")
    public String[] getNonFatalErrorCodes() {
        return nonFatalErrorCodes;
    }

    public void setNonFatalErrorCodes(String[] nonFatalErrorCodes) {
        this.nonFatalErrorCodes = nonFatalErrorCodes;
    }

    @ConfigurationProperty(order = 202, displayMessageKey = "sap.config.subTables",
            helpMessageKey = "sap.config.subTables.help")
    public String[] getSubTables() {
        return subTables;
    }

    public void setSubTables(String[] subTables) {
        this.subTables = subTables;
    }

    @ConfigurationProperty(order = 201, displayMessageKey = "sap.config.tableReadFunction",
            helpMessageKey = "sap.config.tableReadFunction.help")
    public String getTableReadFunction() {
        return tableReadFunction;
    }

    public void setTableReadFunction(String tableReadFunction) {
        this.tableReadFunction = tableReadFunction;
    }

    @ConfigurationProperty(order = 203, displayMessageKey = "sap.config.functionModules",
            helpMessageKey = "sap.config.functionModules.help")
    public String[] getFunctionModules() {
        return functionModules;
    }

    public void setFunctionModules(String[] functionModules) {
        this.functionModules = functionModules;
    }

    /** Parsed: alias -&gt; mandatory READ function module name. Populated by validate(). */
    public Map<String, String> getFunctionModuleReadNames() {
        return functionModuleReadNames;
    }

    /** Parsed: alias -&gt; optional TRIGGER function module name (absent = no trigger configured). */
    public Map<String, String> getFunctionModuleTriggerNames() {
        return functionModuleTriggerNames;
    }

    /**
     * Parsed: alias -&gt; (output table name -&gt; strict {@code <table>.<field>} key field assignments).
     * These take precedence over {@link #getFunctionModuleKeyCandidates()}.
     */
    public Map<String, Map<String, List<String>>> getFunctionModuleStrictKeys() {
        return functionModuleStrictKeys;
    }

    /**
     * Parsed: alias -&gt; alias-wide candidate key field names (the bare {@code <field>} entries from the
     * {@code keys} clause, in declaration order). For an output table without a strict assignment,
     * the connector picks the first candidate whose name appears in that table's fields.
     */
    public Map<String, List<String>> getFunctionModuleKeyCandidates() {
        return functionModuleKeyCandidates;
    }

    @ConfigurationProperty(order = 204, displayMessageKey = "sap.config.associations",
            helpMessageKey = "sap.config.associations.help")
    public String[] getAssociations() {
        return associations;
    }

    public void setAssociations(String[] associations) {
        this.associations = associations;
    }

    /** Parsed: forward {@code <NAME>} -&gt; {@link AssociationSpec}. Populated by validate(). */
    public Map<String, AssociationSpec> getAssociationSpecs() {
        return associationSpecs;
    }

    private String getPlainPassword() {
        final StringBuilder sb = new StringBuilder();
        if (password != null) {
            password.access(new GuardedString.Accessor() {
                @Override
                public void access(char[] chars) {
                    sb.append(new String(chars));
                }
            });
        } else {
            return null;
        }
        return sb.toString();
    }

    public Properties getDestinationProperties() {
        //adapt parameters in order to configure a valid destination
        Properties connectProperties = new Properties();

        if (loadBalancing) {
            connectProperties.setProperty(DestinationDataProvider.JCO_MSHOST, host);
            connectProperties.setProperty(DestinationDataProvider.JCO_GROUP, logonGroup);
        } else {
            connectProperties.setProperty(DestinationDataProvider.JCO_ASHOST, host);
        }

        connectProperties.setProperty(DestinationDataProvider.JCO_SYSNR, systemNumber);
        connectProperties.setProperty(DestinationDataProvider.JCO_R3NAME, systemId);
        connectProperties.setProperty(DestinationDataProvider.JCO_CLIENT, client);
        connectProperties.setProperty(DestinationDataProvider.JCO_LANG, lang);
        connectProperties.setProperty(DestinationDataProvider.JCO_POOL_CAPACITY, poolCapacity);
        connectProperties.setProperty(DestinationDataProvider.JCO_PEAK_LIMIT, peakLimit);
        connectProperties.setProperty(DestinationDataProvider.JCO_SNC_MODE, sncMode);

        if (isNotEmpty(user)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_USER, user);
        }
        if (isNotEmpty(getPlainPassword())) {
            connectProperties.setProperty(DestinationDataProvider.JCO_PASSWD, getPlainPassword());
        }
        if (isNotEmpty(sncLibrary)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_SNC_LIBRARY, sncLibrary);
        }
        if (isNotEmpty(sncMyName)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_SNC_MYNAME, sncMyName);
        }
        if (isNotEmpty(sncPartnerName)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_SNC_PARTNERNAME, sncPartnerName);
        }
        if (isNotEmpty(sncQoP)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_SNC_QOP, sncQoP);
        }
        if (isNotEmpty(x509Cert)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_X509CERT, x509Cert);
        }
        if (isNotEmpty(cpicTrace)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_CPIC_TRACE, cpicTrace);
        }
        if (isNotEmpty(trace)) {
            connectProperties.setProperty(DestinationDataProvider.JCO_TRACE, trace);
        }
        if (tracePath != null) {
            JCo.setProperty("jco.trace_path", tracePath);
        }
        if (traceLevel != null) {
            JCo.setProperty("jco.trace_level", traceLevel);
        }

        return connectProperties;
    }

    public Map<String, Map<String, Integer>> getTableMetadatas() {
        return tableMetadatas;
    }

    public Map<String, List<String>> getTableKeys() {
        return tableKeys;
    }

    public Map<String, List<String>> getTableIgnores() {
        return tableIgnores;
    }

    public Map<String, String> getTableNames() {
        return tableNames;
    }

    public Map<String, String> getTableWhere() {
        return tableWhere;
    }

    public Map<String, List<SubTableMetadata>> getSubTablesMetadata() {
        return subTablesMetadata;
    }

    /** The connection + shared-read fields, for {@link #toString()} and subclass debug output. */
    protected String baseFieldsToString() {
        return "loadBalancing='" + loadBalancing + '\'' +
                ", host='" + host + '\'' +
                ", port='" + port + '\'' +
                ", user='" + user + '\'' +
                ", logonGroup='" + logonGroup + '\'' +
                ", systemId='" + systemId + '\'' +
                ", systemNumber='" + systemNumber + '\'' +
                ", client='" + client + '\'' +
                ", destinationName='" + destinationName + '\'' +
                ", lang='" + lang + '\'' +
                ", poolCapacity='" + poolCapacity + '\'' +
                ", peakLimit='" + peakLimit + '\'' +
                ", sncLibrary='" + sncLibrary + '\'' +
                ", sncMode='" + sncMode + '\'' +
                ", sncMyName='" + sncMyName + '\'' +
                ", sncPartnerName='" + sncPartnerName + '\'' +
                ", sncQoP='" + sncQoP + '\'' +
                ", x509Cert='" + x509Cert + '\'' +
                ", cpicTrace='" + cpicTrace + '\'' +
                ", trace='" + trace + '\'' +
                ", failWhenTruncating=" + failWhenTruncating +
                ", failWhenWarning=" + failWhenWarning +
                ", testBapiFunctionPermission=" + testBapiFunctionPermission +
                ", useNativeNames=" + useNativeNames +
                ", tables=" + Arrays.toString(tables) +
                ", tableMetadatas=" + tableMetadatas +
                ", tableKeys=" + tableKeys +
                ", tableIgnores=" + tableIgnores +
                ", tableNames=" + tableNames +
                ", tableReadFunction='" + tableReadFunction + '\'' +
                ", tableWhere=" + tableWhere +
                ", functionModules=" + Arrays.toString(functionModules) +
                ", functionModuleReadNames=" + functionModuleReadNames +
                ", functionModuleTriggerNames=" + functionModuleTriggerNames +
                ", functionModuleStrictKeys=" + functionModuleStrictKeys +
                ", functionModuleKeyCandidates=" + functionModuleKeyCandidates +
                ", associations=" + Arrays.toString(associations) +
                ", associationSpecs=" + associationSpecs +
                ", nonFatalErrorCodes=" + Arrays.toString(nonFatalErrorCodes) +
                ", subTables=" + Arrays.toString(subTables) +
                ", subTablesMetadata=" + subTablesMetadata;
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "{" + baseFieldsToString() + '}';
    }
}
