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

public abstract class AbstractSapConnector<C extends AbstractSapConfiguration>
        implements PoolableConnector, TestOp, SchemaOp, SearchOp<SapFilter>, SyncOp, ScriptOnConnectorOp {

    private static final Log LOG = Log.getLog(AbstractSapConnector.class);

    protected static final String SEPARATOR = "."; // between structure and his attributes, for example ADDRESS.FIRSTNAME

    public static final SimpleDateFormat SAP_DF = new SimpleDateFormat("yyyy-MM-dd");
    public static final SimpleDateFormat DATE_TIME = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
    // internal SAP DATS/TIMS formats, used as LOW values for BAPI_USER_GETLIST SELECTION_RANGE (MODDATE/MODTIME)
    protected static final SimpleDateFormat SAP_DATS = new SimpleDateFormat("yyyyMMdd");
    protected static final SimpleDateFormat SAP_TIMS = new SimpleDateFormat("HHmmss");

    protected static final String SELECT = "X";

    /** PROFILE object class name (also used as a {@code <cfg:associations>} class token). */
    public static final String PROFILE_NAME = "PROFILE"; // also as objectClass name

    protected C configuration;
    protected JCoDestination destination;
    protected Map<String, Integer> sapAttributesLength = new HashMap<String, Integer>();
    protected Map<String, String> sapAttributesType = new HashMap<String, String>();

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
        /** Raw export-table name -&gt; logical table name used in attribute names (see {@link #mapFunctionModuleTableName}). */
        final Map<String, String> logicalTableNames = new LinkedHashMap<>();
        /** Raw export-table name -&gt; its read/write plan (flat or pivoted; see {@link #planFunctionModuleTable}). */
        final Map<String, FmTablePlan> tablePlans = new LinkedHashMap<>();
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
        this.configuration = (C) configuration;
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

        // connector-specific init state (e.g. SAP-UM read-only params / base account query)
        initConnectorSpecific();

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

                // BAPI / function-module accessibility probes. The connector-specific (SAP-UM)
                // BAPI list is contributed by probeConnectorSpecificFunctions(); the generic
                // table-read FM and the configured function modules are probed here.
                List<String> notFoundFunctions = new LinkedList<>();
                probeConnectorSpecificFunctions(notFoundFunctions);

                // The actually-configured table-read FM. A resource that opted into RFC_READ_TABLE /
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

                // Probe read access to every SAP table the resource will actually touch.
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
                        // can only be resolved per-row at runtime; probe without it here.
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

                // connector-specific post-probe (e.g. SAP-UM transaction smoke test)
                afterTestProbe();
            }
        } catch (JCoException e) {
            throw new ConfigurationException(e.getMessage(), e);
        }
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
        SchemaBuilder builder = new SchemaBuilder(getClass());

        // Reject any <cfg:associations> entry whose source/target class doesn't resolve to a
        // class the connector will actually build. Cheaper to fail here than after a partial build.
        validateAssociationClassReferences();

        addConnectorSpecificObjectClasses(builder);

        if (configuration.isReadTableMode()) {
            buildReadTableObjectClasses(builder);
        } else {
            buildTableObjectClasses(builder);
        }

        buildFunctionModuleObjectClasses(builder);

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
     * {@code writeable}). Collisions with attributes the build method has already emitted bubble up
     * from ConnId as {@code IllegalArgumentException}; we rewrap them as {@link ConfigurationException}
     * with the association name so the diagnostics are clear at validate / init time.
     */
    protected void addAssociationAttributes(String classAlias, ObjectClassInfoBuilder objClassBuilder,
            boolean writeable) {
        Map<String, AssociationSpec> specs = configuration.getAssociationSpecs();
        if (specs.isEmpty()) {
            return;
        }
        for (AssociationSpec spec : specs.values()) {
            if (isAliasEqual(spec.getSourceClass(), classAlias)) {
                AttributeInfo forward = buildReferenceAttributeInfo(spec.getName(),
                        spec.getReferencedClass(), AttributeInfo.RoleInReference.SUBJECT, writeable);
                try {
                    objClassBuilder.addAttributeInfo(forward);
                } catch (IllegalArgumentException e) {
                    throw new ConfigurationException("association '" + spec.getName()
                            + "' name collides with an existing attribute on source class '"
                            + spec.getSourceClass() + "'; pick a non-colliding 'as <NAME>'."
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
                String logicalTableName = mapFunctionModuleTableName(tableName);
                meta.logicalTableNames.put(tableName, logicalTableName);
                JCoRecordMetaData rmd = tables.getTable(tableName).getRecordMetaData();

                Set<String> fieldNames = new LinkedHashSet<>();
                for (int f = 0; f < rmd.getFieldCount(); f++) {
                    fieldNames.add(rmd.getName(f));
                }

                List<String> keys = resolveKeyColumnsForTable(alias, readFmName, tableName,
                        strict, candidates, fieldNames);
                meta.perTableKeys.put(tableName, keys);

                FmTablePlan plan = planFunctionModuleTable(alias, logicalTableName, fieldNames);
                meta.tablePlans.put(tableName, plan);

                for (int f = 0; f < rmd.getFieldCount(); f++) {
                    String fieldName = rmd.getName(f);
                    // Metadata columns are read by the connector but not surfaced to midPoint (their
                    // validity re-surfaces inside each value's envelope; see collectTableAttributes).
                    if (plan.isHidden(fieldName)) {
                        continue;
                    }
                    boolean writable = plan.isWritable(fieldName);
                    if (plan.isPivot()) {
                        // The pivot column value is encoded in the attribute name, so don't also emit
                        // it as a (redundant) field attribute.
                        if (fieldName.equals(plan.getPivotColumn())) {
                            continue;
                        }
                        for (String pivotValue : plan.getPivotValues()) {
                            addFunctionModuleAttribute(objClassBuilder,
                                    logicalTableName + FM_SEPARATOR + pivotValue + FM_SEPARATOR + fieldName,
                                    rmd, f, writable);
                        }
                    } else {
                        addFunctionModuleAttribute(objClassBuilder,
                                logicalTableName + FM_SEPARATOR + fieldName, rmd, f, writable);
                    }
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
     * Emits one multi-valued String attribute for an FM output-table field. Every FM-backed field is
     * String (matching executeTableQuery / executeReadTableQuery) - simpler than per-type conversion at
     * read time and consistent with the rest of the connector's table-backed object classes. A field is
     * {@code createable}/{@code updateable} only when its {@link FmTablePlan} marks it writable
     * (default: read-only).
     */
    private void addFunctionModuleAttribute(ObjectClassInfoBuilder objClassBuilder, String attrName,
            JCoRecordMetaData rmd, int fieldIndex, boolean writable) {
        AttributeInfoBuilder ab = new AttributeInfoBuilder(attrName, String.class);
        ab.setMultiValued(true);
        ab.setCreateable(writable);
        ab.setUpdateable(writable);
        objClassBuilder.addAttributeInfo(ab.build());
        sapAttributesLength.put(attrName, rmd.getLength(fieldIndex));
        sapAttributesType.put(attrName, rmd.getClassNameOfField(fieldIndex));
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
            String logicalTableName = meta.logicalTableNames.getOrDefault(tableName, tableName);
            FmTablePlan plan = meta.tablePlans.get(tableName);
            Map<String, List<Object>> perAttr = new LinkedHashMap<>();
            collectTableAttributes(alias, logicalTableName, plan, rows, perAttr);
            for (Map.Entry<String, List<Object>> e : perAttr.entrySet()) {
                builder.addAttribute(e.getKey(), e.getValue());
            }
        }
        addFunctionModuleAssociationReferences(alias, builder, perTableRows);
        return builder.build();
    }

    /**
     * Turns one output table's already-grouped {@code rows} into {@code <attrName> -> values} entries in
     * {@code perAttr}. Flat plan (default) emits {@code <logicalTable>.<field>}; a pivot plan buckets each
     * row by its pivot-column value and emits {@code <logicalTable>.<value>.<field>} (the pivot column
     * itself omitted, since it is encoded in the name), skipping rows whose pivot value is not in the
     * plan's configured set so no attribute is produced that the schema didn't declare. Package-private
     * and static so it is unit-testable without JCo.
     */
    static void collectTableAttributes(String alias, String logicalTableName, FmTablePlan plan,
            List<Map<String, String>> rows, Map<String, List<Object>> perAttr) {
        boolean pivot = plan != null && plan.isPivot();
        boolean enveloped = plan != null && plan.isEnveloped();
        String pivotColumn = pivot ? plan.getPivotColumn() : null;
        for (Map<String, String> row : rows) {
            String pivotValue = null;
            if (pivot) {
                pivotValue = row.get(pivotColumn);
                if (pivotValue == null || pivotValue.isEmpty()) {
                    continue;
                }
                if (!plan.getPivotValues().contains(pivotValue)) {
                    // A discriminator value present in data but not in the schema enumeration (e.g. a
                    // SUBTY missing from T591A). Emitting it would surface an attribute midPoint can't
                    // map, so skip and warn instead.
                    LOG.warn("FM alias ''{0}'': table {1} has pivot value ''{2}'' not in the"
                            + " configured set {3}; row omitted", alias, logicalTableName,
                            pivotValue, plan.getPivotValues());
                    continue;
                }
            }
            // The record's validity, re-attached to each of its payload values as an envelope.
            String begda = enveloped ? row.get(plan.getBeginDateField()) : null;
            String endda = enveloped ? row.get(plan.getEndDateField()) : null;
            for (Map.Entry<String, String> fv : row.entrySet()) {
                String field = fv.getKey();
                if (plan != null && plan.isHidden(field)) {
                    continue;   // metadata: read but not surfaced
                }
                if (pivot && field.equals(pivotColumn)) {
                    continue;
                }
                String attrName = pivot
                        ? logicalTableName + FM_SEPARATOR + pivotValue + FM_SEPARATOR + field
                        : logicalTableName + FM_SEPARATOR + field;
                Object value = enveloped
                        ? valueWithValidityEnvelope(plan, field, fv.getValue(), begda, endda)
                        : fv.getValue();
                perAttr.computeIfAbsent(attrName, k -> new ArrayList<>()).add(value);
            }
        }
    }

    /**
     * Wraps one payload {@code field=value} together with the record's validity into an {@code <item>}
     * envelope (payload element + the plan's begin/end date fields), so validity travels with each value
     * and time-sliced records stay coherent through midPoint's set semantics. Same serialized form the
     * write path parses back ({@link Item}).
     */
    private static String valueWithValidityEnvelope(FmTablePlan plan, String field, String value,
            String begda, String endda) {
        Map<String, String> envelope = new LinkedHashMap<>();
        envelope.put(field, value == null ? "" : value);
        envelope.put(plan.getBeginDateField(), begda == null ? "" : begda);
        envelope.put(plan.getEndDateField(), endda == null ? "" : endda);
        try {
            return new Item(envelope).getData();
        } catch (TransformerException e) {
            throw new ConnectorException("failed to build validity envelope for field '" + field
                    + "': " + e.getMessage(), e);
        }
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

    @Override
    public FilterTranslator<SapFilter> createFilterTranslator(ObjectClass objectClass, OperationOptions operationOptions) {
        return new SapBasicFilterTranslator();
    }

    @Override
    public void executeQuery(ObjectClass objectClass, SapFilter query, ResultsHandler handler, OperationOptions options) {
        LOG.info("executeQuery: {0}, options: {1}, objectClass: {2}", query, options, objectClass);

        if (executeConnectorSpecificQuery(objectClass, query, handler, options)) {
            return;
        }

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
        supported.addAll(connectorSpecificObjectClassNames());
        supported.addAll(configuration.getTableNames().keySet());
        supported.addAll(functionModuleMetadata.keySet());
        throw new UnsupportedOperationException("Unsupported object class " + objectClass
                + ", expected one of: " + supported);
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
    protected List<Map<String, String>> readTableData(String tableName, List<String> outputFields, String whereClause) throws JCoException {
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

    protected List<String> executeFunction(JCoFunction function) throws JCoException {
        function.execute(destination);

        return parseReturnMessages(function);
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
    protected void addTableAssociationReferences(String classAlias, ConnectorObjectBuilder builder,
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

    protected static void appendXmlElement(StringBuilder sb, String tag, String text) {
        sb.append('<').append(tag).append('>').append(escapeXml(text)).append("</").append(tag).append('>');
    }

    protected static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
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

                    // connector-specific error mapping (e.g. SAP-UM password codes 187/290)
                    RuntimeException special = mapConnectorSpecificError(type, number, message, returnList);
                    if (special != null) {
                        throw special;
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

    protected <T> void addAttr(ConnectorObjectBuilder builder, String attrName, T attrVal) {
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
    public void sync(ObjectClass objectClass, SyncToken syncToken, SyncResultsHandler syncResultsHandler, OperationOptions operationOptions) {
        if (syncConnectorSpecific(objectClass, syncToken, syncResultsHandler, operationOptions)) {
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

    @Override
    public SyncToken getLatestSyncToken(ObjectClass objectClass) {
        SyncToken token = connectorSpecificLatestSyncToken(objectClass);
        if (token != null) {
            return token;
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
    protected SyncToken serverTimeMinusOneSecondToken(String scope) {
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
    protected Date getServerTime() {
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

    // ---------------------------------------------------------------------------------------------
    // Connector-specific extension points. The generic base no-ops / returns "not handled"; the
    // SAP-UM subclass (SapConnector) overrides them to plug BAPI_USER_* behaviour into the shared
    // dispatch (init/test/schema/executeQuery/sync/getLatestSyncToken/parseReturnMessages).
    // ---------------------------------------------------------------------------------------------

    /** Connector-specific init state, run after destination setup + validate(), before schema(). */
    protected void initConnectorSpecific() {
    }

    /** Adds connector-specific object classes (e.g. account, profile) to the schema. */
    protected void addConnectorSpecificObjectClasses(SchemaBuilder builder) {
    }

    /** Handles a connector-specific object class in executeQuery; returns true when it took over. */
    protected boolean executeConnectorSpecificQuery(ObjectClass objectClass, SapFilter query,
            ResultsHandler handler, OperationOptions options) {
        return false;
    }

    /** Connector-specific object-class names, for the "unsupported object class" diagnostics. */
    protected Collection<String> connectorSpecificObjectClassNames() {
        return Collections.emptyList();
    }

    /** Handles a connector-specific object class in sync(); returns true when it took over. */
    protected boolean syncConnectorSpecific(ObjectClass objectClass, SyncToken token,
            SyncResultsHandler handler, OperationOptions options) {
        return false;
    }

    /** Latest sync token for a connector-specific object class, or null when not handled. */
    protected SyncToken connectorSpecificLatestSyncToken(ObjectClass objectClass) {
        return null;
    }

    /** Contributes connector-specific BAPI/function-module names to the test() accessibility probe. */
    protected void probeConnectorSpecificFunctions(List<String> notFoundFunctions) throws JCoException {
    }

    /** Connector-specific post-probe in test() (e.g. transaction smoke test). */
    protected void afterTestProbe() throws JCoException {
    }

    /**
     * Maps a connector-specific SAP error (type/number/message + RETURN table) to a RuntimeException
     * to throw, or returns null to let the generic parseReturnMessages handling proceed.
     */
    protected RuntimeException mapConnectorSpecificError(String type, String number, String message,
            JCoTable returnList) {
        return null;
    }

    /**
     * Maps a function-module export-table name to the logical table name used when forming attribute
     * names ({@code <logicalTable>.<field>}). Default is identity. Subclasses override it - e.g. the HCM
     * connector, whose Z read FMs expose tables named after the infotype's backing DB table with an
     * optional {@code <prefix>_} (e.g. {@code E_PA0105}), strips the prefix so attributes read
     * {@code PA0105.<...>}.
     */
    protected String mapFunctionModuleTableName(String rawExportTableName) {
        return rawExportTableName;
    }

    /**
     * Returns the read/write plan for one FM output table, consulted once at schema-build time and
     * cached for the read path. Default is {@link FmTablePlan#flat()}: read-only
     * {@code <logicalTable>.<field>} attributes (the connector's historical behaviour). Subclasses
     * override to pivot a table by a discriminator column and/or mark fields writable - e.g. the HCM
     * connector pivots {@code PA0105} by {@code SUBTY} and makes the IT0105 value/validity fields
     * writable on the {@code P} object class.
     */
    protected FmTablePlan planFunctionModuleTable(String alias, String logicalTableName, Set<String> fields) {
        return FmTablePlan.flat();
    }

    /**
     * Commits the current BAPI LUW via {@code BAPI_TRANSACTION_COMMIT} ({@code WAIT='X'}). Shared by the
     * write-capable subclasses.
     */
    protected void transactionCommit() throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("BAPI_TRANSACTION_COMMIT");
        if (function == null)
            throw new RuntimeException("BAPI_TRANSACTION_COMMIT not found in SAP.");

        function.getImportParameterList().setValue("WAIT", SELECT);

        executeFunction(function);
    }

    /** Rolls back the current BAPI LUW via {@code BAPI_TRANSACTION_ROLLBACK}. Shared by the write-capable subclasses. */
    protected void transactionRollback() throws JCoException {
        JCoFunction function = destination.getRepository().getFunction("BAPI_TRANSACTION_ROLLBACK");
        if (function == null)
            throw new RuntimeException("BAPI_TRANSACTION_ROLLBACK not found in SAP.");

        executeFunction(function);
    }

}
