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

import com.sap.conn.jco.*;
import org.identityconnectors.common.StringUtil;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.FrameworkUtil;
import org.identityconnectors.framework.common.exceptions.*;
import org.identityconnectors.framework.common.objects.*;
import org.identityconnectors.framework.common.objects.filter.FilterTranslator;
import org.identityconnectors.framework.spi.Configuration;
import org.identityconnectors.framework.spi.ConnectorClass;
import org.identityconnectors.framework.spi.PoolableConnector;
import org.identityconnectors.framework.spi.operations.*;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;

@ConnectorClass(displayNameKey = "sap.connector.display", configurationClass = SapConfiguration.class)
public class SapConnector implements PoolableConnector, TestOp, SchemaOp, SearchOp<SapFilter>, CreateOp, DeleteOp, UpdateOp,
        SyncOp, ScriptOnConnectorOp {

    private static final Log LOG = Log.getLog(SapConnector.class);

    private static final String SEPARATOR = "."; // between structure and his attributes, for example ADDRESS.FIRSTNAME
    // used BAPI functions in connector
    private static final String[] BAPI_FUNCTION_LIST = {"BAPI_USER_GETLIST", "BAPI_USER_GET_DETAIL", "BAPI_USER_CREATE1",
            "BAPI_TRANSACTION_COMMIT", "BAPI_TRANSACTION_ROLLBACK", "BAPI_USER_DELETE",
            "BAPI_USER_CHANGE", "BAPI_USER_LOCK", "BAPI_USER_UNLOCK", "BAPI_USER_ACTGROUPS_ASSIGN",
            "SUSR_USER_CHANGE_PASSWORD_RFC", "SUSR_GENERATE_PASSWORD",
            "BAPI_USER_PROFILES_ASSIGN", "BAPI_HELPVALUES_GET",
            "SUSR_LOGIN_CHECK_RFC", "PASSWORD_FORMAL_CHECK",
            "SUSR_GET_ADMIN_USER_LOGIN_INFO", "GET_SYSTEM_TIME_REMOTE"
//            , "SUSR_BAPI_USER_UNLOCK"

            /*"BAPI_ADDRESSORG_GETDETAIL", "BAPI_ORGUNITEXT_DATA_GET", */ /* BAPI to Read Organization Addresses, Get data on organizational unit  */

            /*"BAPI_OUTEMPLOYEE_GETLIST", "BAPI_EMPLOYEE_GETDATA", */ /* List of employees in a payroll area, Find Personnel Numbers for Specified Search Criteria  - not found in SAP :((( */

            /*"BAPI_USER_LOCPROFILES_ASSIGN", "BAPI_USER_LOCPROFILES_READ", "BAPI_USER_LOCPROFILES_DELETE" */ /* CUA landscape*/
            /*"BAPI_USER_LOCACTGROUPS_READ", "BAPI_USER_LOCACTGROUPS_DELETE", "BAPI_USER_LOCACTGROUPS_ASSIGN" */ /* CUA landscape*/

            /*"BAPI_USER_EXISTENCE_CHECK", */ /* handled over Exception and parameter RETURN */
            /*"BAPI_USER_ACTGROUPS_DELETE", */ /* replaced with BAPI_USER_ACTGROUPS_ASSIGN */
            /*"BAPI_USER_PROFILES_DELETE" */ /* replaced with BAPI_USER_PROFILES_ASSIGN, NON CUA landscape */
            /*"BAPI_USER_DISPLAY",*/ /*Don't need, using BAPI_USER_GET_DETAIL */
            /*"SUSR_BAPI_USER_LOCK", "BAPI_USER_CREATE" */ /*DO NOT USE !*/
    };

    // SAP roles, groups, profiles
    private static final String AGR_NAME = "AGR_NAME";
    public static final String ACTIVITYGROUPS = "ACTIVITYGROUPS";
    public static final String ACTIVITYGROUPS__ARG_NAME = ACTIVITYGROUPS + SEPARATOR + AGR_NAME;

    private static final String BAPIPROF = "BAPIPROF";
    public static final String PROFILES = "PROFILES";
    public static final String PROFILES_BAPIPROF = PROFILES + SEPARATOR + BAPIPROF;
    public static final String PROFILE_NAME = "PROFILE"; // also as objectClass name

    private static final String USERGROUP = "USERGROUP";
    public static final String GROUPS = "GROUPS";
    public static final String GROUPS_USERGROUP = GROUPS + SEPARATOR + USERGROUP;

    // see for example http://www.sapdatasheet.org/abap/func/BAPI_USER_GET_DETAIL.html
    // these "Paremeter name"-s we can read and write in Type "Exporting"
    private static final String[] READ_WRITE_PARAMETERS = {"ADDRESS", "DEFAULTS", "UCLASS", "LOGONDATA", "ALIAS", "COMPANY", "REF_USER"};
    // these "Paremeter name"-s we can only read (don't have appropirade parameters in BAPI_USER_CHANGE)
    static final String[] READ_ONLY_PARAMETERS = {"ISLOCKED", "LASTMODIFIED", "SNC", "ADMINDATA", "IDENTITY"};
    // variable version of READ_ONLY_PARAMETERS that could be set through connector configuration
    private String[] readOnlyParams;
    // these attributes in "ADDRESS" parameter name we can't update, only set, because "ADDRESSX" in BAPI_USER_CHANGE don't contains these fields
    private static final String[] CREATE_ONLY_ATTRIBUTES = {"ADDRESS" + SEPARATOR + "COUNTY_CODE", "ADDRESS" + SEPARATOR + "COUNTY",
            "ADDRESS" + SEPARATOR + "TOWNSHIP_CODE", "ADDRESS" + SEPARATOR + "TOWNSHIP", "DEFAULTS" + SEPARATOR + "CATTKENNZ"};


    // supported tables reading & writing in tables parameter type
    // "UCLASSSYS", "EXTIDHEAD", "EXTIDPART", "SYSTEMS" not supported yet
    public static final String[] TABLETYPE_PARAMETER_LIST = {"PARAMETER", PROFILES, ACTIVITYGROUPS,
            "RETURN", "ADDTEL", "ADDFAX", "ADDTTX", "ADDTLX", "ADDSMTP", "ADDRML", "ADDX400", "ADDRFC", "ADDPRT", "ADDSSF",
            "ADDURI", "ADDPAG", "ADDCOMREM", "PARAMETER1", GROUPS/*, "UCLASSSYS", "EXTIDHEAD", "EXTIDPART", "SYSTEMS"*/};

    // these tables on update use "change flag" explicitly as is
    private static final List<String> TABLES_WITH_CHANGE_FLAG = Arrays.asList(GROUPS, "PARAMETER", "PARAMETER1");
    // these communication data tables on update use "change flag" in "ADDCOMX"
    private static final List<String> COMMUNICATION_DATA_TABLES_WITH_CHANGE_FLAG = Arrays.asList("ADDTEL",
            "ADDFAX", "ADDTTX", "ADDTLX", "ADDSMTP", "ADDRML", "ADDX400", "ADDRFC", "ADDPRT", "ADDSSF", "ADDURI", "ADDPAG", "ADDCOMREM");

    // with these tables we can manipulate as XML line with all his attributes (for example ACTIVITYGROUPS)
    // and also as only string keys (for example ACTIVITYGROUPS.AGR_NAME) - used in midPoint associations
    public static final Map<String, String> TABLETYPE_PARAMETER_KEYS = new HashMap<>();

    static {
        TABLETYPE_PARAMETER_KEYS.put(ACTIVITYGROUPS, AGR_NAME);
        TABLETYPE_PARAMETER_KEYS.put(PROFILES, BAPIPROF);
        TABLETYPE_PARAMETER_KEYS.put(GROUPS, USERGROUP);
    }

    // LOGONDATA
    private static final String GLTGV = "GLTGV";        //User valid from, AttributeInfo ENABLE_DATE, "LOGONDATA.GLTGV"
    private static final String GLTGB = "GLTGB";        //User valid to, AttributeInfo DISABLE_DATE; "LOGONDATA.GLTGB"

    //ISLOCKED
    private static final String LOCAL_LOCK = "LOCAL_LOCK";     // Local_Lock - Logon generally locked for the local system
    private static final String GLOBAL_LOCK = "GLOB_LOCK";     // GLOB_LOCK - Higher level lock probably
    private static final String WRNG_LOGON = "WRNG_LOGON";     // WRNG_LOGON - Password logon locked by incorrect logon attempts

    public static final String USERNAME = "USERNAME";

    // PASSWORD
    private static final String BAPIPWD = "BAPIPWD";

    //USER_LOGIN_INFO prefix
    private static final String USER_LOGIN_INFO = "USER_LOGIN_INFO";

    public static final SimpleDateFormat SAP_DF = new SimpleDateFormat("yyyy-MM-dd");
    public static final SimpleDateFormat DATE_TIME = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
    // internal SAP DATS/TIMS formats, used as LOW values for BAPI_USER_GETLIST SELECTION_RANGE (MODDATE/MODTIME)
    private static final SimpleDateFormat SAP_DATS = new SimpleDateFormat("yyyyMMdd");
    private static final SimpleDateFormat SAP_TIMS = new SimpleDateFormat("HHmmss");

    private static final String SELECT = "X";

    private SapConfiguration configuration;
    private JCoDestination destination;
    private Map<String, Integer> sapAttributesLength = new HashMap<String, Integer>();
    private Map<String, String> sapAttributesType = new HashMap<String, String>();

    /**
     * FM-backed alias attributes use this separator: {@code <tableName>.<fieldName>}. The same
     * separator as for BAPI structures elsewhere in this connector ({@link #SEPARATOR}); ':' would
     * be illegal in an XML element local name and break midPoint's generated XSD.
     */
    private static final String FM_SEPARATOR = SEPARATOR;

    /** Per-alias resolved metadata for {@link SapConfiguration#getFunctionModules()}. */
    private final Map<String, FunctionModuleMetadata> functionModuleMetadata = new LinkedHashMap<>();

    /** Resolved JCo / config metadata for one function-module-backed object class. Built in {@link #buildFunctionModuleObjectClasses}. */
    private static final class FunctionModuleMetadata {
        final String alias;
        final String readFmName;
        final List<String> outputTables = new ArrayList<>();
        /** Resolved key columns per output table (strict assignments win over alias-wide candidates). */
        final Map<String, List<String>> perTableKeys = new LinkedHashMap<>();
        String triggerFmName;
        /**
         * Auto-detected single optional CHAR/NUM/STRING import parameter on the READ FM, used to
         * call it find-by-key. Null means the FM has no such parameter, in which case the search
         * fetches all and post-filters in memory.
         */
        String readKeyInputParam;
        /** Auto-detected TYPE_DATE import parameter on the TRIGGER FM (null if no trigger). */
        String triggerDateParam;
        /** Auto-detected TYPE_TIME import parameter on the TRIGGER FM (null if absent or no trigger). */
        String triggerTimeParam;
        /** The single TABLES parameter on the TRIGGER FM (null if no trigger). */
        String triggerOutputTable;
        /** First CHAR/NUM/STRING field of the trigger output table - holds the changed OBJID. */
        String triggerKeyColumn;
        FunctionModuleMetadata(String alias, String readFmName) {
            this.alias = alias;
            this.readFmName = readFmName;
        }
    }

	private SapFilter baseAccountQuery;

    private Transformer xmlTransformer;

    // RFC_READ_TABLE metadata caches, populated lazily and kept for the connector instance's lifetime.
    // A table's DDIC field layout and key columns do not change while the connector is in use, and the
    // connector pool is flushed when the configuration/schema changes, so this avoids repeating the
    // NO_DATA structure read and the DD03L key lookup on every search. Cleared in dispose().
    private final Map<String, ReadTableStructure> tableStructureCache = new HashMap<>();
    private final Map<String, List<String>> tableKeyCache = new HashMap<>();

    @Override
    public Configuration getConfiguration() {
        return configuration;
    }

    @Override
    public void init(Configuration configuration) {
        this.configuration = (SapConfiguration) configuration;
        LOG.info("Initialization start, configuration: {0}", this.configuration.toString());

        CustomDestinationDataProvider myProvider = CustomDestinationDataProvider.getInstance();

        //register the provider with the JCo environment;
        //catch IllegalStateException if an instance is already registered
        try {
            if (!com.sap.conn.jco.ext.Environment.isDestinationDataProviderRegistered()) {
                com.sap.conn.jco.ext.Environment.registerDestinationDataProvider(myProvider);
            }
        } catch (IllegalStateException providerAlreadyRegisteredException) {
            //somebody else registered its implementation,
            //stop the execution
            throw new ConnectorIOException(providerAlreadyRegisteredException.getMessage(), providerAlreadyRegisteredException);
        }

        //properties for destination from config
        Properties props = this.configuration.getDestinationProperties();

        String destinationName = this.configuration.getFinalDestinationName();

        Properties destProps = myProvider.getDestinationProperties(destinationName);
        if (destProps == null || !destProps.equals(props)){
            myProvider.setDestinationProperties(destinationName, props);
        }
        // set read only parameters from gui connector configuration
        readOnlyParams =  this.configuration.getReadOnlyParams();
        
        baseAccountQuery = this.configuration.parseBaseAccountQuery();

        if (this.configuration.SNC_MODE_ON.equals(this.configuration.getSncMode())) {
            createDestinationDataFile(destinationName, props);
        }

        // create destination & ping it
        try {
            this.destination = JCoDestinationManager.getDestination(destinationName);
            this.destination.ping();
        } catch (JCoException e) {
            throw new ConnectorIOException(e.getMessage(), e);
        }

        // validate & initialize tables
        configuration.validate();
        // read schema
        schema();

        LOG.info("Initialization finished");
    }


    @Override
    public void checkAlive() {
        if (this.destination == null || !this.destination.isValid()) {
            LOG.ok("check alive: FAILED");
            throw new ConnectorException("Connection check failed");
        }
        try {
            this.destination.ping();
        } catch (JCoException e) {
            LOG.ok("connection ping FAILED: "+e);
            throw new ConnectorException("Connection ping failed", e);
        }
        LOG.ok("check alive: OK");
    }


    private void createDestinationDataFile(String destinationName, Properties connectProperties)
    {
        String fileName = destinationName+".jcoDestination";
        try
        {
            File destCfg = new File(fileName);
            destCfg.deleteOnExit(); // only temporary files
            FileOutputStream fos = new FileOutputStream(destCfg,false);
            connectProperties.store(fos, "for tests only !");
            fos.close();
            LOG.ok("destination file was created: "+destCfg.getName()+", "+destCfg.getAbsolutePath());
        }
        catch (Exception e)
        {
            throw new RuntimeException("Unable to create the destination file: "+fileName, e);
        }
    }

    private void deleteDestinationDataFile(String destinationName)
    {
        String fileName = destinationName+".jcoDestination";
        try
        {
            File destCfg = new File(fileName);
            boolean deleted = destCfg.delete();
            if (deleted) {
                LOG.ok("destination file was deleted: " + destCfg.getName() + ", " + destCfg.getAbsolutePath());
            }
        }
        catch (Exception e)
        {
            LOG.warn("Unable to delete the destination file: "+fileName, e);
        }
    }

    @Override
    public void dispose() {
        if ((this.destination != null) && (JCoContext.isStateful(this.destination))) {
            if (this.configuration != null && this.configuration.SNC_MODE_ON.equals(this.configuration.getSncMode())) {
                deleteDestinationDataFile(this.destination.getDestinationName());
            }
            try {
                JCoContext.end(this.destination);
            } catch (JCoException jcoe) {
                throw new ConnectorIOException(jcoe.getMessage(), jcoe);
            }
        }
        tableStructureCache.clear();
        tableKeyCache.clear();
        this.configuration = null;
    }

    @Override
    public void test() {
        try {
            this.destination.ping();
            if (configuration.getTestBapiFunctionPermission()) {

                // Hardcoded list of BAPIs the connector always (potentially) needs. Conditional
                // skips: _TRANSACTION_ when useTransaction=false, and SUSR_GET_ADMIN_USER_LOGIN_INFO
                // when alsoReadLoginInfo=false. Everything else stays in the probe because midPoint
                // can reach any of these code paths during create/update/delete/password.
                List<String> notFoundFunctions = new LinkedList<>();
                for (String function : BAPI_FUNCTION_LIST) {
                    if (skipFunctionForCurrentConfig(function)) {
                        continue;
                    }
                    JCoFunction jcoFunc = this.destination.getRepository().getFunction(function);
                    if (jcoFunc == null) {
                        notFoundFunctions.add(function);
                    }
                }

				// The actually-configured table-read FM. Replaces the previously hardcoded
                // RFC_GET_TABLE_ENTRIES check so a resource that opted into RFC_READ_TABLE /
                // BBP_RFC_READ_TABLE / a custom Z-FM gets its real FM probed, not the legacy one.
                String tableReadFn = configuration.getTableReadFunction();
                if (this.destination.getRepository().getFunction(tableReadFn) == null) {
                    notFoundFunctions.add(tableReadFn + " (configured tableReadFunction)");
                }

                // Configured function modules from <cfg:functionModules>. READ FM is mandatory per
                // alias; TRIGGER FM is optional and only present when sync is wanted.
                for (Map.Entry<String, String> e : configuration.getFunctionModuleReadNames().entrySet()) {
                    if (this.destination.getRepository().getFunction(e.getValue()) == null) {
                        notFoundFunctions.add(e.getValue() + " (READ FM, alias '" + e.getKey() + "')");
                    }
                }
                for (Map.Entry<String, String> e : configuration.getFunctionModuleTriggerNames().entrySet()) {
                    if (this.destination.getRepository().getFunction(e.getValue()) == null) {
                        notFoundFunctions.add(e.getValue() + " (TRIGGER FM, alias '" + e.getKey() + "')");
                    }
                }

                if (notFoundFunctions.size() > 0) {
                    throw new ConfigurationException("these BAPI / function-module names are not accessible: "
                            + notFoundFunctions);
                }

                // Probe read access to every SAP table the resource will actually touch:
                // every <cfg:tables> alias, every <cfg:subTables> entry, and - in RFC_READ_TABLE
                // mode - DD03L (the data dictionary used for column metadata / key discovery).
                // In RFC_READ_TABLE mode the per-table WHERE clause is applied so syntax / unknown
                // column / S_TABU_DIS errors all surface at test time; a WHERE that legitimately
                // matches zero rows does NOT fail the probe (SAP returns normally with empty
                // data). Permission failures aggregate into one ConfigurationException listing
                // each unreachable table, so a misconfigured resource produces one clear report
                // rather than failing one search at a time at runtime.
                List<String> notReadableTables = new LinkedList<>();
                if (configuration.isReadTableMode()) {
                    probeTableReadAccessInto(notReadableTables, "DD03L",
                            "DDIC dictionary, used for schema discovery and key detection", null);
                }
                Map<String, String> tableWhereByAlias = configuration.getTableWhere();
                for (Map.Entry<String, String> entry : configuration.getTableNames().entrySet()) {
                    String alias = entry.getKey();
                    probeTableReadAccessInto(notReadableTables, entry.getValue(),
                            "table alias '" + alias + "'",
                            tableWhereByAlias.get(alias));
                }
                for (Map.Entry<String, List<SubTableMetadata>> aliasEntry
                        : configuration.getSubTablesMetadata().entrySet()) {
                    for (SubTableMetadata sub : aliasEntry.getValue()) {
                        // A sub-table WHERE that references root-row fields (<rootAlias>.<field>)
                        // can only be resolved per-row at runtime; we have no root row here, so
                        // probe without the WHERE in that case - existence + read auth still get
                        // checked, only the WHERE syntax/columns don't.
                        String subWhere = sub.getRootFieldReferences().isEmpty() ? sub.getWhere() : null;
                        probeTableReadAccessInto(notReadableTables, sub.getTableName(),
                                "sub-table of alias '" + aliasEntry.getKey() + "'",
                                subWhere);
                    }
                }
                if (!notReadableTables.isEmpty()) {
                    throw new ConfigurationException(
                            "these SAP tables are not readable by the connector user: "
                                    + notReadableTables);
                }

                // (4) Existing transaction-context smoke test.
                if (configuration.getUseTransaction()) {
                    JCoContext.begin(destination);
                    JCoContext.end(destination);
                }
            }
        } catch (JCoException e) {
            throw new ConfigurationException(e.getMessage(), e);
        }
    }

    /**
     * Returns {@code true} when {@code function} can be skipped in the {@link #test()} probe
     * because the surrounding feature is turned off in the configuration. Keeps test() readable
     * and makes new conditional skips easy to add.
     */
    private boolean skipFunctionForCurrentConfig(String function) {
        if (!configuration.getUseTransaction() && function.contains("_TRANSACTION_")) {
            return true;
        }
        if (!configuration.getAlsoReadLoginInfo() && "SUSR_GET_ADMIN_USER_LOGIN_INFO".equals(function)) {
            return true;
        }
        return false;
    }

    /**
     * Probes read access to {@code tableName} using the active table-read path. In
     * {@code RFC_READ_TABLE} mode does a server-side capped one-row read ({@code ROWCOUNT=1},
     * {@code USE_ET_DATA_4_RETURN=X} when supported) with the optional per-table {@code whereClause}
     * applied as {@code OPTIONS}; this catches WHERE-syntax errors ({@code OPTION_NOT_VALID}),
     * unknown columns in the WHERE ({@code FIELD_NOT_VALID}), and table-level
     * S_TABU_DIS / NOT_AUTHORIZED failures, while a WHERE that legitimately matches zero rows
     * still succeeds (SAP returns normally with no data, no exception). In the legacy
     * {@code RFC_GET_TABLE_ENTRIES} path WHERE/OPTIONS is not supported by the FM, so the probe
     * is a {@code MAX_ENTRIES=1} call and {@code whereClause} is ignored. Adds a human-readable
     * entry to {@code failures} on error; the test() driver aggregates them.
     */
    private void probeTableReadAccessInto(List<String> failures, String tableName, String role,
            String whereClause) {
        try {
            if (configuration.isReadTableMode()) {
                JCoFunction function = getReadTableFunction();
                JCoParameterList imports = function.getImportParameterList();
                imports.setValue("QUERY_TABLE", tableName);
                imports.setValue("ROWCOUNT", 1);
                if (imports.getListMetaData().hasField("USE_ET_DATA_4_RETURN")) {
                    // Avoid DATA_BUFFER_EXCEEDED on wide tables - their row image would otherwise
                    // overflow the legacy DATA work area at 512 bytes.
                    imports.setValue("USE_ET_DATA_4_RETURN", "X");
                }
                setOptions(function, whereClause);
                function.execute(destination);
            } else {
                JCoFunction function = destination.getRepository().getFunction(SapConfiguration.FN_GET_TABLE_ENTRIES);
                if (function == null) {
                    throw new RuntimeException(SapConfiguration.FN_GET_TABLE_ENTRIES + " not found");
                }
                function.getImportParameterList().setValue("TABLE_NAME", tableName);
                function.getImportParameterList().setValue("MAX_ENTRIES", 1);
                function.execute(destination);
            }
        } catch (Exception e) {
            failures.add(tableName + " (" + role + "): " + e.getMessage());
        }
    }

    @Override
    public Schema schema() {
        SchemaBuilder builder = new SchemaBuilder(SapConnector.class);

        // Reject any <cfg:associations> entry whose source/target class doesn't resolve to a
        // class the connector will actually build (USER, PROFILE, any <cfg:tables> alias, or any
        // <cfg:functionModules> alias). Cheaper to fail here than after a partial schema build.
        validateAssociationClassReferences();

        buildAccountObjectClass(builder);

        if (configuration.isReadTableMode()) {
            buildReadTableObjectClasses(builder);
        } else {
            buildTableObjectClasses(builder);
        }

        buildFunctionModuleObjectClasses(builder);

        buildProfileObjectClass(builder);

        return builder.build();
    }

    /** Canonical name used in {@code <cfg:associations>} for the account class, regardless of
     *  {@code useNativeClassNames} (which decides between {@code __ACCOUNT__} and {@code USER}). */
    private static final String USER_CANONICAL = "USER";

    /**
     * Verifies every {@link AssociationSpec}'s {@code sourceClass} and {@code targetClass} resolve to
     * a class the connector will actually build. {@code USER} (case-insensitive) is canonical and
     * always resolves to the account class; everything else must exactly match a defined
     * {@code <cfg:tables>} alias, a {@code <cfg:functionModules>} alias, or {@code PROFILE}.
     */
    private void validateAssociationClassReferences() {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        Set<String> knownClasses = new LinkedHashSet<>();
        knownClasses.add(USER_CANONICAL);
        knownClasses.add(PROFILE_NAME);
        knownClasses.addAll(configuration.getTableNames().keySet());
        knownClasses.addAll(configuration.getFunctionModuleReadNames().keySet());
        for (AssociationSpec spec : specs.values()) {
            checkAssociationClassRef(spec, spec.getSourceClass(), "source", knownClasses);
            checkAssociationClassRef(spec, spec.getTargetClass(), "target", knownClasses);
        }
    }

    private static void checkAssociationClassRef(AssociationSpec spec, String configuredClass,
            String role, Set<String> knownClasses) {
        if (USER_CANONICAL.equalsIgnoreCase(configuredClass)) {
            return;
        }
        if (!knownClasses.contains(configuredClass)) {
            throw new ConfigurationException("association '" + spec.getName() + "' " + role
                    + " class '" + configuredClass + "' is not a defined object class."
                    + " Known classes: " + knownClasses);
        }
    }

    /**
     * Returns {@code true} when the user-facing {@code configuredName} in {@code <cfg:associations>}
     * refers to the same object class as the connector's actual {@code actualClassName}. {@code USER}
     * (case-insensitive) is canonical for the account class, which may surface as
     * {@code __ACCOUNT__} or {@code USER} depending on {@code useNativeClassNames}.
     */
    private boolean isAliasEqual(String configuredName, String actualClassName) {
        if (USER_CANONICAL.equalsIgnoreCase(configuredName)) {
            return actualClassName.equals(configuration.getAccountClassName());
        }
        return configuredName.equals(actualClassName);
    }

    /**
     * For each {@link AssociationSpec} whose source class is {@code classAlias}, adds a
     * SUBJECT-role {@code ConnectorObjectReference} attribute (writable or read-only per
     * {@code writeable}). For each spec whose <em>target</em> class is {@code classAlias} and
     * which declared a reverse name, adds a read-only OBJECT-role reference attribute. Collisions
     * with attributes the build method has already emitted bubble up from ConnId as
     * {@code IllegalArgumentException}; we rewrap them as {@link ConfigurationException} with the
     * association name so the diagnostics are clear at validate / init time.
     */
    private void addAssociationAttributes(String classAlias, ObjectClassInfoBuilder objClassBuilder,
            boolean writeable) {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        for (AssociationSpec spec : specs.values()) {
            if (isAliasEqual(spec.getSourceClass(), classAlias)) {
                AttributeInfo forward = buildReferenceAttributeInfo(spec.getName(),
                        spec.getTargetClass(), AttributeInfo.RoleInReference.SUBJECT, writeable);
                try {
                    objClassBuilder.addAttributeInfo(forward);
                } catch (IllegalArgumentException e) {
                    throw new ConfigurationException("association '" + spec.getName()
                            + "' name collides with an existing attribute on source class '"
                            + spec.getSourceClass() + "'; pick a non-colliding 'as <NAME>'."
                            + " Underlying: " + e.getMessage(), e);
                }
            }
            if (spec.getReverseName() != null && isAliasEqual(spec.getTargetClass(), classAlias)) {
                AttributeInfo reverse = buildReferenceAttributeInfo(spec.getReverseName(),
                        spec.getSourceClass(), AttributeInfo.RoleInReference.OBJECT, false);
                try {
                    objClassBuilder.addAttributeInfo(reverse);
                } catch (IllegalArgumentException e) {
                    throw new ConfigurationException("reverse name '" + spec.getReverseName()
                            + "' (association '" + spec.getName() + "') collides with an existing"
                            + " attribute on target class '" + spec.getTargetClass()
                            + "'; pick a non-colliding 'reverse <REVNAME>'."
                            + " Underlying: " + e.getMessage(), e);
                }
            }
        }
    }

    private static AttributeInfo buildReferenceAttributeInfo(String attrName,
            String referencedObjectClass, AttributeInfo.RoleInReference role, boolean writeable) {
        AttributeInfoBuilder b = new AttributeInfoBuilder(attrName, ConnectorObjectReference.class);
        b.setMultiValued(true);
        b.setRoleInReference(role.toString());
        b.setReferencedObjectClassName(referencedObjectClass);
        b.setReadable(true);
        b.setCreateable(writeable);
        b.setUpdateable(writeable);
        return b.build();
    }

    /**
     * Builds one ConnId object class per entry in {@code <cfg:functionModules>}. For each alias,
     * resolves the READ FM via JCo, walks its TABLES parameters to discover output table structure,
     * resolves per-output-table key columns from the configured strict/candidate keys, and emits
     * read-only multi-valued attributes named {@code <tableName>:<fieldName>}. Caches the resolved
     * metadata in {@link #functionModuleMetadata} for the search/sync code paths.
     */
    private void buildFunctionModuleObjectClasses(SchemaBuilder builder) {
        functionModuleMetadata.clear();
        Map<String, String> readNames = configuration.getFunctionModuleReadNames();
        if (readNames == null || readNames.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> e : readNames.entrySet()) {
            String alias = e.getKey();
            String readFmName = e.getValue();
            FunctionModuleMetadata meta = new FunctionModuleMetadata(alias, readFmName);
            meta.triggerFmName = configuration.getFunctionModuleTriggerNames().get(alias);

            JCoFunction read;
            try {
                read = destination.getRepository().getFunction(readFmName);
            } catch (JCoException jce) {
                throw new ConnectorIOException("Error resolving READ function module '" + readFmName
                        + "' (alias '" + alias + "') in SAP repository: " + jce.getMessage(), jce);
            }
            if (read == null) {
                throw new ConfigurationException("READ function module '" + readFmName
                        + "' (alias '" + alias + "') not found in SAP repository");
            }
            JCoParameterList tables = read.getTableParameterList();
            JCoListMetaData tablesMeta = tables == null ? null : tables.getListMetaData();
            if (tablesMeta == null || tablesMeta.getFieldCount() == 0) {
                throw new ConfigurationException("READ function module '" + readFmName + "' (alias '"
                        + alias + "') exposes no TABLES parameters - cannot build object class");
            }

            Map<String, List<String>> strict = configuration.getFunctionModuleStrictKeys()
                    .getOrDefault(alias, Collections.emptyMap());
            List<String> candidates = configuration.getFunctionModuleKeyCandidates()
                    .getOrDefault(alias, Collections.emptyList());

            ObjectClassInfoBuilder objClassBuilder = new ObjectClassInfoBuilder();
            objClassBuilder.setType(alias);

            for (int t = 0; t < tablesMeta.getFieldCount(); t++) {
                String tableName = tablesMeta.getName(t);
                meta.outputTables.add(tableName);
                JCoRecordMetaData rmd = tables.getTable(tableName).getRecordMetaData();

                Set<String> fieldNames = new LinkedHashSet<>();
                for (int f = 0; f < rmd.getFieldCount(); f++) {
                    fieldNames.add(rmd.getName(f));
                }

                List<String> keys = resolveKeyColumnsForTable(alias, readFmName, tableName,
                        strict, candidates, fieldNames);
                meta.perTableKeys.put(tableName, keys);

                for (int f = 0; f < rmd.getFieldCount(); f++) {
                    String fieldName = rmd.getName(f);
                    String attrName = tableName + FM_SEPARATOR + fieldName;
                    // String for every field, matching executeTableQuery / executeReadTableQuery -
                    // simpler than per-type conversion at read time and consistent with the rest
                    // of the connector's table-backed object classes.
                    AttributeInfoBuilder ab = new AttributeInfoBuilder(attrName, String.class);
                    ab.setMultiValued(true);
                    ab.setCreateable(false);
                    ab.setUpdateable(false);
                    objClassBuilder.addAttributeInfo(ab.build());
                    sapAttributesLength.put(attrName, rmd.getLength(f));
                    sapAttributesType.put(attrName, rmd.getClassNameOfField(f));
                }
            }

            meta.readKeyInputParam = detectReadKeyInputParam(read, readFmName, alias);

            if (meta.triggerFmName != null) {
                introspectTriggerFm(meta);
            }

            AttributeInfoBuilder uidAib = new AttributeInfoBuilder(Uid.NAME);
            uidAib.setRequired(true);
            objClassBuilder.addAttributeInfo(uidAib.build());
            AttributeInfoBuilder nameAib = new AttributeInfoBuilder(Name.NAME);
            nameAib.setRequired(true);
            objClassBuilder.addAttributeInfo(nameAib.build());

            // FM-backed classes are read-only in v1; native associations on them too.
            addAssociationAttributes(alias, objClassBuilder, false);

            builder.defineObjectClass(objClassBuilder.build());
            functionModuleMetadata.put(alias, meta);
            LOG.ok("Function-module object class ''{0}'' built from {1}: {2} output table(s), keys={3}",
                    alias, readFmName, meta.outputTables.size(), meta.perTableKeys);
        }
    }

    /**
     * Strict per-table assignment wins; otherwise the first alias-wide candidate whose name exists
     * in the table's field set wins. Throws {@link ConfigurationException} on no resolution or on a
     * strict assignment naming a field that doesn't exist in the output table.
     */
    private static List<String> resolveKeyColumnsForTable(String alias, String readFmName, String tableName,
            Map<String, List<String>> strict, List<String> candidates, Set<String> fieldNames) {
        if (strict.containsKey(tableName)) {
            List<String> strictKeys = strict.get(tableName);
            for (String k : strictKeys) {
                if (!fieldNames.contains(k)) {
                    throw new ConfigurationException("strict key '" + tableName + FM_SEPARATOR + k
                            + "' for alias '" + alias + "' does not exist in output table " + tableName
                            + " of " + readFmName + "; existing fields: " + fieldNames);
                }
            }
            return new ArrayList<>(strictKeys);
        }
        for (String candidate : candidates) {
            if (fieldNames.contains(candidate)) {
                return new ArrayList<>(Collections.singletonList(candidate));
            }
        }
        throw new ConfigurationException("no key column resolves for output table " + tableName
                + " of alias '" + alias + "' (" + readFmName + "): none of candidates " + candidates
                + " exist among fields " + fieldNames
                + " and no strict assignment is configured. Add '" + tableName + FM_SEPARATOR
                + "<field>' to the alias's 'keys' clause.");
    }

    /**
     * Resolves the TRIGGER FM and auto-detects (a) the DATE input parameter, (b) the optional TIME
     * input parameter, (c) the single output table, and (d) the column inside it that holds the
     * changed OBJID. All non-optional pieces missing -> {@link ConfigurationException} at init time.
     */
    private void introspectTriggerFm(FunctionModuleMetadata meta) {
        JCoFunction trigger;
        try {
            trigger = destination.getRepository().getFunction(meta.triggerFmName);
        } catch (JCoException jce) {
            throw new ConnectorIOException("Error resolving TRIGGER function module '" + meta.triggerFmName
                    + "' (alias '" + meta.alias + "') in SAP repository: " + jce.getMessage(), jce);
        }
        if (trigger == null) {
            throw new ConfigurationException("TRIGGER function module '" + meta.triggerFmName
                    + "' (alias '" + meta.alias + "') not found in SAP repository");
        }
        JCoParameterList imports = trigger.getImportParameterList();
        if (imports != null) {
            JCoListMetaData md = imports.getListMetaData();
            for (int i = 0; i < md.getFieldCount(); i++) {
                int type = md.getType(i);
                if (meta.triggerDateParam == null && type == JCoMetaData.TYPE_DATE) {
                    meta.triggerDateParam = md.getName(i);
                } else if (meta.triggerTimeParam == null && type == JCoMetaData.TYPE_TIME) {
                    meta.triggerTimeParam = md.getName(i);
                }
            }
        }
        if (meta.triggerDateParam == null) {
            throw new ConfigurationException("TRIGGER function module '" + meta.triggerFmName
                    + "' (alias '" + meta.alias + "') has no TYPE_DATE import parameter - "
                    + "cannot drive sync without a date floor input");
        }
        JCoParameterList tables = trigger.getTableParameterList();
        JCoListMetaData tablesMd = tables == null ? null : tables.getListMetaData();
        if (tablesMd == null || tablesMd.getFieldCount() == 0) {
            throw new ConfigurationException("TRIGGER function module '" + meta.triggerFmName
                    + "' (alias '" + meta.alias + "') has no TABLES output - cannot read changed OBJIDs");
        }
        if (tablesMd.getFieldCount() > 1) {
            LOG.warn("TRIGGER FM ''{0}'' (alias ''{1}'') has {2} TABLES outputs; using the first (''{3}'')",
                    meta.triggerFmName, meta.alias, tablesMd.getFieldCount(), tablesMd.getName(0));
        }
        meta.triggerOutputTable = tablesMd.getName(0);
        JCoRecordMetaData rmd = tables.getTable(meta.triggerOutputTable).getRecordMetaData();
        for (int f = 0; f < rmd.getFieldCount(); f++) {
            int type = rmd.getType(f);
            if (type == JCoMetaData.TYPE_CHAR || type == JCoMetaData.TYPE_NUM
                    || type == JCoMetaData.TYPE_STRING) {
                meta.triggerKeyColumn = rmd.getName(f);
                break;
            }
        }
        if (meta.triggerKeyColumn == null) {
            throw new ConfigurationException("TRIGGER FM '" + meta.triggerFmName + "' (alias '" + meta.alias
                    + "') output table " + meta.triggerOutputTable
                    + " has no CHAR/NUM/STRING column to use as the changed-OBJID key");
        }
        LOG.ok("Trigger FM ''{0}'' for alias ''{1}'': dateParam={2}, timeParam={3}, outputTable={4}, keyColumn={5}",
                meta.triggerFmName, meta.alias, meta.triggerDateParam, meta.triggerTimeParam,
                meta.triggerOutputTable, meta.triggerKeyColumn);
    }

    /**
     * Returns the name of the first <em>optional</em> import parameter of the READ FM whose JCo type
     * is CHAR / NUM / STRING - the one to set for find-by-key. Returns null if no such parameter
     * exists (find-by-key then falls back to fetch-all + in-memory equality filter).
     */
    private static String detectReadKeyInputParam(JCoFunction read, String readFmName, String alias) {
        JCoParameterList imports = read.getImportParameterList();
        if (imports == null) {
            return null;
        }
        JCoListMetaData md = imports.getListMetaData();
        for (int i = 0; i < md.getFieldCount(); i++) {
            if (!md.isOptional(i)) {
                continue;
            }
            int type = md.getType(i);
            if (type == JCoMetaData.TYPE_CHAR || type == JCoMetaData.TYPE_NUM
                    || type == JCoMetaData.TYPE_STRING) {
                String name = md.getName(i);
                LOG.ok("Function-module alias ''{0}'' ({1}): auto-detected key input parameter ''{2}''",
                        alias, readFmName, name);
                return name;
            }
        }
        LOG.ok("Function-module alias ''{0}'' ({1}): no optional CHAR/NUM/STRING import parameter - "
                + "find-by-key will fall back to fetch-all + in-memory filter", alias, readFmName);
        return null;
    }

    /**
     * Executes the READ FM for one FM-backed alias and emits one {@link ConnectorObject} per unique
     * object key. The object key per row is the concatenation of the resolved key column values
     * for that row's output table (different tables may resolve to different key columns, but the
     * values denote the same logical identity - e.g. PA0000.PERNR == PA1001.OBJID for a P object).
     *
     * <p>Server-side filter: when find-by-key is requested and a key input parameter was
     * auto-detected, sets it on the FM. Otherwise pulls everything and post-filters by the
     * concatenated key value. {@code query.getInMemoryFilter()} is applied per-object after the
     * shadow is built. Pagination honours {@code OperationOptions.getPageSize()} client-side and
     * stops as soon as {@code handler.handle()} returns false.
     */
    private void executeFunctionModuleQuery(String alias, SapFilter query, ResultsHandler handler,
                                            OperationOptions options) {
        FunctionModuleMetadata meta = functionModuleMetadata.get(alias);
        if (meta == null) {
            throw new IllegalStateException("no cached metadata for function-module alias '"
                    + alias + "' - init() must have populated this");
        }
        String byNameEquals = (query == null) ? null : query.getBasicByNameEquals();
        boolean isFindByKey = byNameEquals != null;
        Integer pageSize = (options == null) ? null : options.getPageSize();
        try {
            JCoFunction read = destination.getRepository().getFunction(meta.readFmName);
            if (read == null) {
                throw new ConnectorIOException("READ function module '" + meta.readFmName
                        + "' (alias '" + alias + "') not found in SAP repository");
            }
            boolean serverSideFiltered = false;
            if (isFindByKey && meta.readKeyInputParam != null) {
                read.getImportParameterList().setValue(meta.readKeyInputParam, byNameEquals);
                serverSideFiltered = true;
                LOG.ok("function-module query on ''{0}'': server-side filter {1}=''{2}''",
                        alias, meta.readKeyInputParam, byNameEquals);
            } else {
                LOG.ok("function-module query on ''{0}'': fetch-all (find-by-key={1}, hasKeyParam={2})",
                        alias, isFindByKey, meta.readKeyInputParam != null);
            }

            read.execute(destination);

            Map<String, Map<String, List<Map<String, String>>>> grouped =
                    groupReadFmRowsByObjectKey(meta, read, byNameEquals, serverSideFiltered);

            int handled = 0;
            for (Map.Entry<String, Map<String, List<Map<String, String>>>> e : grouped.entrySet()) {
                ConnectorObject object = buildConnectorObjectFromRowGroup(meta, alias, e.getKey(), e.getValue());
                if (query != null && query.getInMemoryFilter() != null
                        && !query.getInMemoryFilter().accept(object)) {
                    continue;
                }
                if (!handler.handle(object)) {
                    LOG.ok("function-module query on ''{0}'': handler asked to stop after {1} objects",
                            alias, handled + 1);
                    return;
                }
                handled++;
                if (pageSize != null && pageSize > 0 && handled >= pageSize) {
                    LOG.ok("function-module query on ''{0}'': reached pageSize {1}", alias, pageSize);
                    return;
                }
            }
            LOG.ok("function-module query on ''{0}'': emitted {1} object(s) (from {2} row group(s))",
                    alias, handled, grouped.size());
        } catch (JCoException e) {
            throw new ConnectorIOException("Error executing READ FM '" + meta.readFmName
                    + "' for alias '" + alias + "': " + e.getMessage(), e);
        }
    }

    /**
     * Walks the READ FM's TABLES output and groups rows by object key, dropping rows whose
     * concatenated key is empty. When {@code byNameEquals} is set and {@code serverSideFiltered}
     * is false, also drops rows whose object key doesn't match (post-filter). Preserves output-table
     * declaration order so multi-valued attributes come out in the FM's natural row order.
     */
    private static Map<String, Map<String, List<Map<String, String>>>> groupReadFmRowsByObjectKey(
            FunctionModuleMetadata meta, JCoFunction read,
            String byNameEquals, boolean serverSideFiltered) {
        Map<String, Map<String, List<Map<String, String>>>> grouped = new LinkedHashMap<>();
        for (String tableName : meta.outputTables) {
            JCoTable table = read.getTableParameterList().getTable(tableName);
            if (table.getNumRows() == 0) {
                continue;
            }
            List<String> keyCols = meta.perTableKeys.get(tableName);
            JCoRecordMetaData rmd = table.getRecordMetaData();
            table.firstRow();
            do {
                String objectKey = concatenateKeyValues(table, keyCols);
                if (objectKey.isEmpty()) {
                    continue;
                }
                if (byNameEquals != null && !serverSideFiltered && !objectKey.equals(byNameEquals)) {
                    continue;
                }
                Map<String, String> row = new LinkedHashMap<>();
                for (int f = 0; f < rmd.getFieldCount(); f++) {
                    String fieldName = rmd.getName(f);
                    String value = table.getString(fieldName);
                    if (value != null && !value.isEmpty()) {
                        row.put(fieldName, value);
                    }
                }
                grouped
                        .computeIfAbsent(objectKey, k -> new LinkedHashMap<>())
                        .computeIfAbsent(tableName, k -> new ArrayList<>())
                        .add(row);
            } while (table.nextRow());
        }
        return grouped;
    }

    /**
     * Builds one {@link ConnectorObject} for {@code objectKey} given its already-grouped row data.
     * Tables with no rows on this object don't contribute any attribute; fields with no value on
     * a given row are already absent from the row map (handled in the grouping step).
     */
    private ConnectorObject buildConnectorObjectFromRowGroup(FunctionModuleMetadata meta,
            String alias, String objectKey, Map<String, List<Map<String, String>>> perTableRows) {
        ConnectorObjectBuilder builder = new ConnectorObjectBuilder();
        builder.setObjectClass(new ObjectClass(alias));
        builder.setUid(objectKey);
        builder.setName(objectKey);
        for (String tableName : meta.outputTables) {
            List<Map<String, String>> rows = perTableRows.get(tableName);
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            Map<String, List<Object>> perField = new LinkedHashMap<>();
            for (Map<String, String> row : rows) {
                for (Map.Entry<String, String> fv : row.entrySet()) {
                    perField.computeIfAbsent(fv.getKey(), k -> new ArrayList<>()).add(fv.getValue());
                }
            }
            for (Map.Entry<String, List<Object>> fv : perField.entrySet()) {
                builder.addAttribute(tableName + FM_SEPARATOR + fv.getKey(), fv.getValue());
            }
        }
        addFunctionModuleAssociationReferences(alias, builder, perTableRows);
        return builder.build();
    }

    /**
     * For every {@link AssociationSpec} whose source is the given FM-backed alias, walks the rows of
     * the source table (parsed from the spec's source field as {@code <outputTable>.<field>}) and
     * emits one {@code ConnectorObjectReference} per non-empty key value. Multiple rows in the same
     * output table contribute multiple references on the multi-valued attribute. {@code with} clause
     * fields are pulled from the same row alongside the identifier.
     */
    private void addFunctionModuleAssociationReferences(String classAlias,
            ConnectorObjectBuilder builder, Map<String, List<Map<String, String>>> perTableRows) {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        for (AssociationSpec spec : specs.values()) {
            if (!classAlias.equals(spec.getSourceClass())) {
                continue;
            }
            int dot = spec.getSourceField().indexOf('.');
            if (dot < 0) {
                LOG.warn("association ''{0}'' on FM-backed alias ''{1}'': source field ''{2}'' has no"
                        + " '.<field>' suffix - FM-backed sources expect '<outputTable>.<field>'."
                        + " Skipping.",
                        spec.getName(), classAlias, spec.getSourceField());
                continue;
            }
            String outputTable = spec.getSourceField().substring(0, dot);
            String keyField = spec.getSourceField().substring(dot + 1);
            if (keyField.contains(".")) {
                LOG.warn("association ''{0}'' on FM-backed alias ''{1}'': source field ''{2}'' has too"
                        + " many dots. Skipping.",
                        spec.getName(), classAlias, spec.getSourceField());
                continue;
            }
            List<Map<String, String>> rows = perTableRows.get(outputTable);
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            List<ConnectorObjectReference> refs = new ArrayList<>();
            for (Map<String, String> row : rows) {
                String keyValue = row.get(keyField);
                if (keyValue == null || keyValue.isEmpty()) {
                    continue;
                }
                Set<Attribute> attrs = new LinkedHashSet<>();
                attrs.add(new Name(keyValue));
                for (String fld : spec.getWithFields()) {
                    String v = row.get(fld);
                    if (v != null && !v.isEmpty()) {
                        attrs.add(AttributeBuilder.build(fld, v));
                    }
                }
                ConnectorObjectIdentification id = new ConnectorObjectIdentification(
                        new ObjectClass(spec.getTargetClass()), attrs);
                refs.add(new ConnectorObjectReference(id));
            }
            if (!refs.isEmpty()) {
                builder.addAttribute(AttributeBuilder.build(spec.getName(), refs));
            }
        }
    }

    /**
     * Polls the TRIGGER FM for OBJIDs modified at or after {@code fromToken}, then for each OBJID
     * re-reads the full object via the READ FM and emits a {@code CREATE_OR_UPDATE} sync delta.
     * All emitted deltas share the same token (SAP server time minus 1s, mirroring the
     * {@link #getLatestSyncToken} pattern) - the trigger FM doesn't return per-OBJID timestamps so
     * we can't watermark deltas individually. Idempotent: re-running with the same fromToken
     * re-emits the same set of deltas.
     */
    private void executeFunctionModuleSync(String alias, SyncToken syncToken, SyncResultsHandler handler) {
        FunctionModuleMetadata meta = functionModuleMetadata.get(alias);
        if (meta == null) {
            throw new IllegalStateException("no cached metadata for function-module alias '" + alias + "'");
        }
        if (meta.triggerFmName == null) {
            throw new UnsupportedOperationException("sync on function-module-backed object class '"
                    + alias + "' requires a TRIGGER function module; none is configured (add 'trigger <FM>'"
                    + " to the functionModules entry)");
        }
        Date fromToken;
        if (syncToken != null && syncToken.getValue() instanceof Long) {
            fromToken = new Date((Long) syncToken.getValue());
        } else {
            // Initial poll: anchor before any conceivable SAP change date.
            fromToken = new Date(0L);
            LOG.warn("sync on ''{0}'': syncToken absent or not Long ({1}); using epoch as floor", alias, syncToken);
        }

        try {
            JCoFunction trigger = destination.getRepository().getFunction(meta.triggerFmName);
            if (trigger == null) {
                throw new ConnectorIOException("TRIGGER function module '" + meta.triggerFmName
                        + "' (alias '" + alias + "') not found in SAP repository at sync time");
            }
            trigger.getImportParameterList().setValue(meta.triggerDateParam, SAP_DATS.format(fromToken));
            if (meta.triggerTimeParam != null) {
                trigger.getImportParameterList().setValue(meta.triggerTimeParam, SAP_TIMS.format(fromToken));
            }
            LOG.ok("sync on ''{0}'': calling TRIGGER FM {1} with {2}=''{3}'' {4}={5}",
                    alias, meta.triggerFmName, meta.triggerDateParam, SAP_DATS.format(fromToken),
                    meta.triggerTimeParam == null ? "(no time param)" : meta.triggerTimeParam,
                    meta.triggerTimeParam == null ? "-" : SAP_TIMS.format(fromToken));
            trigger.execute(destination);

            Set<String> changedKeys = new LinkedHashSet<>();
            JCoTable out = trigger.getTableParameterList().getTable(meta.triggerOutputTable);
            if (out.getNumRows() > 0) {
                out.firstRow();
                do {
                    String value = out.getString(meta.triggerKeyColumn);
                    if (value != null && !value.isEmpty()) {
                        changedKeys.add(value);
                    }
                } while (out.nextRow());
            }
            LOG.info("sync on ''{0}'': TRIGGER FM returned {1} changed key(s) since {2}",
                    alias, changedKeys.size(), fromToken);

            // Single token for every delta in this batch (see method-level note).
            Date serverNow = getServerTime();
            long tokenMillis = (serverNow != null ? serverNow.getTime() : System.currentTimeMillis()) - 1000L;
            SyncToken nextToken = new SyncToken(tokenMillis);

            int emitted = 0;
            for (String key : changedKeys) {
                ConnectorObject object = readOneByObjectKey(meta, alias, key);
                if (object == null) {
                    LOG.warn("sync on ''{0}'': TRIGGER FM reported key {1} but READ FM returned no rows;"
                            + " skipping (deleted between trigger and read?)", alias, key);
                    continue;
                }
                SyncDeltaBuilder db = new SyncDeltaBuilder();
                db.setDeltaType(SyncDeltaType.CREATE_OR_UPDATE);
                db.setToken(nextToken);
                db.setUid(new Uid(key));
                db.setObject(object);
                if (!handler.handle(db.build())) {
                    LOG.ok("sync on ''{0}'': handler asked to stop after {1} deltas", alias, emitted + 1);
                    return;
                }
                emitted++;
            }
            LOG.info("sync on ''{0}'': emitted {1} CREATE_OR_UPDATE delta(s) with token {2}",
                    alias, emitted, nextToken);
        } catch (JCoException e) {
            throw new ConnectorIOException("Error during sync on alias '" + alias + "' via TRIGGER FM '"
                    + meta.triggerFmName + "': " + e.getMessage(), e);
        }
    }

    /**
     * Re-reads one FM-backed object by its key. Returns null if the READ FM returns no rows for the
     * key (object likely deleted between the trigger and the read).
     */
    private ConnectorObject readOneByObjectKey(FunctionModuleMetadata meta, String alias, String objectKey)
            throws JCoException {
        JCoFunction read = destination.getRepository().getFunction(meta.readFmName);
        if (read == null) {
            throw new ConnectorIOException("READ function module '" + meta.readFmName
                    + "' (alias '" + alias + "') not found in SAP repository");
        }
        boolean serverSideFiltered = meta.readKeyInputParam != null;
        if (serverSideFiltered) {
            read.getImportParameterList().setValue(meta.readKeyInputParam, objectKey);
        }
        read.execute(destination);
        Map<String, Map<String, List<Map<String, String>>>> grouped =
                groupReadFmRowsByObjectKey(meta, read, objectKey, serverSideFiltered);
        Map<String, List<Map<String, String>>> perTable = grouped.get(objectKey);
        if (perTable == null) {
            return null;
        }
        return buildConnectorObjectFromRowGroup(meta, alias, objectKey, perTable);
    }

    private static String concatenateKeyValues(JCoTable row, List<String> keyCols) {
        if (keyCols.size() == 1) {
            String v = row.getString(keyCols.get(0));
            return v == null ? "" : v;
        }
        StringBuilder sb = new StringBuilder();
        for (String col : keyCols) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            String v = row.getString(col);
            sb.append(v == null ? "" : v);
        }
        return sb.toString();
    }

    private void buildAccountObjectClass(SchemaBuilder builder) {
        ObjectClassInfoBuilder objClassBuilder = new ObjectClassInfoBuilder();
        objClassBuilder.setType(configuration.getAccountClassName());

        try {
            String function = "BAPI_USER_GET_DETAIL";
            getSchemaFromBapiFunction(function, READ_WRITE_PARAMETERS, objClassBuilder, false);
            getSchemaFromBapiFunction(function, readOnlyParams, objClassBuilder, true);
        } catch (Exception e) {
            throw new ConnectorIOException("Error when parse user schema from SAP: " + e, e);
        }
        // __NAME__ and __UID__ is default and was renamed to USERNAME in schema if it's needed
        AttributeInfoBuilder uidAib = new AttributeInfoBuilder(Uid.NAME);
        uidAib.setRequired(true);
        if (this.configuration.getUseNativeNames()) {
            uidAib.setNativeName(USERNAME);
        }
        objClassBuilder.addAttributeInfo(uidAib.build());

        AttributeInfoBuilder nameAib = new AttributeInfoBuilder(Name.NAME);
        if (this.configuration.getUseNativeNames()) {
            nameAib.setNativeName(USERNAME);
        }
        objClassBuilder.addAttributeInfo(nameAib.build());

        sapAttributesType.put(USERNAME, "java.lang.String");
        sapAttributesLength.put(USERNAME, 12);

        objClassBuilder.addAttributeInfo(OperationalAttributeInfos.ENABLE);     // enable / disable - ISLOCKED.LOCAL_LOCK
        objClassBuilder.addAttributeInfo(OperationalAttributeInfos.LOCK_OUT);   // unlock - ISLOCKED.WRNG_LOGON
        objClassBuilder.addAttributeInfo(OperationalAttributeInfos.ENABLE_DATE); // LOGONDATA.GLTGV
        objClassBuilder.addAttributeInfo(OperationalAttributeInfos.DISABLE_DATE); //LOGONDATA.GLTGB

        AttributeInfoBuilder passwordAIB = new AttributeInfoBuilder(OperationalAttributes.PASSWORD_NAME, GuardedString.class);
        passwordAIB.setReadable(false); // write only
        passwordAIB.setReturnedByDefault(false);
        objClassBuilder.addAttributeInfo(passwordAIB.build());
        sapAttributesType.put(BAPIPWD, "java.lang.String");
        sapAttributesLength.put(BAPIPWD, 40);

        // tables
        for (String table : configuration.getTableParameterNames()) {
            AttributeInfoBuilder attributeActivityGroup = new AttributeInfoBuilder(table);
            attributeActivityGroup.setMultiValued(true);
            objClassBuilder.addAttributeInfo(attributeActivityGroup.build());
            // id's from tables
            if (TABLETYPE_PARAMETER_KEYS.containsKey(table)) {
                AttributeInfoBuilder attributeActivityGroupIds = new AttributeInfoBuilder(table + SEPARATOR + TABLETYPE_PARAMETER_KEYS.get(table));
                attributeActivityGroupIds.setMultiValued(true);
                objClassBuilder.addAttributeInfo(attributeActivityGroupIds.build());
            }
        }
        // user_login_infos
        if (this.configuration.getAlsoReadLoginInfo()) {
            boolean readOnly = true;
            objClassBuilder.addAttributeInfo(createAttributeInfo(null, USER_LOGIN_INFO + SEPARATOR + "LAST_LOGON_DATE", Long.class, readOnly));
            objClassBuilder.addAttributeInfo(createAttributeInfo(null, USER_LOGIN_INFO + SEPARATOR + "LOCK_STATUS", String.class, readOnly));
            objClassBuilder.addAttributeInfo(createAttributeInfo(null, USER_LOGIN_INFO + SEPARATOR + "PASSWORD_STATUS", String.class, readOnly));
        }

        // Native associations whose source is USER are writable (the existing assignActivityGroups
        // / assignProfiles / generic table-update channels carry them; see executeQuery write path).
        addAssociationAttributes(configuration.getAccountClassName(), objClassBuilder, true);

        builder.defineObjectClass(objClassBuilder.build());
    }

    private void buildTableObjectClasses(SchemaBuilder builder) {
        for (Map.Entry<String, Map<String, Integer>> table : configuration.getTableMetadatas().entrySet()) {
            String alias = table.getKey();
            String tableName = configuration.getTableNames().get(alias);
            Map<String, Integer> columnsMetadata = table.getValue();

            ObjectClassInfoBuilder objClassBuilder = new ObjectClassInfoBuilder();
            objClassBuilder.setType(alias);

            for (Map.Entry<String, Integer> column : columnsMetadata.entrySet()) {
                String columnName = column.getKey();
                AttributeInfoBuilder attributeInfoBuilder = new AttributeInfoBuilder(columnName);
                attributeInfoBuilder.setCreateable(false);
                attributeInfoBuilder.setUpdateable(false);
                objClassBuilder.addAttributeInfo(attributeInfoBuilder.build());
            }

            List<SubTableMetadata> subTables = configuration.getSubTablesMetadata().get(alias);
            if (subTables != null) {
                for (SubTableMetadata subTable : subTables) {
                    AttributeInfoBuilder attributeInfoBuilder = new AttributeInfoBuilder(subTable.getVirtualColumnName());
                    attributeInfoBuilder.setCreateable(false);
                    attributeInfoBuilder.setUpdateable(false);
                    attributeInfoBuilder.setMultiValued(true);
                    objClassBuilder.addAttributeInfo(attributeInfoBuilder.build());
                }
            }

            // Table-backed classes are read-only in v1.
            addAssociationAttributes(alias, objClassBuilder, false);

            builder.defineObjectClass(objClassBuilder.build());
        }
    }

    private void buildReadTableObjectClasses(SchemaBuilder builder) {
        for (String alias : configuration.getTableNames().keySet()) {
            String tableName = configuration.getTableNames().get(alias);
            ObjectClassInfoBuilder objClassBuilder = new ObjectClassInfoBuilder();
            objClassBuilder.setType(alias);

            List<String> ignores = configuration.getTableIgnores().getOrDefault(alias, Collections.emptyList());
            try {
                ReadTableStructure structure = loadTableStructure(tableName);
                for (ReadTableStructure.Field field : structure.getFields()) {
                    if ("MANDT".equals(field.getName()) || ignores.contains(field.getName())) {
                        continue;
                    }
                    AttributeInfoBuilder attributeInfoBuilder = new AttributeInfoBuilder(field.getName());
                    attributeInfoBuilder.setCreateable(false);
                    attributeInfoBuilder.setUpdateable(false);
                    objClassBuilder.addAttributeInfo(attributeInfoBuilder.build());
                }
            } catch (JCoException e) {
                throw new ConnectorIOException("Error reading structure of table " + tableName + " via "
                        + configuration.getTableReadFunction() + ": " + e.getMessage(), e);
            }

            List<SubTableMetadata> subTables = configuration.getSubTablesMetadata().get(alias);
            if (subTables != null) {
                for (SubTableMetadata subTable : subTables) {
                    AttributeInfoBuilder attributeInfoBuilder = new AttributeInfoBuilder(subTable.getVirtualColumnName());
                    attributeInfoBuilder.setCreateable(false);
                    attributeInfoBuilder.setUpdateable(false);
                    attributeInfoBuilder.setMultiValued(true);
                    objClassBuilder.addAttributeInfo(attributeInfoBuilder.build());
                }
            }

            // Table-backed classes are read-only in v1.
            addAssociationAttributes(alias, objClassBuilder, false);

            builder.defineObjectClass(objClassBuilder.build());
        }
    }

    private void buildProfileObjectClass(SchemaBuilder builder) {
        ObjectClassInfoBuilder objClassBuilder = new ObjectClassInfoBuilder();
        objClassBuilder.setType(PROFILE_NAME);

        AttributeInfoBuilder uidAib = new AttributeInfoBuilder(Uid.NAME);
        uidAib.setRequired(true);
        uidAib.setCreateable(false);
        uidAib.setUpdateable(false);
        if (this.configuration.getUseNativeNames()) {
            uidAib.setNativeName(PROFILE_NAME);
        }
        objClassBuilder.addAttributeInfo(uidAib.build());

        AttributeInfoBuilder nameAib = new AttributeInfoBuilder(Name.NAME);
        nameAib.setCreateable(false);
        nameAib.setUpdateable(false);
        if (this.configuration.getUseNativeNames()) {
            nameAib.setNativeName(PROFILE_NAME);
        }
        objClassBuilder.addAttributeInfo(nameAib.build());

        // PROFILE is read-only (the hardcoded BAPI_HELPVALUES_GET source).
        addAssociationAttributes(PROFILE_NAME, objClassBuilder, false);

        builder.defineObjectClass(objClassBuilder.build());
    }

    private List<String> getAllStructureParameters(JCoParameterList epl) {
        List<String> parameters = new LinkedList<String>();
        JCoListMetaData lmd = epl.getListMetaData();
        for (int i = 0; i < lmd.getFieldCount(); i++) {
            if (lmd.isStructure(i)) {
                parameters.add(lmd.getName(i));
            }
        }

        return parameters;
    }

    private void getSchemaFromBapiFunction(String bapiFunction, String[] parameterList, ObjectClassInfoBuilder objClassBuilder, boolean readOnly) throws JCoException, ClassNotFoundException {
        JCoFunction function = destination.getRepository().getFunction(bapiFunction);
        if (function == null)
            throw new RuntimeException(bapiFunction + " not found in SAP.");

        List<String> parameters = null;
        JCoParameterList epl = function.getExportParameterList();
        if (parameterList == null) {
            LOG.ok("reading all structure parameters from ExportParameterList");
            parameters = getAllStructureParameters(epl);
        } else {
            parameters = Arrays.asList(parameterList);
        }

        for (String param : parameters) {
            JCoStructure structure = epl.getStructure(param);
            JCoRecordMetaData rmd = structure.getRecordMetaData();
//            LOG.ok("STRUCTURE for " + param + ":");
            for (int r = 0; r < rmd.getFieldCount(); r++) {
                String name = rmd.getName(r);
                Integer length = rmd.getLength(r);
                String attrName = param + SEPARATOR + name;
                String className = rmd.getClassNameOfField(r);
                Class classs = null;
                try {
                    classs = Class.forName(className);
                } catch (ClassNotFoundException cnfe) {
                    if (!"byte[]".equals(className)) {
                        LOG.warn("Not supported class type: " + attrName + "\t" + length + "\t" + className + "\t" + rmd.getRecordTypeName(r) + "\t" + rmd.getTypeAsString(r) + ", ex: " + cnfe);
                    }
                }
                if (classs != null && FrameworkUtil.isSupportedAttributeType(classs)) {
                    objClassBuilder.addAttributeInfo(createAttributeInfo(param, attrName, classs, readOnly));
                } else if ("java.util.Date".equals(className)) {
                    objClassBuilder.addAttributeInfo(createAttributeInfo(param, attrName, Long.class, readOnly));
                    LOG.ok(className + " simulated as java.lang.Long over connector for: " + attrName);
                } else if ("byte[]".equals(className)) {
                    objClassBuilder.addAttributeInfo(createAttributeInfo(param, attrName, byte[].class, readOnly));
                } else {
                    objClassBuilder.addAttributeInfo(createAttributeInfo(param, attrName, String.class, readOnly));
                    LOG.warn("TODO: implement better support for " + className + ", attribute " + attrName + " if you need it, I'm using java.lang.String");
                }
                this.sapAttributesLength.put(attrName, length);
                this.sapAttributesType.put(attrName, className);

//                LOG.ok(attrName + "\t" + length + "\t" + className + "\t" + rmd.getRecordTypeName(r) + "\t" + rmd.getTypeAsString(r));
            }
        }
    }


    private AttributeInfo createAttributeInfo(String structure, String attrName, Class classs, boolean readOnly) {
        AttributeInfoBuilder attributeInfoBuilder = new AttributeInfoBuilder(attrName, classs);
        if (readOnly) {
            attributeInfoBuilder.setCreateable(false);
            attributeInfoBuilder.setUpdateable(false);
        } else if (contains(CREATE_ONLY_ATTRIBUTES, structure + SEPARATOR + attrName)) {
            attributeInfoBuilder.setCreateable(true);
            attributeInfoBuilder.setUpdateable(false);
        }

        return attributeInfoBuilder.build();
    }

    @Override
    public FilterTranslator<SapFilter> createFilterTranslator(ObjectClass objectClass, OperationOptions operationOptions) {
        if (objectClass.is(configuration.getAccountClassName())) {
            return new SapAccountFilterTranslator();
        }
        else {
            return new SapBasicFilterTranslator();
        }
    }

    @Override
    public void executeQuery(ObjectClass objectClass, SapFilter query, ResultsHandler handler, OperationOptions options) {
        LOG.info("executeQuery: {0}, options: {1}, objectClass: {2}", query, options, objectClass);

        if (objectClass.is(configuration.getAccountClassName())) {

            executeAccountQuery(query, handler, options);

        } else if (objectClass.is(PROFILE_NAME)) {

            executeProfileQuery(query, handler);

        } else {
            String found = null;
            for (String alias : configuration.getTableNames().keySet()) {
                if (objectClass.is(alias)) {
                    found = alias;
                }
            }

            if (found != null) {
                if (configuration.isReadTableMode()) {
                    executeReadTableQuery(found, query, handler);
                } else {
                    executeTableQuery(found, query, handler);
                }
                return;
            }

            for (String alias : functionModuleMetadata.keySet()) {
                if (objectClass.is(alias)) {
                    executeFunctionModuleQuery(alias, query, handler, options);
                    return;
                }
            }

            Set<String> supported = new LinkedHashSet<>();
            supported.addAll(configuration.getTableNames().keySet());
            supported.addAll(functionModuleMetadata.keySet());
            throw new UnsupportedOperationException("Unsupported object class " + objectClass
                    + ", expected one of: " + supported);
        }

    }

    private void executeProfileQuery(SapFilter query, ResultsHandler handler) {
        try {
            // find all or find by key

            JCoFunction function = destination.getRepository().getFunction("BAPI_HELPVALUES_GET");
            if (function == null)
                throw new RuntimeException("BAPI_HELPVALUES_GET not found in SAP.");

            function.getImportParameterList().setValue("OBJNAME", "USER");
            function.getImportParameterList().setValue("METHOD", "ProfilesAssign");
            function.getImportParameterList().setValue("PARAMETER", "Profiles");
            function.getImportParameterList().setValue("FIELD", BAPIPROF);

            function.execute(destination);

            JCoTable entries = function.getTableParameterList().getTable("VALUES_FOR_FIELD");


            entries.firstRow();
            LOG.ok("Number of entries in input: {0}, filter: {1}", entries.getNumRows(), query != null ? query.getBasicByNameEquals() : "(empty)");
            if (entries.getNumRows() > 0) {
                do {
                    String profile = entries.getString("VALUES");

                    if (query != null && query.getBasicByNameEquals() != null && !profile.equalsIgnoreCase(query.getBasicByNameEquals())) {
                        // TODO: case sensitive or not?
                        // not matched, ignore this
                        continue;
                    }

                    ConnectorObjectBuilder builder = new ConnectorObjectBuilder();
                    builder.setUid(profile);
                    builder.setName(profile);

                    ObjectClass objectClass = new ObjectClass(PROFILE_NAME);
                    builder.setObjectClass(objectClass);

                    ConnectorObject build = builder.build();
                    LOG.ok("ConnectorObject: {0}", build);
                    handler.handle(build);
                } while (entries.nextRow());
            }
        } catch (JCoException e) {
            throw new ConnectorIOException(e.getMessage(), e);
        }
    }

    private void executeTableQuery(String alias, SapFilter query, ResultsHandler handler) {
        String tableName = configuration.getTableNames().get(alias);
        int numRows = 0;
        boolean isFindByKey = query != null && query.getBasicByNameEquals() != null;

        try {
            // find all or find by key

            JCoFunction function = destination.getRepository().getFunction("RFC_GET_TABLE_ENTRIES");
            if (function == null)
                throw new RuntimeException("RFC_GET_TABLE_ENTRIES not found in SAP.");

            function.getImportParameterList().setValue("TABLE_NAME", tableName);

            // find by key
            if (isFindByKey) {
                function.getImportParameterList().setValue("GEN_KEY", query.getBasicByNameEquals()); // this search does not use EQUALS operator but rather something similar to startsWith, also see support 9749
                LOG.ok("query by Key: " + query.getBasicByNameEquals() + " on table: " + tableName);
            }
            // else find all
            function.execute(destination);

            JCoTable entries = function.getTableParameterList().getTable("ENTRIES");

            LOG.info("Entries: " + function.getExportParameterList().getValue("NUMBER_OF_ENTRIES"));

            numRows = entries.getNumRows();
            entries.firstRow();

            if (numRows > 0) {
                boolean shouldContinue = true;
                int handledObjects = 0;
                do {
                    String value = entries.getString("WA");
                    int index = 0;

                    ConnectorObjectBuilder builder = new ConnectorObjectBuilder();
                    List<String> keys = new LinkedList<String>();

                    Map<String, String> rootValues = new LinkedHashMap<>();

                    for (Map.Entry<String, Integer> entry : configuration.getTableMetadatas().get(alias).entrySet()) {
                        String column = entry.getKey();
                        Integer length = entry.getValue();

                        int maxIndex = Math.min(index + length, value.length());
                        String columnValue = value.substring(index, maxIndex).trim();

                        rootValues.put(column, columnValue);

                        // ignore columns, what is selected as :IGNORE
                        if (!configuration.getTableIgnores().get(alias).contains(column)) {
                            addAttr(builder, column, columnValue);
                        }
                        if (configuration.getTableKeys().get(alias).contains(column)) {
                            keys.add(columnValue);
                        }

                        index += length;
                    }

                    StringBuilder concatenatedKey = new StringBuilder();
                    for (String key : keys) {
                        if (concatenatedKey.length() != 0) {
                            concatenatedKey.append(":");
                        }
                        concatenatedKey.append(key);
                    }
                    if (StringUtil.isEmpty(concatenatedKey.toString())) {
                        LOG.warn("ignoring empty key: " + concatenatedKey);
                        continue;
                    }

                    if (isFindByKey && !concatenatedKey.toString().equalsIgnoreCase(query.getBasicByNameEquals())) {
                        // If a specific key is searched and the current row is not the searched one, skip the sub-table queries
                        continue;
                    }

                    builder.setUid(concatenatedKey.toString());
                    builder.setName(concatenatedKey.toString());

                    ObjectClass objectClass = new ObjectClass(alias);
                    builder.setObjectClass(objectClass);

                    if (query != null &&
                        query.getInMemoryFilter() != null &&
                        !query.getInMemoryFilter().accept(builder.build())) {
                        // If an in-memory filter is specified, it has to match. Otherwise the current object should not be returned,
                        continue;
                    }

                    if (configuration.getSubTablesMetadata().containsKey(alias)) {
                        for (SubTableMetadata subTables : configuration.getSubTablesMetadata().get(alias)) {
                            try {
                                builder.addAttribute(subTables.getVirtualColumnName(),
                                                     executeTableSubQuery(concatenatedKey.toString(), subTables,
                                                                          rootValues));
                            } catch (JCoException e) {
                                if ("TABLE_EMPTY".equals(e.getKey())) {
                                    // Workaround to handle empty results
                                    builder.addAttribute(subTables.getVirtualColumnName(), new ArrayList<>());
                                } else {
                                    throw new ConnectorIOException(
                                            "Error during sub-table query for " + subTables.getTableName() + ": " +
                                            e.getMessage(), e);
                                }
                            }
                        }
                    }

                    addTableAssociationReferences(alias, builder, rootValues);

                    ConnectorObject build = builder.build();
                    LOG.ok("ConnectorObject: {0}", build);

                    // Only continue the processing, if the caller requests more ConnectorObjects
                    shouldContinue = handler.handle(build);
                    handledObjects++;

                } while (entries.nextRow() && shouldContinue);
                LOG.ok("Finished reading {0} objects of {1} query results", handledObjects, numRows);
            }
        } catch (JCoException e) {
            //there is no other way of checking this
            if("TABLE_EMPTY".equals(e.getKey()))
                return;
            throw new ConnectorIOException(e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // RFC_READ_TABLE / BBP_RFC_READ_TABLE code path (configuration.tableReadFunction != RFC_GET_TABLE_ENTRIES)
    // ---------------------------------------------------------------------------------------------

    private void executeReadTableQuery(String alias, SapFilter query, ResultsHandler handler) {
        String tableName = configuration.getTableNames().get(alias);
        boolean isFindByKey = query != null && query.getBasicByNameEquals() != null;
        try {
            List<String> keyColumns = resolveKeyColumns(alias);
            ReadTableStructure structure = loadTableStructure(tableName);
            List<String> ignores = configuration.getTableIgnores().getOrDefault(alias, Collections.emptyList());

            // output = all columns except MANDT and :IGNORE columns, plus the key columns
            List<String> outputFields = new ArrayList<>();
            for (ReadTableStructure.Field field : structure.getFields()) {
                String name = field.getName();
                if ("MANDT".equals(name) || ignores.contains(name)) {
                    continue;
                }
                outputFields.add(name);
            }
            for (String key : keyColumns) {
                if (!outputFields.contains(key)) {
                    outputFields.add(key);
                }
            }

            // sub-tables join on their MATCH columns and on any <rootAlias>.<field> WHERE references, so
            // make sure those root fields are fetched on the root row
            List<SubTableMetadata> subTables = configuration.getSubTablesMetadata().getOrDefault(alias, Collections.emptyList());
            for (SubTableMetadata subTable : subTables) {
                for (TableColumnDefinition column : subTable.getColumns()) {
                    if (column.getMode() == TableColumnDefinition.Mode.MATCH && !outputFields.contains(column.getColumnName())) {
                        outputFields.add(column.getColumnName());
                    }
                }
                for (String rootField : subTable.getRootFieldReferences()) {
                    if (!outputFields.contains(rootField)) {
                        outputFields.add(rootField);
                    }
                }
            }

            // Native associations whose source is this table-backed alias need their source field
            // and any 'with' clause fields on every row. RFC_READ_TABLE is field-selective, so the
            // outputFields list has to grow to include them - otherwise the row map won't carry the
            // values and addTableAssociationReferences would emit nothing.
            for (AssociationSpec spec : configuration.getAssociationSpecs().values()) {
                if (!alias.equals(spec.getSourceClass())) {
                    continue;
                }
                if (spec.getSourceField().contains(".")) {
                    continue;
                }
                if (!outputFields.contains(spec.getSourceField())) {
                    outputFields.add(spec.getSourceField());
                }
                for (String fld : spec.getWithFields()) {
                    if (!outputFields.contains(fld)) {
                        outputFields.add(fld);
                    }
                }
            }

            String where = buildWhere(alias, keyColumns, query);
            List<Map<String, String>> rows = readTableData(tableName, outputFields, where);

            ObjectClass objectClass = new ObjectClass(alias);
            boolean shouldContinue = true;
            int handledObjects = 0;
            for (Map<String, String> row : rows) {
                if (!shouldContinue) {
                    break;
                }

                StringBuilder concatenatedKey = new StringBuilder();
                for (String key : keyColumns) {
                    if (concatenatedKey.length() != 0) {
                        concatenatedKey.append(":");
                    }
                    concatenatedKey.append(row.getOrDefault(key, ""));
                }
                if (StringUtil.isEmpty(concatenatedKey.toString())) {
                    LOG.warn("ignoring empty key for table {0}", tableName);
                    continue;
                }
                // RFC_READ_TABLE filters exactly, but for composite keys we only filter server-side on a
                // single key column, so re-check the concatenated key here as well.
                if (isFindByKey && !concatenatedKey.toString().equalsIgnoreCase(query.getBasicByNameEquals())) {
                    continue;
                }

                ConnectorObjectBuilder builder = new ConnectorObjectBuilder();
                builder.setObjectClass(objectClass);
                builder.setUid(concatenatedKey.toString());
                builder.setName(concatenatedKey.toString());
                for (Map.Entry<String, String> entry : row.entrySet()) {
                    // columns fetched only for a sub-table join (a MATCH column or a <rootAlias>.<field>
                    // WHERE reference) may be marked :IGNORE; they must not be emitted as attributes -
                    // they are deliberately not part of the schema either.
                    if (ignores.contains(entry.getKey())) {
                        continue;
                    }
                    addAttr(builder, entry.getKey(), entry.getValue());
                }

                if (query != null && query.getInMemoryFilter() != null
                        && !query.getInMemoryFilter().accept(builder.build())) {
                    continue;
                }

                for (SubTableMetadata subTable : subTables) {
                    try {
                        builder.addAttribute(subTable.getVirtualColumnName(), executeReadTableSubQuery(subTable, row));
                    } catch (JCoException e) {
                        if ("TABLE_EMPTY".equals(e.getKey())) {
                            builder.addAttribute(subTable.getVirtualColumnName(), new ArrayList<>());
                        } else {
                            throw new ConnectorIOException(
                                    "Error during sub-table query for " + subTable.getTableName() + ": " + e.getMessage(), e);
                        }
                    }
                }

                addTableAssociationReferences(alias, builder, row);

                ConnectorObject build = builder.build();
                LOG.ok("ConnectorObject: {0}", build);
                shouldContinue = handler.handle(build);
                handledObjects++;
            }
            LOG.ok("Finished reading {0} objects of {1} query results", handledObjects, rows.size());
        } catch (JCoException e) {
            if ("TABLE_EMPTY".equals(e.getKey())) {
                return;
            }
            throw new ConnectorIOException(e.getMessage(), e);
        }
    }

    private JCoFunction getReadTableFunction() throws JCoException {
        String functionName = configuration.getTableReadFunction();
        JCoFunction function = destination.getRepository().getFunction(functionName);
        if (function == null) {
            throw new RuntimeException(functionName + " not found in SAP.");
        }
        return function;
    }

    /** Reads the field layout of a table (all columns) without fetching any data (NO_DATA); cached per instance. */
    private ReadTableStructure loadTableStructure(String tableName) throws JCoException {
        ReadTableStructure cached = tableStructureCache.get(tableName);
        if (cached != null) {
            return cached;
        }
        JCoFunction function = getReadTableFunction();
        function.getImportParameterList().setValue("QUERY_TABLE", tableName);
        function.getImportParameterList().setValue("NO_DATA", "X");
        function.execute(destination);
        ReadTableStructure structure = new ReadTableStructure(function.getTableParameterList().getTable("FIELDS"));
        tableStructureCache.put(tableName, structure);
        return structure;
    }

    /**
     * Reads {@code outputFields} of {@code tableName}, optionally filtered by {@code whereClause}.
     * Prefers the unlimited ET_DATA output and server-side sort when the system supports them, and
     * falls back to the fixed-width DATA work area otherwise. Returns one column-&gt;value map per row.
     */
    private List<Map<String, String>> readTableData(String tableName, List<String> outputFields, String whereClause) throws JCoException {
        JCoFunction function = getReadTableFunction();
        JCoParameterList imports = function.getImportParameterList();
        imports.setValue("QUERY_TABLE", tableName);

        if (imports.getListMetaData().hasField("USE_ET_DATA_4_RETURN")) {
            imports.setValue("USE_ET_DATA_4_RETURN", "X");
        }
        if (imports.getListMetaData().hasField("GET_SORTED")) {
            imports.setValue("GET_SORTED", "X");
        }

        setOptions(function, whereClause);

        JCoTable fieldsIn = function.getTableParameterList().getTable("FIELDS");
        if (outputFields != null) {
            for (String field : outputFields) {
                fieldsIn.appendRow();
                fieldsIn.setValue("FIELDNAME", field);
            }
        }

        function.execute(destination);

        ReadTableStructure structure = new ReadTableStructure(function.getTableParameterList().getTable("FIELDS"));

        boolean useEtData = function.getExportParameterList() != null
                && function.getExportParameterList().getListMetaData().hasField("ET_DATA");
        JCoTable data = useEtData
                ? function.getExportParameterList().getTable("ET_DATA")
                : function.getTableParameterList().getTable("DATA");

        List<Map<String, String>> rows = new ArrayList<>();
        if (data.getNumRows() > 0) {
            data.firstRow();
            do {
                Map<String, String> row = new LinkedHashMap<>();
                if (useEtData) {
                    // ET_DATA: one record per row in field LINE, columns separated by 0x1E (record separator)
                    String raw = data.getString("LINE");
                    String[] values = raw.split("\\x1E", -1);
                    List<ReadTableStructure.Field> fields = structure.getFields();
                    for (int i = 0; i < fields.size(); i++) {
                        row.put(fields.get(i).getName(), i < values.length ? values[i].trim() : "");
                    }
                } else {
                    // legacy DATA: fixed-width image in field WA, sliced by the returned FIELDS offset/length
                    String raw = data.getString("WA");
                    for (ReadTableStructure.Field field : structure.getFields()) {
                        int start = Math.min(field.getOffset(), raw.length());
                        int end = Math.min(field.getOffset() + field.getLength(), raw.length());
                        row.put(field.getName(), raw.substring(start, end).trim());
                    }
                }
                rows.add(row);
            } while (data.nextRow());
        }
        return rows;
    }

    private void setOptions(JCoFunction function, String whereClause) {
        if (StringUtil.isBlank(whereClause)) {
            return;
        }
        JCoTable options = function.getTableParameterList().getTable("OPTIONS");
        // OPTIONS.TEXT is CHAR72. Two stages, to stay close to the long-proven behaviour:
        //   1) break at AND/OR boundaries (AND/OR must be upper case), as before - each logical
        //      sub-expression keeps its own row, which is what worked reliably in practice;
        //   2) only a segment that is STILL longer than 72 characters is hard-wrapped, splitting on
        //      whitespace OUTSIDE quoted literals so no field name, operator or (possibly space-
        //      containing) quoted value is cut across a row boundary.
        for (String segment : whereClause.replaceAll("[\\r\\n]+", " ").split("(?<=\\s(AND|OR)\\s)")) {
            if (segment.trim().isEmpty()) {
                continue;
            }
            if (segment.length() <= 72) {
                options.appendRow();
                options.setValue("TEXT", segment);
            } else {
                appendWrapped(options, segment);
            }
        }
    }

    /**
     * Appends {@code text} onto one or more &lt;=72-character OPTIONS rows, splitting only on whitespace
     * that is OUTSIDE single-quoted literals (via {@link #splitOutsideQuotes}) so no token or
     * space-containing quoted value is cut across a row boundary. A single token longer than 72
     * characters cannot be represented and is emitted on its own row (SAP then reports the error).
     */
    private void appendWrapped(JCoTable options, String text) {
        StringBuilder line = new StringBuilder();
        for (String token : splitOutsideQuotes(text)) {
            if (line.length() == 0) {
                line.append(token);
            } else if (line.length() + 1 + token.length() <= 72) {
                line.append(' ').append(token);
            } else {
                options.appendRow();
                options.setValue("TEXT", line.toString());
                line.setLength(0);
                line.append(token);
            }
        }
        if (line.length() > 0) {
            options.appendRow();
            options.setValue("TEXT", line.toString());
        }
    }

    /**
     * Splits {@code where} on whitespace, but treats text inside single quotes as opaque so a quoted
     * value containing spaces (or an SQL {@code ''} escape) stays in one token. Used to wrap the WHERE
     * into the 72-character OPTIONS rows without ever cutting a token in half.
     */
    private static List<String> splitOutsideQuotes(String where) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < where.length(); i++) {
            char c = where.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote; // an '' escape toggles twice -> net inside, which is correct
                current.append(c);
            } else if (Character.isWhitespace(c) && !inQuote) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private String buildWhere(String alias, List<String> keyColumns, SapFilter query) {
        String configWhere = configuration.getTableWhere().get(alias);
        String filterWhere = null;
        if (query != null && query.getBasicByNameEquals() != null && keyColumns.size() == 1) {
            filterWhere = keyColumns.get(0) + " = '" + query.getBasicByNameEquals().replace("'", "''") + "'";
        }
        if (StringUtil.isBlank(configWhere)) {
            return filterWhere;
        }
        if (filterWhere == null) {
            return configWhere;
        }
        return "( " + configWhere + " ) AND ( " + filterWhere + " )";
    }

    /** Key columns: a {@code :KEY} override from the configuration, else the DDIC primary key (MANDT dropped). Cached per instance. */
    private List<String> resolveKeyColumns(String alias) throws JCoException {
        List<String> cached = tableKeyCache.get(alias);
        if (cached != null) {
            return cached;
        }
        List<String> override = configuration.getTableKeys().get(alias);
        if (override != null && !override.isEmpty()) {
            tableKeyCache.put(alias, override);
            return override;
        }
        String tableName = configuration.getTableNames().get(alias);
        List<String> ddicKeys = readDdicKeys(tableName);
        if (ddicKeys.isEmpty()) {
            throw new ConfigurationException("Cannot determine key columns for table " + tableName
                    + " from DDIC (DD03L). Please mark a key column with :KEY in the 'tables' configuration.");
        }
        tableKeyCache.put(alias, ddicKeys);
        return ddicKeys;
    }

    private List<String> readDdicKeys(String tableName) throws JCoException {
        String where = "TABNAME = '" + tableName + "' AND KEYFLAG = 'X' AND AS4LOCAL = 'A'";
        List<Map<String, String>> rows = readTableData("DD03L", Arrays.asList("FIELDNAME", "POSITION"), where);
        rows.sort(Comparator.comparingInt(r -> parseIntSafe(r.get("POSITION"))));
        List<String> keys = new ArrayList<>();
        for (Map<String, String> row : rows) {
            String fieldName = row.get("FIELDNAME");
            if (fieldName == null || fieldName.isEmpty() || "MANDT".equals(fieldName)) {
                continue;
            }
            if (!keys.contains(fieldName)) {
                keys.add(fieldName);
            }
        }
        return keys;
    }

    private static int parseIntSafe(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    /**
     * RFC_READ_TABLE sub-query: for a single root row, fetch the related rows of {@code metadata.getTableName()}.
     * MATCH columns become a WHERE join on the root row's value, ("value") filter constants and the optional
     * trailing WHERE are ANDed on, and the OUTPUT columns are read back and formatted (XML/TSV) - one value per row.
     */
    private List<String> executeReadTableSubQuery(SubTableMetadata metadata, Map<String, String> rootValues) throws JCoException {
        List<String> conditions = new ArrayList<>();
        List<String> outputFields = new ArrayList<>();
        for (TableColumnDefinition column : metadata.getColumns()) {
            if (column.getMode() == TableColumnDefinition.Mode.MATCH) {
                conditions.add(equalsCondition(column.getColumnName(), rootValues.getOrDefault(column.getColumnName(), "")));
            } else if (column.getMode() == TableColumnDefinition.Mode.OUTPUT) {
                outputFields.add(column.getColumnName());
            }
            if (column.getFilterConstant() != null) {
                conditions.add(equalsCondition(column.getColumnName(), column.getFilterConstant()));
            }
        }
        String resolvedWhere = metadata.resolveWhere(rootValues);
        if (!StringUtil.isBlank(resolvedWhere)) {
            conditions.add("( " + resolvedWhere + " )");
        }
        String where = String.join(" AND ", conditions);

        List<Map<String, String>> rows = readTableData(metadata.getTableName(), outputFields, where);

        List<String> values = new ArrayList<>();
        for (Map<String, String> row : rows) {
            Map<String, String> outputs = new LinkedHashMap<>();
            for (TableColumnDefinition column : metadata.getColumns()) {
                if (column.getMode() == TableColumnDefinition.Mode.OUTPUT) {
                    outputs.put(column.getColumnName(), row.getOrDefault(column.getColumnName(), ""));
                }
            }
            values.add(formatSubRow(metadata.getFormat(), outputs));
        }
        return values;
    }

    private static String equalsCondition(String column, String value) {
        return column + " = '" + value.replace("'", "''") + "'";
    }

    /** Formats one sub-table result row (its OUTPUT columns, in config order) as XML or TSV. */
    private String formatSubRow(SubTableMetadata.Format format, Map<String, String> outputs) {
        if (format == SubTableMetadata.Format.XML) {
            try (StringWriter writer = new StringWriter()) {
                if (xmlTransformer == null) {
                    xmlTransformer = TransformerFactory.newInstance().newTransformer();
                }
                Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
                Element root = document.createElement("item");
                document.appendChild(root);
                for (Map.Entry<String, String> entry : outputs.entrySet()) {
                    Element item = document.createElement(entry.getKey());
                    item.appendChild(document.createTextNode(entry.getValue()));
                    root.appendChild(item);
                }
                xmlTransformer.transform(new DOMSource(document), new StreamResult(writer));
                return writer.toString();
            } catch (TransformerException | ParserConfigurationException | IOException e) {
                throw new ConnectorIOException("Could not format row as XML: " + e.getMessage(), e);
            }
        }
        // TSV
        StringBuilder row = new StringBuilder();
        for (String value : outputs.values()) {
            if (row.length() != 0) {
                row.append("\t");
            }
            row.append(value);
        }
        return row.toString();
    }

    private List<String> executeTableSubQuery(String queryKey, SubTableMetadata metadata, Map<String, String> rootValues) throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("RFC_GET_TABLE_ENTRIES");
        if (function == null) {
            throw new RuntimeException("RFC_GET_TABLE_ENTRIES not found in SAP.");
        }

        // this search does not use EQUALS operator but rather something similar to startsWith, also see support 9749
        function.getImportParameterList().setValue("TABLE_NAME", metadata.getTableName());
        function.getImportParameterList().setValue("GEN_KEY", queryKey);
        LOG.ok("sub-query by key: " + queryKey + " on table: " + metadata.getTableName());

        function.execute(destination);

        JCoTable entries = function.getTableParameterList().getTable("ENTRIES");
        LOG.info("Entries: " + function.getExportParameterList().getValue("NUMBER_OF_ENTRIES"));

        int numRows = entries.getNumRows();
        entries.firstRow();
        List<String> values = new ArrayList<>();

        if (numRows > 0) {
            do {
                String value = entries.getString("WA");

                Map<String, String> columnValues = new LinkedHashMap<>();
                boolean matches = true;

                for (TableColumnDefinition column : metadata.getColumns()) {
                    int minIndex = Math.min(column.getOffset(), value.length());
                    int maxIndex = Math.min(column.getOffset() + column.getLength(), value.length());
                    String columnValue = value.substring(minIndex, maxIndex).trim();

                    if (column.getFilterConstant() != null && !column.getFilterConstant().equals(columnValue)) {
                        matches = false;
                    }
                    if (column.getMode() == TableColumnDefinition.Mode.OUTPUT) {
                        columnValues.put(column.getColumnName(), columnValue);
                    } else if(column.getMode() == TableColumnDefinition.Mode.MATCH) {
                        if (!rootValues.getOrDefault(column.getColumnName(), "").equals(columnValue)) {
                            matches = false;
                        }
                    }
                }

                if (!matches) {
                    // There might be rows, that should not be included.
                    // The reason for possibility is the query method (similar to startsWith see support 9749).
                    // If one object has a key that is the prefix of another object's key, both results would be included.
                    // Example:
                    //   Role 1: ROLE_DEVELOPER
                    //   Role 2: ROLE_DEVELOPER_READ
                    // Searching in any table for "ROLE_DEVELOPER" will also return all rows that belong to "ROLE_DEVELOPER_READ"
                    continue;
                }

                values.add(formatSubRow(metadata.getFormat(), columnValues));

            } while (entries.nextRow());
        }

        return values;
    }

    private void executeAccountQuery(SapFilter query, ResultsHandler handler, OperationOptions options) {
        try {
            // find by NAME (or UID - same as name)
            if (query != null && query.byNameEquals() != null) {

                JCoFunction function = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                function.getImportParameterList().setValue(USERNAME, query.byNameEquals());
                executeFunction(function);

                JCoFunction userLoginInfoFunc = runUserLoginInfoFunction(query.byNameEquals());

                ConnectorObject connectorObject = convertUserToConnectorObject(function, userLoginInfoFunc);
                handler.handle(connectorObject);

            } // find by name contains
            else if (query != null && query.byNameContains() != null) {
                JCoFunction function = destination.getRepository().getFunction("BAPI_USER_GETLIST");
                JCoTable exp = function.getTableParameterList().getTable("SELECTION_EXP");
                exp.appendRow();
                exp.setValue("PARAMETER", USERNAME);
                exp.setValue("OPTION", "CP");
                exp.setValue("LOW", query.byNameContains());

                executeFunction(function);

                JCoTable userList = function.getTableParameterList().getTable("USERLIST");
                LOG.info("Number of users to read details: " + userList.getNumRows());
                int count = 0;
                if (userList.getNumRows() > 0) {
                    do {
                        if (++count % 10 == 0) {
                            LOG.ok("processing " + count + "/" + userList.getNumRows());
                        }
                        JCoFunction functionDetail = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                        functionDetail.getImportParameterList().setValue(USERNAME, userList.getString(USERNAME));

                        executeFunction(functionDetail);

                        JCoFunction userLoginInfoFunc = runUserLoginInfoFunction(userList.getString(USERNAME));

                        ConnectorObject connectorObject = convertUserToConnectorObject(functionDetail, userLoginInfoFunc);
                        boolean finish = !handler.handle(connectorObject);
                        if (finish)
                            break;

                    } while (userList.nextRow());
                }

                // find all or advanced filtering
            } else {
                JCoFunction function = destination.getRepository().getFunction("BAPI_USER_GETLIST");

                final Integer pageSize = options == null ? null : options.getPageSize(); // 0 = return all
                if (pageSize != null && pageSize > 0) {
                    // Paged Search
                    final Integer pagedResultsOffset =
                            null != options.getPagedResultsOffset() ? Math.max(0, options
                                    .getPagedResultsOffset()) : 0;
                    function.getImportParameterList().setValue("MAX_ROWS", pagedResultsOffset + pageSize);
                    
                    prepareFilters(function, addBaseToAccountQuery(baseAccountQuery, query));
                    LOG.ok("SELECTION_EXP: " + function.getTableParameterList().getTable("SELECTION_EXP").toXML());
                    executeFunction(function);
                    JCoTable userList = function.getTableParameterList().getTable("USERLIST");
                    LOG.info("Number of users to read details: " + pageSize + ", offset: " + pagedResultsOffset + ", returned from SAP: " + userList.getNumRows());

                    int index = 0;
                    int handled = 0;
                    if (userList.getNumRows() > 0) {
                        do {
                            if (pagedResultsOffset > index) {
                                index++;
                                continue;
                            }

                            if (handled >= pageSize) {
                                break;
                            }

                            if (handled % 10 == 0) {
                                LOG.ok("processing " + handled + "/" + pageSize);
                            }

                            JCoFunction functionDetail = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                            functionDetail.getImportParameterList().setValue(USERNAME, userList.getString(USERNAME));

                            executeFunction(functionDetail);

                            JCoFunction userLoginInfoFunc = runUserLoginInfoFunction(userList.getString(USERNAME));

                            ConnectorObject connectorObject = convertUserToConnectorObject(functionDetail, userLoginInfoFunc);
                            if (handler.handle(connectorObject)) {
                                handled++;
                            } else {
                                LOG.ok("finishing read");
                                break;
                            }
                        } while (userList.nextRow());
                    }

                } else {
                    // not paged search
                    prepareFilters(function, addBaseToAccountQuery(baseAccountQuery, query));
                    LOG.ok("SELECTION_EXP: " + function.getTableParameterList().getTable("SELECTION_EXP").toXML());
                    executeFunction(function);
                    JCoTable userList = function.getTableParameterList().getTable("USERLIST");
                    LOG.info("Number of users to read details: " + userList.getNumRows());
                    int count = 0;
                    if (userList.getNumRows() > 0) {
                        do {
                            if (++count % 10 == 0) {
                                LOG.ok("processing " + count + "/" + userList.getNumRows());
                            }
                            JCoFunction functionDetail = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                            functionDetail.getImportParameterList().setValue(USERNAME, userList.getString(USERNAME));

                            executeFunction(functionDetail);

                            JCoFunction userLoginInfoFunc = runUserLoginInfoFunction(userList.getString(USERNAME));

                            ConnectorObject connectorObject = convertUserToConnectorObject(functionDetail, userLoginInfoFunc);
                            boolean finish = !handler.handle(connectorObject);
                            if (finish) {
                                LOG.ok("finishing read");
                                break;
                            }

                        } while (userList.nextRow());
                    }
                }
            }

        } catch (ConnectorException e) {
            // known exceptions - don't change exception type
            throw e;
        } catch (Exception e) {
            // not known exceptions, change it to ConnectorIOException to show error message in midPoint
            throw new ConnectorIOException(e.getMessage(), e);
        }
    }
    
    private SapFilter addBaseToAccountQuery(SapFilter baseQuery, SapFilter accountQuery) {
    	if (accountQuery == null) {
    		return baseQuery;
    	} else if(baseQuery == null) {
    		return accountQuery;
    	} else {
    		if(SapFilter.LOGICAL_AND.equals(accountQuery.getLogicalOperation())) {
    			// add the baseQuery as one more expression to filter
    			// if added as a new binary AND operation only, SAP complains 
    			// '01615 - Logical operation and arity are only supported in the first line'
    			List<SapFilter> andExpressions = new ArrayList<>();
    			andExpressions.add(baseQuery);
    			andExpressions.addAll(accountQuery.getExpressions());
    			
    			// do not mess with the original value
    			SapFilter result = new SapFilter();
    			result.setField(accountQuery.getField());
    			result.setParameter(accountQuery.getParameter());
    			result.setLogicalOperation(accountQuery.getLogicalOperation());
    			result.setOption(accountQuery.getOption());

    			result.setExpressions(andExpressions);
    			
    			return result;
    		} else {
    			// this may only work for account query which is not a logical OR already
    			// but my client does not support OR queries to test
    			// may lead to '01615 - Logical operation and arity are only supported in the first line' error
        		SapFilter result = new SapFilter();
        		result.setLogicalOperation(SapFilter.LOGICAL_AND);
        		result.setArity(2);
        		result.setExpressions(Arrays.asList(baseQuery, accountQuery));
        		
        		return result;
    		}
    	}
    }

    private void prepareFilters(JCoFunction function, SapFilter query) {

        if (query == null) {
            return; // empty filter
        }

        JCoTable exp = function.getTableParameterList().getTable("SELECTION_EXP");
        exp.appendRow();

        if (query.getLogicalOperation() != null) {
            exp.setValue("LOGOP", query.getLogicalOperation());
            exp.setValue("ARITY", query.getArity());

            for (SapFilter expr : query.getExpressions()) {
                prepareFilters(function, expr);
            }
        }
        else {
            exp.setValue("PARAMETER", query.getParameter());
            exp.setValue("OPTION", query.getOption());
            if (query.getField() != null) {
                exp.setValue("FIELD", query.getField());
            }
            exp.setValue("LOW", query.getValue());
        }
    }

    private JCoFunction runUserLoginInfoFunction(String userName) throws JCoException {
        if (!this.configuration.getAlsoReadLoginInfo()) {
            return null;
        }

        JCoFunction function = destination.getRepository().getFunction("SUSR_GET_ADMIN_USER_LOGIN_INFO");
        function.getImportParameterList().setValue("USERID", userName);

        executeFunction(function);

        return function;
    }

    private List<String> executeFunction(JCoFunction function) throws JCoException {
        function.execute(destination);

        return parseReturnMessages(function);
    }

    private void getDataFromBapiFunction(JCoFunction function, String[] parameterList, ConnectorObjectBuilder builder) throws JCoException {
        List<String> parameters = null;
        JCoParameterList epl = function.getExportParameterList();
        if (parameterList == null) {
            LOG.ok("reading all structure parameters from ExportParameterList");
            parameters = getAllStructureParameters(epl);
        } else {
            parameters = Arrays.asList(parameterList);
        }

        for (String param : parameters) {
            JCoStructure structure = epl.getStructure(param);
            JCoRecordMetaData rmd = structure.getRecordMetaData();
//            LOG.ok("reading data from STRUCTURE"+param);
            for (int r = 0; r < rmd.getFieldCount(); r++) {
                String name = rmd.getName(r);
                String className = rmd.getClassNameOfField(r);
                String attrName = param + SEPARATOR + name;
                boolean initialized = structure.isInitialized(name);
                if (initialized) // maybe not null? (not :()
                {
                    if ("java.lang.String".equals(className)) {
                        addAttr(builder, attrName, structure.getString(name));
                    } else if ("java.util.Date".equals(className)) {
                        addAttr(builder, attrName, structure.getDate(name));
                    } else if ("java.math.BigDecimal".equals(className)) {
                        addAttr(builder, attrName, structure.getBigDecimal(name));
                    } else if ("byte[]".equals(className)) {
                        addAttr(builder, attrName, structure.getByteArray(name));
                    } else {
                        addAttr(builder, attrName, structure.getString(name));
                        LOG.warn("TODO: implement better className: " + className + " for attribute: " + attrName);
                    }
                }
            }
        }
    }
    
    /**
     * For every {@link AssociationSpec} whose source is the given table-backed alias, looks up the
     * spec's {@code sourceField} (a single column name for table sources, since the source row IS
     * the object) in the just-read row and emits one {@code ConnectorObjectReference}. The optional
     * {@code with} fields are pulled from the same row and added alongside the identifier on the
     * {@link ConnectorObjectIdentification}, so per-row association metadata flows as ConnId 1.6
     * attributes-on-association values.
     *
     * <p>Specs whose {@code sourceField} contains a dot are for USER ({@code <table>.<keyField>})
     * or for FM-backed sources ({@code <outputTable>.<field>}) and are handled elsewhere; they are
     * skipped here.
     */
    private void addTableAssociationReferences(String classAlias, ConnectorObjectBuilder builder,
            Map<String, String> rowValues) {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        for (AssociationSpec spec : specs.values()) {
            if (!classAlias.equals(spec.getSourceClass())) {
                continue;
            }
            if (spec.getSourceField().contains(".")) {
                continue;
            }
            String keyValue = rowValues.get(spec.getSourceField());
            if (keyValue == null || keyValue.isEmpty()) {
                continue;
            }
            Set<Attribute> attrs = new LinkedHashSet<>();
            attrs.add(new Name(keyValue));
            for (String fld : spec.getWithFields()) {
                String v = rowValues.get(fld);
                if (v != null && !v.isEmpty()) {
                    attrs.add(AttributeBuilder.build(fld, v));
                }
            }
            ConnectorObjectIdentification id = new ConnectorObjectIdentification(
                    new ObjectClass(spec.getTargetClass()), attrs);
            builder.addAttribute(AttributeBuilder.build(spec.getName(),
                    Collections.singletonList(new ConnectorObjectReference(id))));
        }
    }

    /**
     * For every {@link AssociationSpec} whose source is the USER class, looks up the corresponding
     * BAPI_USER_GET_DETAIL table parameter (from the spec's source field, parsed as
     * {@code <tableName>.<keyField>}) and emits one {@code ConnectorObjectReference} per non-empty
     * key row. Each reference identifies the target by {@code Name=<keyValue>}; any fields declared
     * in the spec's {@code with} clause are pulled from the same row and added alongside the
     * identifier on the {@link ConnectorObjectIdentification}, so midPoint receives the
     * per-membership metadata (e.g. FROM_DAT/TO_DAT on ACTGROUPS) as ConnId 1.6
     * attributes-on-association values.
     *
     * <p>Honours {@code hideIndirectActivitygroups} when the source field references
     * {@code ACTIVITYGROUPS}, mirroring the legacy attribute's filtering.
     */
    /**
     * Pre-processes an inbound USER attribute set on {@code create}/{@code update} so any native
     * {@code <cfg:associations>} attributes (whose values are ConnId 1.6 {@code ConnectorObjectReference}s)
     * are translated into the legacy multi-valued string attributes the existing
     * {@code assignActivityGroups} / {@code assignProfiles} / generic table-update channels consume.
     *
     * <p>For each {@link AssociationSpec} whose source is USER and whose forward {@code <NAME>}
     * appears in {@code attributes}, each {@code ConnectorObjectReference} value is unwrapped:
     * the target identifier ({@link Name}) becomes the legacy key column value, and any
     * {@code with}-clause fields present on the embedded {@link ConnectorObjectIdentification}
     * are emitted alongside the key in an XML envelope the legacy {@link Item} parser understands.
     * The translated values are merged into the corresponding legacy attribute (e.g. ACTIVITYGROUPS)
     * - existing legacy values are preserved and the merged list is fed to the BAPI.
     *
     * <p>The original native attribute is removed from the returned set so the legacy
     * {@code Table(attributes, "ACTIVITYGROUPS")} constructor only sees the synthesised values.
     * Re-emits an empty legacy attribute when the inbound native attribute is empty, so the
     * legacy code path's "update flag" trips and the BAPI clears the assignment.
     */
    static Set<Attribute> translateAssociationAttributesToLegacy(Set<Attribute> attributes,
            Map<String, AssociationSpec> specs) {
        if (specs == null || specs.isEmpty() || attributes == null || attributes.isEmpty()) {
            return attributes;
        }
        // legacy table name -> list of String values (bare key or <?xml?><item>...) to merge
        Map<String, List<String>> synthesised = new LinkedHashMap<>();
        Set<String> consumedNativeNames = new LinkedHashSet<>();

        for (AssociationSpec spec : specs.values()) {
            if (!"USER".equalsIgnoreCase(spec.getSourceClass())) {
                continue;
            }
            int dot = spec.getSourceField().indexOf('.');
            if (dot < 0) {
                continue;
            }
            String legacyTable = spec.getSourceField().substring(0, dot);
            String keyField = spec.getSourceField().substring(dot + 1);
            Attribute nativeAttr = AttributeUtil.find(spec.getName(), attributes);
            if (nativeAttr == null) {
                continue;
            }
            consumedNativeNames.add(spec.getName());
            List<String> translated = synthesised.computeIfAbsent(legacyTable, k -> new ArrayList<>());
            List<Object> values = nativeAttr.getValue();
            if (values == null) {
                continue; // empty list creates empty legacy attr -> clears assignment
            }
            for (Object val : values) {
                String legacyItem = translateReferenceToLegacyItem(val, spec, keyField);
                if (legacyItem != null) {
                    translated.add(legacyItem);
                }
            }
        }

        if (consumedNativeNames.isEmpty()) {
            return attributes;
        }

        // Rebuild the attribute set: drop the native attrs, merge synthesised values into the
        // matching legacy attrs (or add a new one if the legacy attr wasn't present).
        Set<Attribute> result = new LinkedHashSet<>();
        Set<String> mergedLegacy = new LinkedHashSet<>();
        for (Attribute a : attributes) {
            if (consumedNativeNames.contains(a.getName())) {
                continue;
            }
            if (synthesised.containsKey(a.getName())) {
                List<Object> merged = new ArrayList<>();
                if (a.getValue() != null) {
                    merged.addAll(a.getValue());
                }
                merged.addAll(synthesised.get(a.getName()));
                result.add(AttributeBuilder.build(a.getName(), merged));
                mergedLegacy.add(a.getName());
            } else {
                result.add(a);
            }
        }
        for (Map.Entry<String, List<String>> entry : synthesised.entrySet()) {
            if (!mergedLegacy.contains(entry.getKey())) {
                result.add(AttributeBuilder.build(entry.getKey(),
                        new ArrayList<Object>(entry.getValue())));
            }
        }
        LOG.ok("translated association attrs ({0}) into legacy ones ({1}); rewrote attribute set",
                consumedNativeNames, synthesised.keySet());
        return result;
    }

    /**
     * Translates one inbound {@link ConnectorObjectReference} value into the String representation
     * the legacy {@link Item} parser consumes: either a bare key (when no {@code with} clause was
     * declared) or an {@code <?xml?><item>...</item>} envelope listing the key + each {@code with}
     * field. Returns {@code null} for non-reference values or when the target identifier is missing.
     */
    private static String translateReferenceToLegacyItem(Object val, AssociationSpec spec, String keyField) {
        if (!(val instanceof ConnectorObjectReference)) {
            return null;
        }
        ConnectorObjectReference ref = (ConnectorObjectReference) val;
        BaseConnectorObject embedded = ref.getValue();
        if (embedded == null) {
            return null;
        }
        Attribute nameAttr = AttributeUtil.find(Name.NAME, embedded.getAttributes());
        String keyValue = nameAttr == null ? null : AttributeUtil.getStringValue(nameAttr);
        if (keyValue == null || keyValue.isEmpty()) {
            return null;
        }
        if (spec.getWithFields().isEmpty()) {
            // The legacy Item parser treats a bare string as the canonical key of the table (e.g.
            // AGR_NAME for ACTIVITYGROUPS). The user's spec key field is expected to match.
            return keyValue;
        }
        StringBuilder xml = new StringBuilder(128);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><item>");
        appendXmlElement(xml, keyField, keyValue);
        for (String fld : spec.getWithFields()) {
            Attribute fldAttr = AttributeUtil.find(fld, embedded.getAttributes());
            if (fldAttr == null || fldAttr.getValue() == null || fldAttr.getValue().isEmpty()) {
                continue;
            }
            String fldValue = AttributeUtil.getStringValue(fldAttr);
            if (fldValue != null && !fldValue.isEmpty()) {
                appendXmlElement(xml, fld, fldValue);
            }
        }
        xml.append("</item>");
        return xml.toString();
    }

    private static void appendXmlElement(StringBuilder sb, String tag, String text) {
        sb.append('<').append(tag).append('>').append(escapeXml(text)).append("</").append(tag).append('>');
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private void addUserAssociationReferences(JCoFunction function, ConnectorObjectBuilder builder) {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        for (AssociationSpec spec : specs.values()) {
            if (!"USER".equalsIgnoreCase(spec.getSourceClass())) {
                continue;
            }
            int dot = spec.getSourceField().indexOf('.');
            if (dot < 0) {
                LOG.warn("association ''{0}'': source field ''{1}'' on USER has no '.<keyField>' suffix; skipping",
                        spec.getName(), spec.getSourceField());
                continue;
            }
            String tableName = spec.getSourceField().substring(0, dot);
            String keyField = spec.getSourceField().substring(dot + 1);
            JCoTable jcoTable = function.getTableParameterList().getTable(tableName);
            if (jcoTable == null || jcoTable.getNumRows() == 0) {
                continue;
            }
            boolean hideIndirect = ACTIVITYGROUPS.equals(tableName)
                    && configuration.getHideIndirectActivitygroups();
            List<ConnectorObjectReference> refs = new ArrayList<>();
            jcoTable.firstRow();
            do {
                if (hideIndirect) {
                    String orgFlag = jcoTable.getString("ORG_FLAG");
                    if (StringUtil.isNotBlank(orgFlag)) {
                        continue;
                    }
                }
                String keyValue = jcoTable.getString(keyField);
                if (keyValue == null || keyValue.isEmpty()) {
                    continue;
                }
                Set<Attribute> attrs = new LinkedHashSet<>();
                attrs.add(new Name(keyValue));
                for (String fld : spec.getWithFields()) {
                    String fldValue = jcoTable.getString(fld);
                    if (fldValue != null && !fldValue.isEmpty()) {
                        attrs.add(AttributeBuilder.build(fld, fldValue));
                    }
                }
                ConnectorObjectIdentification id = new ConnectorObjectIdentification(
                        new ObjectClass(spec.getTargetClass()), attrs);
                refs.add(new ConnectorObjectReference(id));
            } while (jcoTable.nextRow());
            if (!refs.isEmpty()) {
                builder.addAttribute(AttributeBuilder.build(spec.getName(), refs));
            }
        }
    }

    private ConnectorObject convertUserToConnectorObject(JCoFunction function, JCoFunction userLoginInfoFunc) throws JCoException, TransformerException, ParserConfigurationException {
        String userName = function.getImportParameterList().getString(USERNAME);

        ConnectorObjectBuilder builder = new ConnectorObjectBuilder();
        builder.setObjectClass(new ObjectClass(configuration.getAccountClassName()));
        builder.setUid(userName);
        builder.setName(userName);

        getDataFromBapiFunction(function, READ_WRITE_PARAMETERS, builder);
        getDataFromBapiFunction(function, readOnlyParams, builder);

        JCoStructure islocked = function.getExportParameterList().getStructure("ISLOCKED");
        boolean considerGlobalLock = configuration.getConsiderGlobalLock();
        Boolean enabled = isAccountEnabled(islocked, considerGlobalLock); 
        
        addAttr(builder, OperationalAttributes.ENABLE_NAME, enabled);
        // we don't have BAPI method to unlock only this
        Boolean lock_out = "L".equals(islocked.getString("WRNG_LOGON")); // U - unlocked, L - locked
        addAttr(builder, OperationalAttributes.LOCK_OUT_NAME, lock_out);

        JCoStructure logonData = function.getExportParameterList().getStructure("LOGONDATA");
        Date gltgv = logonData.getDate(GLTGV);
        addAttr(builder, OperationalAttributes.ENABLE_DATE_NAME, gltgv == null ? null : gltgv.getTime());
        Date gltgb = logonData.getDate(GLTGB);
        addAttr(builder, OperationalAttributes.DISABLE_DATE_NAME, gltgb == null ? null : gltgb.getTime());

        // tables and his id's
        for (String tableName : configuration.getTableParameterNames()) {
            Table table = new Table(function.getTableParameterList().getTable(tableName));
            if(configuration.getHideIndirectActivitygroups() && ACTIVITYGROUPS.equals(tableName)){
                table.getValues().removeIf(entry -> StringUtil.isNotBlank(entry.getByAttribute("ORG_FLAG")));
            }
            builder.addAttribute(AttributeBuilder.build(tableName, table.getXmls()));
            if (TABLETYPE_PARAMETER_KEYS.containsKey(tableName)) {
                String attribute = TABLETYPE_PARAMETER_KEYS.get(tableName);
                builder.addAttribute(AttributeBuilder.build(tableName + SEPARATOR + TABLETYPE_PARAMETER_KEYS.get(tableName), table.getIds(attribute)));
            }
        }

        // Native associations: walk every <cfg:associations> entry whose source is USER and emit
        // one ConnectorObjectReference per row of the matching BAPI_USER_GET_DETAIL table parameter.
        // Coexists with the legacy XML/key attributes above when the association name doesn't collide.
        addUserAssociationReferences(function, builder);

        if (userLoginInfoFunc != null) {
            JCoParameterList epl = userLoginInfoFunc.getExportParameterList();

            Date lastLogonDate = epl.getDate("LAST_LOGON_DATE");
            addAttr(builder, USER_LOGIN_INFO + SEPARATOR + "LAST_LOGON_DATE", lastLogonDate == null ? null : lastLogonDate.getTime());
            addAttr(builder, USER_LOGIN_INFO + SEPARATOR + "LOCK_STATUS", epl.getString("LOCK_STATUS"));
            addAttr(builder, USER_LOGIN_INFO + SEPARATOR + "PASSWORD_STATUS", epl.getString("PASSWORD_STATUS"));
        }

        ConnectorObject connectorObject = builder.build();

        LOG.ok("convertUserToConnectorObject, user: {0}, connectorObject: {1}",
                userName, connectorObject);

        return connectorObject;
    }

	private boolean isAccountEnabled(JCoStructure islocked, boolean considerGlobalLock) {
		// U - unlocked, L - locked
		return "U".equals(islocked.getString(LOCAL_LOCK)) && 
        		( ! considerGlobalLock || "U".equals(islocked.getString(GLOBAL_LOCK)));
	}

    public List<String> parseReturnMessages(JCoFunction function) {

        JCoParameterList tpl = function.getTableParameterList();

        if (tpl == null)
            return null;

        JCoTable returnList = tpl.getTable("RETURN");
        boolean error = false;
        boolean warning = false;
        List<String> ret = new LinkedList<String>();
        List<String> softErrCodes = Arrays.asList(this.configuration.getNonFatalErrorCodes());

        returnList.firstRow();
        if (returnList.getNumRows() > 0) {
            do {
                String message = returnList.getString("MESSAGE");
                String type = returnList.getString("TYPE");
                String number = returnList.getString("NUMBER");

                if ("E".equals(type)) {
                    error = true;
                    if ("224".equals(number)) { // User XXX already exists , alternative is BAPI_USER_EXISTENCE_CHECK function
                        throw new AlreadyExistsException(message + ", RETURN: " + returnList.toXML());
                    }
                    if ("124".equals(number)) { // User XXX does not exist
                        throw new UnknownUidException(message + ", RETURN: " + returnList.toXML());
                    }
                    if ("187".equals(number)) { // Password is not long enough (minimum length: 8 characters)
                        throw handlePasswordException (new InvalidPasswordException(message + ", RETURN: " + returnList.toXML()));
                    }
                    if ("290".equals(number)) { // Please enter an initial password
                        throw handlePasswordException (new InvalidPasswordException(message + ", RETURN: " + returnList.toXML()));
                    }

                    // check if return code is considered as soft schema error by the connector configuration:
                    if (softErrCodes.stream().anyMatch(err -> err.equals(number))) {
                        throw new InvalidAttributeValueException(message + ", RETURN: " + returnList.toXML());
                    }

                } else if ("W".equals(type)) {
                    warning = true;
                }
                ret.add(type + ":" + number + ":" + message);
            } while (returnList.nextRow());
        }

        if (error) {
            throw new ConnectorException(ret + ", XML representation: \n" + tpl.toXML());
        } else if (warning) {
            if (configuration != null && configuration.getFailWhenWarning()) {
                throw new ConnectorException(ret + ", XML representation: \n" + tpl.toXML());
            } else {
                LOG.warn("SAP returns warning, but was ignored (failWhenWarning != true) : " + ret);
            }
        }

        LOG.ok("Return messages: " + ret + " for function: " + function.getName());
        return ret;
    }

    private <T> void addAttr(ConnectorObjectBuilder builder, String attrName, T attrVal) {
        // null value or "" (empty string) we don't return
        boolean isNull = false;
        if (attrVal == null) {
            isNull = true;
        } else if (attrVal instanceof String && StringUtil.isEmpty((String) attrVal)) {
            isNull = true;
        }

        if (!isNull) {
            if (attrVal instanceof Date) {
                builder.addAttribute(attrName, ((Date) attrVal).getTime());
            } else if (attrVal instanceof byte[]) {
                builder.addAttribute(attrName, ((byte[]) attrVal));
            } else {
                builder.addAttribute(attrName, attrVal);
            }
        }
    }


    @Override
    public Uid create(ObjectClass objectClass, Set<Attribute> attributes, OperationOptions options) {
        if (objectClass.is(configuration.getAccountClassName())) {    // __ACCOUNT__
            boolean needRollback = false;
            try {
                if (configuration.getUseTransaction()) {
                    JCoContext.begin(destination);
                }

                Uid uid = createUser(attributes);

                if (configuration.getUseTransaction()) {
                    transactionCommit();
                }

                return uid;

            } catch (ConnectorException ce) {
                if (configuration.getUseTransaction()) {
                    needRollback = true;
                }
                throw ce; // handled in framework
            } catch (Exception e) {
                if (configuration.getUseTransaction()) {
                    needRollback = true;
                }
                // need to recreate
                throw new ConnectorIOException(e.getMessage(), e);
            } finally {
                if (configuration.getUseTransaction()) {
                    try {
                        if (needRollback) {
                            transactionRollback();
                        }
                    } catch (JCoException e) {
                        LOG.warn(e, e.toString());
                    }
                    try {
                        JCoContext.end(destination);
                    } catch (JCoException e) {
                        LOG.warn(e, e.toString());
                    }
                }
            }
        } else {
            throw new UnsupportedOperationException("Unsupported object class " + objectClass);
        }
    }

    private Uid createUser(Set<Attribute> attributes) throws JCoException, ClassNotFoundException,
            TransformerException {
        LOG.info("createUser attributes: {0}", attributes);

        // Native <cfg:associations> attrs land here as ConnectorObjectReference values; translate
        // them into the legacy multi-valued string shape the assignActivityGroups / assignProfiles /
        // generic table-update channels already know how to consume.
        attributes = translateAssociationAttributesToLegacy(attributes, configuration.getAssociationSpecs());

        JCoFunction function = destination.getRepository().getFunction("BAPI_USER_CREATE1");
        if (function == null)
            throw new RuntimeException("BAPI_USER_CREATE1 not found in SAP.");

        String userName = getStringAttr(attributes, Name.NAME, sapAttributesLength.get(USERNAME));

        function.getImportParameterList().setValue(USERNAME, userName);
        // Alternative logon name for the user. This can be used in some logon scenarios instead of the SAP user name.
//        function.getImportParameterList().getStructure("ALIAS").setValue("USERALIAS",userName);

        // set custom attributes
        setUserCustomAttributes(attributes, function.getImportParameterList(), false);

        // set other attributes
        setGenericAttributes(attributes, function.getImportParameterList(), false);

        // set table type attributes
        setTableTypeAttributes(attributes, function.getTableParameterList(), function.getImportParameterList(), false);

        // handle password & execute create user
        handlePassword(function, attributes, userName, false, true);

        String savedUserName = function.getImportParameterList().getString(USERNAME);
        LOG.info("Saved UserName: {0}, importParameterList: {1}, importParameterList: {2}", savedUserName, function.getImportParameterList().toXML(), function.getTableParameterList().toXML());

        // assign ACTIVITYGROUPS if needed
        assignActivityGroups(attributes, userName);

        // assign PROFILES if needed
        assignProfiles(attributes, userName);

        // enable/disable/unlock user
        handleActivation(attributes, userName);

        return new Uid(savedUserName);
    }

    private boolean handlePassword(JCoFunction function, Set<Attribute> attributes, String userName, boolean updateUser, boolean updateNeeded) throws JCoException {
        String passwordAttribute = OperationalAttributeInfos.PASSWORD.getName();
        final StringBuilder pwd = new StringBuilder();
        GuardedString password = getAttr(attributes, passwordAttribute, GuardedString.class, null);
        // we need to set password
        if (password != null) {
            // unencrypt password
            password.access(new GuardedString.Accessor() {
                @Override
                public void access(char[] chars) {
                    pwd.append(new String(chars));
                }
            });

            // check password max length
            if (configuration.getFailWhenTruncating() && pwd.toString().length() > sapAttributesLength.get(BAPIPWD)) {
                throw handlePasswordException(new InvalidPasswordException("Attribute " + passwordAttribute + " with value XXXX (secured) is longer then maximum length in SAP " + sapAttributesLength.get(passwordAttribute + ", failWhenTruncating=enabled")));
            }

            // validate password in SAP
            validatePassword(pwd.toString());

            // if we set two times the same password, SAP forbid to set the same password for second time - password policy
            // so we first check if new password is not already set to SAP and if yes, we can ignore password update
            if (updateUser && isPasswordAlreadySet(userName, pwd.toString())) {
                // execute create or update user if needed
                if (updateNeeded) {
                    executeFunction(function);
                }
                // password was NOT updated
                return false;
            }

            // we really need to set new password
            if (!configuration.getChangePasswordAtNextLogon()) {
                // if we need unexpired password, we must first set temp password
                // (I need old password, but old password I don't have, so I change old password to tempPwd)
                String tempPwd = generateTempPassword();
                JCoStructure passwordStructure = function.getImportParameterList().getStructure("PASSWORD");
                passwordStructure.setValue(BAPIPWD, tempPwd.toString());
                if (updateUser) {
                    JCoStructure passwordStructureX = function.getImportParameterList().getStructure("PASSWORDX");
                    passwordStructureX.setValue(BAPIPWD, SELECT);
                }
                // execute create or update user
                executeFunction(function);

                // and in next step, temp password we change to needed password
                JCoFunction changePassFunction = destination.getRepository().getFunction("SUSR_USER_CHANGE_PASSWORD_RFC");
                if (changePassFunction == null)
                    throw new RuntimeException("SUSR_USER_CHANGE_PASSWORD_RFC not found in SAP.");

                changePassFunction.getImportParameterList().setValue("BNAME", userName);
                changePassFunction.getImportParameterList().setValue("PASSWORD", tempPwd);
                changePassFunction.getImportParameterList().setValue("NEW_PASSWORD", pwd.toString());

                try {
                    executeFunction(changePassFunction);
                } catch (JCoException e) {
                    LOG.error("can't change password: " + e, e);
                    if (e.getGroup() == 126 && "193".equalsIgnoreCase(e.getMessageNumber())) {
                        throw handlePasswordException(new PasswordExpiredException("Choose a password that is different from your last & passwords for user " + userName + ": " + e, e));
                    } else if (e.getGroup() == 126 && "190".equalsIgnoreCase(e.getMessageNumber())) {
                        LOG.warn("User " + userName + " is locked after too many failed logins, try to unlocking");
                        // try unlock user
                        JCoFunction functionUnlock = destination.getRepository().getFunction("BAPI_USER_UNLOCK");
                        if (functionUnlock == null)
                            throw new RuntimeException("BAPI_USER_UNLOCK not found in SAP.");

                        functionUnlock.getImportParameterList().setValue(USERNAME, userName);

                        try {
                            executeFunction(functionUnlock);
                            // execute change password again
                            executeFunction(changePassFunction);
                        } catch (JCoException eu) {
                            throw new PermissionDeniedException("Password is not yet changeable remotely, please unlock user " + userName + " manually in GUI: " + e, e);
                        }
                    }
                }
                LOG.ok("User " + userName + " don't need to change his password on next login.");
            } else {
                // set password - need change it at next logon
                JCoStructure passwordStructure = function.getImportParameterList().getStructure("PASSWORD");
                passwordStructure.setValue(BAPIPWD, pwd.toString());
                if (updateUser) {
                    JCoStructure passwordStructureX = function.getImportParameterList().getStructure("PASSWORDX");
                    passwordStructureX.setValue(BAPIPWD, SELECT);
                }
                // execute create or update user
                executeFunction(function);
                LOG.ok("User " + userName + " need to change his password on next login.");
            }

            // hack for Information message: Number of failed password login attempts: 1 (see long text)
            isPasswordAlreadySet(userName, pwd.toString());

            // password was updated;
            return true;
        }
        // we don't need to change password
        else {
            // execute create or update user if needed
            if (updateNeeded) {
                executeFunction(function);
            }
            // password was NOT updated;
            return false;
        }
    }

    private void transactionCommit() throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("BAPI_TRANSACTION_COMMIT");
        if (function == null)
            throw new RuntimeException("BAPI_TRANSACTION_COMMIT not found in SAP.");

        function.getImportParameterList().setValue("WAIT", SELECT);

        executeFunction(function);
    }

    private void transactionRollback() throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("BAPI_TRANSACTION_ROLLBACK");
        if (function == null)
            throw new RuntimeException("BAPI_TRANSACTION_ROLLBACK not found in SAP.");

        executeFunction(function);
    }

    private boolean setUserCustomAttributes(Set<Attribute> attributes, JCoParameterList importParameterList, boolean select) {
        boolean updateNeeded = false;

        Long enableDate = getAttr(attributes, OperationalAttributes.ENABLE_DATE_NAME, Long.class, null);
        Long disableDate = getAttr(attributes, OperationalAttributes.DISABLE_DATE_NAME, Long.class, null);
        if (enableDate != null || disableDate != null) {
            JCoStructure logonStructure = importParameterList.getStructure("LOGONDATA");
            if (enableDate != null) {
                logonStructure.setValue(GLTGV, SAP_DF.format(new Date(enableDate)));
                if (select) {
                    JCoStructure logonStructureX = importParameterList.getStructure("LOGONDATAX");
                    logonStructureX.setValue(GLTGV, SELECT);
                    updateNeeded = true;
                }
            }
            if (disableDate != null) {
                logonStructure.setValue(GLTGB, SAP_DF.format(new Date(disableDate)));
                if (select) {
                    JCoStructure logonStructureX = importParameterList.getStructure("LOGONDATAX");
                    logonStructureX.setValue(GLTGB, SELECT);
                    updateNeeded = true;
                }
            }
        }

        return updateNeeded;
    }

    private boolean setGenericAttributes(Set<Attribute> attributes, JCoParameterList importParameterList, boolean select) throws ClassNotFoundException {
        boolean updateNeeded = false;

        for (Attribute attribute : attributes) {
            String name = attribute.getName();
            if (!name.contains(SEPARATOR) || name.startsWith("__") || !sapAttributesType.containsKey(name)) { // for examle __PASSWORD__, or tables
                //LOG.ok("attribute managed elsewhere: {0}", attribute);
                continue; // not structure attribute, managed manually
            }

            String[] splittedName = name.split("\\" + SEPARATOR);
            String structureName = splittedName[0];
            String structureNameX = splittedName[0] + "X";
            String attributeName = splittedName[1];
            Integer length = sapAttributesLength.get(name);
            String classs = sapAttributesType.get(name);
            Class type = Class.forName(classs);
            Object value = getAttr(attributes, name, type, length);
            //LOG.ok("structureName: {0}, attributeName: {1}, length: {2}, className: {3}, value: {4}", structureName, attributeName, length, classs, value);
            JCoStructure structure = importParameterList.getStructure(structureName);
            structure.setValue(attributeName, value);
            if (select) {
                if ("UCLASSX".equals(structureNameX)) {
                    attributeName = "UCLASS"; // not standard attribute :(
                } else if ("ALIASX".equals(structureNameX)) {
                    attributeName = "BAPIALIAS"; // not standard attribute :(
                }
                LOG.ok("structureNameX: {0}, attributeName: {1}, length: {2}, className: {3}, value: {4}", structureNameX, attributeName, length, classs, SELECT);
                JCoStructure structureX = importParameterList.getStructure(structureNameX);
                if (!contains(CREATE_ONLY_ATTRIBUTES, structureName + SEPARATOR + attributeName)) {
                    structureX.setValue(attributeName, SELECT);
                    updateNeeded = true;
                } else {
                    LOG.warn("Attribute " + attributeName + " in structure " + structureNameX + " is only Creatable (not Updateable), ignoring changing it to " + value);
                }
            }
        }

        return updateNeeded;
    }


    private boolean setTableTypeAttributes(Set<Attribute> attributes, JCoParameterList tableParameterList, JCoParameterList importParameterList, boolean select) throws ClassNotFoundException {
        boolean updateNeeded = false;

        for (Attribute attribute : attributes) {
            String attributeName = attribute.getName();
            boolean notUpdateableTable = true;
            for (String enabledTables : configuration.getTableParameterNames()) {
                // profile and activitygroups are changed over special BAPI methods
                if (attributeName.startsWith(enabledTables) && !attributeName.startsWith(PROFILES) && !attributeName.startsWith(ACTIVITYGROUPS)) {
                    notUpdateableTable = false;
                }
            }
            if (notUpdateableTable) {
                //LOG.ok("not a table attribute : {0}", attribute);
                continue; // not updateable table attribute, managed elsewhere
            }
            // shortlink in Table
            if (attributeName.equals(GROUPS_USERGROUP)) {
                attributeName = GROUPS;
            }

            Table table = null;
            try {
                table = new Table(attributes, attributeName);
            } catch (Exception e) {
                throw new InvalidAttributeValueException("Not parsable " + attributeName + " in attributes " + attributes + ", " + e, e);
            }
            // get table
            JCoTable jCoTable = tableParameterList.getTable(attributeName);
            // put values
            if (table != null && table.size() > 0) {
                //some tables need to set change flag
                JCoStructure structureX = null;
                if (select && TABLES_WITH_CHANGE_FLAG.contains(attributeName)) {
                    String selectAttributeName = attributeName + SELECT;
                    if (attributeName.equals("PARAMETER1")) { // same as PARAMETER
                        selectAttributeName = "PARAMETERX";
                    }
                    structureX = importParameterList.getStructure(selectAttributeName);
                }

                for (Item item : table.getValues()) {
                    jCoTable.appendRow();
                    updateNeeded = true;
                    for (String key : item.getValues().keySet()) {
                        // set values
                        jCoTable.setValue(key, item.getValues().get(key));
                        // set change flags at least one
                        if (structureX != null) {
                            structureX.setValue(key, SELECT);
                        }
                    }
                }
                updateNeeded = true;
            }

            // if we need delete and we need set change fla
            if (table != null && table.isUpdate() && table.size() == 0 && select && TABLES_WITH_CHANGE_FLAG.contains(attributeName)) {
                String selectAttributeName = attributeName + SELECT;
                if (attributeName.equals("PARAMETER1")) { // same as PARAMETER
                    selectAttributeName = "PARAMETERX";
                }

                JCoStructure structureX = importParameterList.getStructure(selectAttributeName);
                JCoFieldIterator fieldIterator = structureX.getFieldIterator();
                while (fieldIterator.hasNextField()) {
                    JCoField field = fieldIterator.nextField();
                    structureX.setValue(field.getName(), SELECT);
                }
                updateNeeded = true;
            }

            // communication data-s has his custom change flag in "ADDCOMX"
            if (table != null && table.isUpdate() && select && COMMUNICATION_DATA_TABLES_WITH_CHANGE_FLAG.contains(attributeName)) {
                // attribute ADDTEL in ADDCOMX is as ADTEL (only single D)
                String shortFieldName = attributeName.replaceFirst("ADD", "AD");
                importParameterList.getStructure("ADDCOMX").setValue(shortFieldName, SELECT);
                updateNeeded = true;
            }
        }

        return updateNeeded;
    }

    private boolean contains(String[] datas, String value) {
        for (String data : datas) {
            if (data.equalsIgnoreCase(value)) {
                return true;
            }
        }

        return false;
    }

    private String getStringAttr(Set<Attribute> attributes, String attrName, Integer length) throws InvalidAttributeValueException {
        return getAttr(attributes, attrName, String.class, length);
    }

    private <T> T getAttr(Set<Attribute> attributes, String attrName, Class<T> type, Integer length) throws InvalidAttributeValueException {
        return getAttr(attributes, attrName, type, null, length);
    }

    public <T> T getAttr(Set<Attribute> attributes, String attrName, Class<T> type, T defaultVal, Integer length) throws InvalidAttributeValueException {
        for (Attribute attr : attributes) {
            if (attrName.equals(attr.getName())) {
                List<Object> vals = attr.getValue();
                if (vals == null || vals.isEmpty()) {
                    // set empty value
                    return null;
                }
                if (vals.size() == 1) {
                    Object val = vals.get(0);
                    if (val == null) {
                        // set empty value
                        return null;
                    } else if (type.isAssignableFrom(val.getClass())) {
                        return checkLength((T) val, length, attrName);
                    }
                    throw new InvalidAttributeValueException("Unsupported type " + val.getClass() + " for attribute " + attrName);
                }
                throw new InvalidAttributeValueException("More than one value for attribute " + attrName);
            }
        }
        // set default value when attrName not in changed attributes
        return defaultVal;
    }

    private <T> T checkLength(T val, Integer length, String attrName) {
        if (val == null || length == null) {
            return val;
        } else if (val instanceof String) {
            String stringVal = (String) val;
            if (configuration.getFailWhenTruncating() && stringVal.length() > length) {
                throw new InvalidAttributeValueException("Attribute " + attrName + " with value " + val + " is longer then maximal length in SAP " + length + ", failWhenTruncating=enabled");
            }
        } else {
            LOG.warn("TODO: implement truncation check for type: " + val.getClass() + ", val: " + val + ", length: " + length + ", attribute: " + attrName);
        }

        return val;
    }


    @Override
    public void delete(ObjectClass objectClass, Uid uid, OperationOptions operationOptions) {
        if (objectClass.is(configuration.getAccountClassName())) {
            try {
                LOG.info("delete user, Uid: {0}", uid);

                JCoFunction function = destination.getRepository().getFunction("BAPI_USER_DELETE");
                function.getImportParameterList().setValue(USERNAME, uid.getUidValue());
                executeFunction(function);

            } catch (JCoException e) {
                throw new ConnectorIOException(e.getMessage(), e);
            }
        } else {
            throw new UnsupportedOperationException("Unsupported object class " + objectClass);
        }
    }

    @Override
    public Uid update(ObjectClass objectClass, Uid uid, Set<Attribute> attributes, OperationOptions operationOptions) {
        if (objectClass.is(configuration.getAccountClassName())) {
            boolean needRollback = false;
            try {
                if (configuration.getUseTransaction()) {
                    JCoContext.begin(destination);
                }

                Uid retUid = updateUser(uid, attributes);

                if (configuration.getUseTransaction()) {
                    transactionCommit();
                }

                return retUid;

            } catch (ConnectorException ce) {
                if (configuration.getUseTransaction()) {
                    needRollback = true;
                }
                throw ce; // handled in framework
            } catch (Exception e) {
                if (configuration.getUseTransaction()) {
                    needRollback = true;
                }
                // need to recreate
                throw new ConnectorIOException(e.getMessage(), e);
            } finally {
                if (configuration.getUseTransaction()) {
                    try {
                        if (needRollback) {
                            transactionRollback();
                        }
                    } catch (JCoException e) {
                        LOG.warn(e, e.toString());
                    }
                    try {
                        JCoContext.end(destination);
                    } catch (JCoException e) {
                        LOG.warn(e, e.toString());
                    }
                }
            }
        } else {
            throw new UnsupportedOperationException("Unsupported object class " + objectClass);
        }
    }

    private Uid updateUser(Uid uid, Set<Attribute> attributes)
            throws JCoException, ClassNotFoundException, TransformerException {
        LOG.info("updateUser {0} attributes: {1}", uid, attributes);

        // Same translation as createUser - inbound native references become legacy multi-valued
        // strings before any downstream code runs.
        attributes = translateAssociationAttributesToLegacy(attributes, configuration.getAssociationSpecs());

        JCoFunction function = destination.getRepository().getFunction("BAPI_USER_CHANGE");
        if (function == null)
            throw new RuntimeException("BAPI_USER_CHANGE not found in SAP.");

        String userName = uid.getUidValue();

        String newUserName = getStringAttr(attributes, Name.NAME, sapAttributesLength.get(USERNAME));

        if (!StringUtil.isEmpty(newUserName) && !userName.equalsIgnoreCase(newUserName)) {
            throw new PermissionDeniedException("SAP don't support RENAME user from '" + userName + "' to '" + newUserName + "'");
        }

        function.getImportParameterList().setValue(USERNAME, userName);
        // Alternative logon name for the user. This can be used in some logon scenarios instead of the SAP user name.
//        function.getImportParameterList().getStructure("ALIAS").setValue("USERALIAS",userName);

        // set custom attributes
        boolean updateNeededCustom = setUserCustomAttributes(attributes, function.getImportParameterList(), true);

        // set other attributes
        boolean updateNeededGeneric = setGenericAttributes(attributes, function.getImportParameterList(), true);

        // set table type attributes
        boolean updateNeededTable = setTableTypeAttributes(attributes, function.getTableParameterList(), function.getImportParameterList(), true);

        // handle password & execute update user if needed
        boolean updateNeededPassword = handlePassword(function, attributes, userName, true, updateNeededCustom || updateNeededGeneric || updateNeededTable);

        String changedUserName = function.getImportParameterList().getString(USERNAME);
        LOG.info("Changed? {0}, UserName: {1}, importParameterList: {2}, tableParameterList: {3}", (updateNeededCustom || updateNeededGeneric || updateNeededTable || updateNeededPassword), changedUserName, function.getImportParameterList().toXML(), function.getTableParameterList().toXML());

        // assign ACTIVITYGROUPS if needed
        assignActivityGroups(attributes, userName);

        // assign PROFILES if needed
        assignProfiles(attributes, userName);

        // enable/disable/unlock user
        handleActivation(attributes, userName);

        return new Uid(changedUserName);
    }

    private void handleActivation(Set<Attribute> attributes, String userName) throws JCoException {
        Boolean lockOut = getAttr(attributes, OperationalAttributes.LOCK_OUT_NAME, Boolean.class, null);
        Boolean enable = getAttr(attributes, OperationalAttributes.ENABLE_NAME, Boolean.class, null);
        if (lockOut != null) {
            // locking is not supported
            if (lockOut) {
                throw new PermissionDeniedException("LOCK_OUT is " + lockOut + ", supported is only unlock operation (false)");
            }
            // unlocking is supported
            // unlock account after logon locked by incorrect logon attempts
            if (enable != null && enable) {
                // user is unlocked when we run BAPI_USER_UNLOCK to enable it later
                LOG.ok("lockoutStatus is set to: " + lockOut + ", enable: " + enable + ", unlocking account over enable operation");
            } else if (enable != null && !enable) {
                // user will be disabled, but we need to unlock also, we enable it now, and later disable it
                LOG.ok("lockoutStatus is set to: " + lockOut + ", enable: " + enable + ", enabling user to unlock his account and disable it");
                enableOrDisableUser(true, userName);
            } else if (enable == null) {
                // we need to read administrative status, enable account to unlock it and if old status was disabled, disable it
                JCoFunction function = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                function.getImportParameterList().setValue(USERNAME, userName);
                executeFunction(function);

                boolean considerGlobalLock = configuration.getConsiderGlobalLock();
                JCoStructure islocked = function.getExportParameterList().getStructure("ISLOCKED");
                Boolean enabledBefore = isAccountEnabled(islocked, considerGlobalLock);

                LOG.ok("lockoutStatus is set to: " + lockOut + ", enable: " + enable + ", readed administrative status from SAP: " + enabledBefore + ", unlocking acount and setting the same result");
                enableOrDisableUser(true, userName);

                if (!enabledBefore) {
                    enableOrDisableUser(false, userName);
                }
            }
        }

        if (enable != null) {
            enableOrDisableUser(enable, userName);
        }
    }

    private void enableOrDisableUser(boolean enable, String userName) throws JCoException {
        String functionName = enable ? "BAPI_USER_UNLOCK" : "BAPI_USER_LOCK";
        JCoFunction functionLock = destination.getRepository().getFunction(functionName);
        if (functionLock == null)
            throw new RuntimeException(functionName + " not found in SAP.");

        functionLock.getImportParameterList().setValue(USERNAME, userName);
        executeFunction(functionLock);
    }

    private void assignActivityGroups(Set<Attribute> attributes, String userName)
            throws JCoException, TransformerException {

        Table activityGroups = null;
        try {
            activityGroups = new Table(attributes, ACTIVITYGROUPS);
        } catch (Exception e) {
            throw new InvalidAttributeValueException("Not parsable ACTIVITYGROUPS in attributes " + attributes + ", " + e, e);
        }

        if (!activityGroups.isUpdate()) {
            return;
        }

        //load current activitygroups from sap to avoid resetting roles if merge config is enabled
        Optional<Table> tableOldActivitygroups = Optional.empty();
        if(configuration.getMergeAgrNameWithExistingAcitivitygroupsValue() == Boolean.TRUE){
            JCoFunction functionDetail = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
            if (functionDetail == null)
                throw new RuntimeException("BAPI_USER_GET_DETAIL not found in SAP.");

            functionDetail.getImportParameterList().setValue(USERNAME, userName);
            executeFunction(functionDetail);
            tableOldActivitygroups = Optional.of(new Table(functionDetail.getTableParameterList().getTable(ACTIVITYGROUPS)));
        }

        JCoFunction functionAssign = destination.getRepository().getFunction("BAPI_USER_ACTGROUPS_ASSIGN");
        if (functionAssign == null)
            throw new RuntimeException("BAPI_USER_ACTGROUPS_ASSIGN not found in SAP.");

        functionAssign.getImportParameterList().setValue(USERNAME, userName);
        JCoTable activityGroupsTable = functionAssign.getTableParameterList().getTable(ACTIVITYGROUPS);

        if (activityGroups.size() > 0) {
            for (Item newItem : activityGroups.getValues()) {
                Optional<Item> matchingOldValue = tableOldActivitygroups.map(Table::getValues)
                                                                        .orElse(Collections.emptyList())
                                                                        .stream()
                                                                        .filter(item -> Objects.equals(
                                                                                newItem.getByAttribute(AGR_NAME),
                                                                                item.getByAttribute(AGR_NAME)))
                                                                        .findFirst();
                activityGroupsTable.appendRow();
                activityGroupsTable.setValue(AGR_NAME, newItem.getByAttribute(AGR_NAME));
                String fromDat = applyDeltaToItemAttribute(newItem, matchingOldValue, "FROM_DAT");
                if (fromDat != null) {
                    activityGroupsTable.setValue("FROM_DAT", fromDat);
                }
                String toDat = applyDeltaToItemAttribute(newItem, matchingOldValue,"TO_DAT");
                if (toDat != null) {
                    activityGroupsTable.setValue("TO_DAT", toDat);
                }
                String argText = applyDeltaToItemAttribute(newItem, matchingOldValue,"AGR_TEXT");
                if (argText != null) {
                    activityGroupsTable.setValue("AGR_TEXT", argText);
                }
                String orgFlag = applyDeltaToItemAttribute(newItem, matchingOldValue,"ORG_FLAG");
                if (orgFlag != null) {
                    activityGroupsTable.setValue("ORG_FLAG", orgFlag);
                }
            }
        }

        executeFunction(functionAssign);
        LOG.info("ACTGROUPS_ASSIGN modify {0}, TPL: {1}", activityGroups.isUpdate(), functionAssign.getTableParameterList().toXML());
    }
    private String applyDeltaToItemAttribute(Item newItem,Optional<Item> oldItem, String attributeName){
        //if the item is an xml string it can provide all the values
        //if not we need to rely on the old value to avoid an overwrite of the old values.
        if(newItem.isXml()){
            return newItem.getByAttribute(attributeName);
        } else {
            return oldItem.map(item -> item.getByAttribute(attributeName)).orElse(null);
        }
    }

    private void assignProfiles(Set<Attribute> attributes, String userName) throws JCoException {
        Table profiles = null;
        try {
            profiles = new Table(attributes, PROFILES);
        } catch (Exception e) {
            throw new InvalidAttributeValueException("Not parsable PROFILES in attributes " + attributes + ", " + e, e);
        }
        JCoFunction functionAssign = destination.getRepository().getFunction("BAPI_USER_PROFILES_ASSIGN");
        if (functionAssign == null)
            throw new RuntimeException("BAPI_USER_PROFILES_ASSIGN not found in SAP.");

        functionAssign.getImportParameterList().setValue(USERNAME, userName);
        JCoTable profilesTable = functionAssign.getTableParameterList().getTable(PROFILES);

        if (profiles != null && profiles.size() > 0) {
            for (Item ag : profiles.getValues()) {
                profilesTable.appendRow();
                profilesTable.setValue(BAPIPROF, ag.getByAttribute(BAPIPROF));
                String bapipText = ag.getByAttribute("BAPIPTEXT");
                if (bapipText != null) {
                    profilesTable.setValue("BAPIPTEXT", bapipText);
                }
                String bapiType = ag.getByAttribute("BAPITYPE");
                if (bapiType != null) {
                    profilesTable.setValue("BAPITYPE", bapiType);
                }
                String bapiAktps = ag.getByAttribute("BAPIAKTPS");
                if (bapiAktps != null) {
                    profilesTable.setValue("BAPIAKTPS", bapiAktps);
                }
            }
        }

        if (profiles.isUpdate()) {
            executeFunction(functionAssign);
        }
        LOG.info("PROFILES_ASSIGN modify {0}, TPL: {1}", profiles.isUpdate(), functionAssign.getTableParameterList().toXML());
    }

    @Override
    public void sync(ObjectClass objectClass, SyncToken syncToken, SyncResultsHandler syncResultsHandler, OperationOptions operationOptions) {
        if (objectClass.is(configuration.getAccountClassName())) {    // __ACCOUNT__
            try {
                syncUser(syncToken, syncResultsHandler, operationOptions);
            } catch (Exception e) {
                throw new ConnectorIOException(e.getMessage(), e);
            }
            return;
        }
        for (String alias : functionModuleMetadata.keySet()) {
            if (objectClass.is(alias)) {
                executeFunctionModuleSync(alias, syncToken, syncResultsHandler);
                return;
            }
        }
        throw new UnsupportedOperationException("Unsupported object class " + objectClass);
    }

    private void syncUser(SyncToken token, SyncResultsHandler handler, OperationOptions options) throws JCoException, ParseException, TransformerException, ParserConfigurationException {
        LOG.info("syncUser, token: {0}, options: {1}", token, options);
        Date fromToken = null;
        if (token != null) {
            Object fromTokenValue = token.getValue();
            if (fromTokenValue instanceof Long) {
                fromToken = new Date((Long) fromTokenValue);
            } else {
                LOG.warn("Synchronization token is not long, ignoring");
            }
        }

        JCoFunction function = destination.getRepository().getFunction("BAPI_USER_GETLIST");
        if (function == null)
            throw new RuntimeException("BAPI_USER_GETLIST not found in SAP.");

        // Use SELECTION_RANGE (ranges semantics: rows on different fields are AND-combined) so we can add a
        // MODTIME bound without the LOGOP machinery that SELECTION_EXP requires for multiple rows.
        JCoTable range = function.getTableParameterList().getTable("SELECTION_RANGE");
        range.appendRow();
        range.setValue("PARAMETER", "LASTMODIFIED");
        range.setValue("FIELD", "MODDATE");
        range.setValue("SIGN", "I");
        range.setValue("OPTION", "GE");
        range.setValue("LOW", SAP_DATS.format(fromToken)); // internal DATS format yyyyMMdd

        // Narrow server-side by time as well, but only when the token date is the current SAP server day:
        // MODDATE and MODTIME cannot be OR-combined, and a MODTIME floor applied across multiple days would
        // wrongly drop users changed on a later day at an earlier time of day. The per-user
        // lastModification.after(fromToken) check below remains the exact filter.
        Date serverNow = getServerTime();
        if (serverNow != null && SAP_DATS.format(fromToken).equals(SAP_DATS.format(serverNow))) {
            range.appendRow();
            range.setValue("PARAMETER", "LASTMODIFIED");
            range.setValue("FIELD", "MODTIME");
            range.setValue("SIGN", "I");
            range.setValue("OPTION", "GE");
            range.setValue("LOW", SAP_TIMS.format(fromToken)); // internal TIMS format HHmmss
        }

        executeFunction(function);

        JCoTable userList = function.getTableParameterList().getTable("USERLIST");
        LOG.info("Number of users to read details: " + userList.getNumRows());
        int count = 0;
        int changed = 0;
        if (userList.getNumRows() > 0) {
            do {
                if (++count % 10 == 0) {
                    LOG.ok("syncAccount: processing {0}. of {1} users, changed: {2}", count, userList.getNumRows(), changed);
                }
                String userName = userList.getString(USERNAME);
                JCoFunction functionDetail = destination.getRepository().getFunction("BAPI_USER_GET_DETAIL");
                functionDetail.getImportParameterList().setValue(USERNAME, userName);

                executeFunction(functionDetail);

                JCoStructure lastmodifiedStructure = functionDetail.getExportParameterList().getStructure("LASTMODIFIED");
                String modDate = lastmodifiedStructure.getString("MODDATE");
                String modTime = lastmodifiedStructure.getString("MODTIME");
                // check not only date in filter, but also time and procee only changed after MODDATE and MODTIME
                Date lastModification = DATE_TIME.parse(modDate + " " + modTime);
                if (lastModification.after(fromToken)) {
                    changed++;

                    JCoFunction userLoginInfoFunc = runUserLoginInfoFunction(userName);

                    ConnectorObject connectorObject = convertUserToConnectorObject(functionDetail, userLoginInfoFunc);

                    SyncDeltaBuilder deltaBuilder = new SyncDeltaBuilder();
                    SyncToken deltaToken = new SyncToken(lastModification.getTime());
                    deltaBuilder.setToken(deltaToken);

                    // all users are updated or created, we can differentiate create from update over
                    // user.getCreateDate().after(fromToken), but it's not necessary to do this
                    SyncDeltaType deltaType = SyncDeltaType.CREATE_OR_UPDATE;

                    deltaBuilder.setObject(connectorObject);
                    deltaBuilder.setUid(new Uid(userName));

                    deltaBuilder.setDeltaType(deltaType);

                    handler.handle(deltaBuilder.build());
                }
            } while (userList.nextRow());
        }

        LOG.info("{0} user(s) changed in SAP from date {1}", changed, fromToken);
    }

    @Override
    public SyncToken getLatestSyncToken(ObjectClass objectClass) {
        if (objectClass.is(configuration.getAccountClassName())) {    // __ACCOUNT__
            return serverTimeMinusOneSecondToken("__ACCOUNT__");
        }
        for (FunctionModuleMetadata meta : functionModuleMetadata.values()) {
            if (objectClass.is(meta.alias)) {
                if (meta.triggerFmName == null) {
                    throw new UnsupportedOperationException("sync on function-module-backed object class '"
                            + meta.alias + "' requires a TRIGGER function module; none is configured");
                }
                return serverTimeMinusOneSecondToken(meta.alias);
            }
        }
        throw new UnsupportedOperationException("Unsupported object class " + objectClass);
    }

    /**
     * SAP server time minus one second, packaged as a SyncToken. Server-side time is preferred so
     * the token is directly comparable with server-side modification timestamps without clock skew.
     * The one-second overlap covers SAP's second-precision modification timestamps - a change at
     * exactly the token's second would otherwise be missed on the next poll, since the comparison
     * is strict-after. Sync is idempotent, so re-reading a few changes is harmless.
     */
    private SyncToken serverTimeMinusOneSecondToken(String scope) {
        Date now = getServerTime();
        if (now == null) {
            LOG.warn("GET_SYSTEM_TIME_REMOTE not available, falling back to local time for SyncToken ({0})", scope);
            Calendar local = new GregorianCalendar();
            local.set(Calendar.MILLISECOND, 0);
            now = local.getTime();
        }
        long tokenMillis = now.getTime() - 1000L;
        SyncToken syncToken = new SyncToken(tokenMillis);
        LOG.info("returning SyncToken for {0}: {1} ({2}, server time {3})",
                scope, syncToken, new Date(tokenMillis), now);
        return syncToken;
    }

    /**
     * Current SAP server date/time via GET_SYSTEM_TIME_REMOTE, parsed with the same formatter used for the
     * users' MODDATE/MODTIME so the values are directly comparable. Returns null (so callers can fall back
     * to the local clock) when the function module is unavailable or not authorized.
     */
    private Date getServerTime() {
        try {
            JCoFunction function = destination.getRepository().getFunction("GET_SYSTEM_TIME_REMOTE");
            if (function == null) {
                return null;
            }
            function.execute(destination);
            JCoParameterList exports = function.getExportParameterList();
            String date = exports.getString("L_DATE"); // yyyy-MM-dd
            String time = exports.getString("L_TIME"); // HH:mm:ss
            return DATE_TIME.parse(date + " " + time);
        } catch (Exception e) {
            LOG.warn("Could not read SAP server time (GET_SYSTEM_TIME_REMOTE): {0}", e);
            return null;
        }
    }

    @Override
    public Object runScriptOnConnector(ScriptContext scriptContext, OperationOptions operationOptions) {
        String command = scriptContext.getScriptText();
        String[] commandList = command.split("\\s+");
        ProcessBuilder pb = new ProcessBuilder(commandList);
        Map<String, String> env = pb.environment();
        for (Map.Entry<String, Object> argEntry : scriptContext.getScriptArguments().entrySet()) {
            String varName = argEntry.getKey();
            Object varValue = argEntry.getValue();
            if (varValue == null) {
                env.remove(varName);
            } else {
                env.put(varName, varValue.toString());
            }
        }
        Process process;
        try {
            LOG.info("Executing ''{0}''", command);
            process = pb.start();
        } catch (IOException e) {
            LOG.error("Execution of ''{0}'' failed (exec): {1} ({2})", command, e.getMessage(), e.getClass());
            throw new ConnectorIOException(e.getMessage(), e);
        }
        try {
            int exitCode = process.waitFor();
            LOG.info("Execution of ''{0}'' finished, exit code {1}", command, exitCode);
            return exitCode;
        } catch (InterruptedException e) {
            LOG.error("Execution of ''{0}'' failed (waitFor): {1} ({2})", command, e.getMessage(), e.getClass());
            throw new ConnectionBrokenException(e.getMessage(), e);
        }
    }

    private String generateTempPassword() {
        JCoFunction function = null;
        try {
            function = destination.getRepository().getFunction("SUSR_GENERATE_PASSWORD");
            executeFunction(function);
            String pwd = function.getExportParameterList().getString("PASSWORD");
            return pwd;
        } catch (Exception e) {
            LOG.warn("Using hardcoded temp password: " + e);
            return "S&r7tP(%s";
        }
    }

    private boolean isPasswordAlreadySet(String userName, String password) throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("SUSR_LOGIN_CHECK_RFC");
        if (function == null)
            throw new RuntimeException("SUSR_LOGIN_CHECK_RFC not found in SAP.");
        function.getImportParameterList().setValue("BNAME", userName);
        function.getImportParameterList().setValue("PASSWORD", password);

        try {
            function.execute(destination);
        } catch (JCoException e) {
            if (e.getGroup() == 126 && "152".equalsIgnoreCase(e.getMessageNumber())) {
                // (126) WRONG_PASSWORD: WRONG_PASSWORD Message 152 of class 00 type E
                return false;
            } else if ((e.getGroup() == 126 && "200".equalsIgnoreCase(e.getMessageNumber())) || e.toString().contains("NO_CHECK_FOR_THIS_USER")) {
                LOG.error("Password logon no longer possible - too many failed attempts: " + e, e);
                return false;
            } else if ((e.getGroup() == 148 && "148".equalsIgnoreCase(e.getMessageNumber())) || e.toString().contains("USER_NOT_ACTIVE")) {
                LOG.warn("User is not active now, but password is correct: " + e, e);
                return true;
            } else if ((e.getGroup() == 126 && "158".equalsIgnoreCase(e.getMessageNumber())) || e.toString().contains("USER_LOCKED")) {
                //(126) USER_LOCKED: USER_LOCKED Message 158 of class 00 type E
                LOG.warn("User is locked, but password is correct: " + e, e);
                return true;
            } else if ((e.getGroup() == 126 && "012".equalsIgnoreCase(e.getMessageNumber())) || e.toString().contains("PASSWORD_EXPIRED")) {
                //(126) PASSWORD_EXPIRED: PASSWORD_EXPIRED Message 012 of class 00 type E
                LOG.warn("Password is expired: " + e, e);
                return true;
            } else {
                LOG.error(e, e.toString());
                throw e;
            }
        }

        return true;

    }

    private void validatePassword(String password) throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("PASSWORD_FORMAL_CHECK");
        if (function == null)
            throw new RuntimeException("PASSWORD_FORMAL_CHECK not found in SAP.");

        function.getImportParameterList().getStructure("PASSWORD").setValue(BAPIPWD, password);

        try {
            function.execute(destination);
        } catch (JCoException e) {
            if (e.getGroup() != 104) {
                if (e.getGroup() != 123) {
                    throw handlePasswordException(new InvalidPasswordException("Password is too simple"));
                }

                LOG.ok("PASSWORD_FORMAL_CHECK is NOT installed");
            }

            LOG.ok("PASSWORD_FORMAL_CHECK is NOT remote enabled");
        }
    }

    private ConnectorException handlePasswordException(InvalidCredentialException e) {
        if (this.configuration.getPwdChangeErrorIsFatal())
            return e;
        else
            return new InvalidAttributeValueException(e); // wrap exception into soft schema exception
    }

}
