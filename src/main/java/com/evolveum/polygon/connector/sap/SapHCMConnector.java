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

import com.sap.conn.jco.JCoContext;
import com.sap.conn.jco.JCoException;
import com.sap.conn.jco.JCoFunction;
import com.sap.conn.jco.JCoParameterList;
import com.sap.conn.jco.JCoRecord;
import com.sap.conn.jco.JCoStructure;
import com.sap.conn.jco.JCoTable;
import org.identityconnectors.common.logging.Log;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.spi.ConnectorClass;
import org.identityconnectors.framework.spi.operations.UpdateDeltaOp;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * SAP HCM (HR) connector. It reads SAP HCM native object types - {@code P} (person), {@code S}
 * (position), {@code O} (org unit), {@code C} (job), ... - through the shared function-module read path
 * ({@code <cfg:functionModules>}, e.g. {@code Z_IDM_READ_P as P keys PERNR}); all read behaviour comes
 * from {@link AbstractSapConnector}. On top of that it adds <strong>write access limited to Infotype 105
 * (communication / IT0105) on {@code P} objects</strong>, via the {@code BAPI_EMPLCOMM_*} family.
 *
 * <p><b>Convention over configuration.</b> There is no per-subtype or per-field write configuration:
 * <ul>
 *   <li>The FM declared {@code as P} is, by definition, the person object class
 *       ({@link #PERSON_ALIAS}); its {@code PA0105} table is the one made writable.</li>
 *   <li>FM export tables are named after the infotype's backing DB table (e.g. {@code PA0105},
 *       {@code HRP1001}) and may carry a leading {@code <prefix>_} (e.g. {@code E_PA0105}); the prefix is
 *       stripped for attribute names (see {@link #mapFunctionModuleTableName}).</li>
 *   <li>{@code PA0105} is pivoted by {@code SUBTY} into {@code PA0105.<SUBTY>.USRID} /
 *       {@code PA0105.<SUBTY>.USRID_LONG} payload attributes (see {@link #planFunctionModuleTable}); the
 *       subtypes are discovered from {@code T591A} at schema time (see {@link #initConnectorSpecific}).</li>
 *   <li>Record key/validity metadata ({@link #HIDDEN_METADATA_FIELDS}) is hidden from midPoint; each
 *       value instead carries its own validity as an {@code <item>} envelope (the ACTIVITYGROUPS
 *       FROM_DAT/TO_DAT pattern), so time-sliced records stay coherent.</li>
 * </ul>
 *
 * <p><b>Write model.</b> Updates are delta-based ({@link UpdateDeltaOp}). Each delta value is a full
 * record - an {@code <item>} envelope ({@code USRID}/{@code USRID_LONG} + {@code BEGDA}/{@code ENDDA}) or
 * a plain value with default validity (today / 99991231). The connector maps delta direction to a BAPI
 * operation and lets SAP enforce the subtype's time constraint (TC2 supersedes the prior record on insert):
 * <ul>
 *   <li>add / replace a value -&gt; {@code BAPI_EMPLCOMM_CREATESUCCESSOR};</li>
 *   <li>remove a value -&gt; {@code BAPI_EMPLCOMM_GETLIST} to find the open record, then
 *       {@code BAPI_EMPLCOMM_DELIMIT} (or {@code BAPI_EMPLCOMM_DELETE} for a future-dated record).</li>
 * </ul>
 */
@ConnectorClass(displayNameKey = "sap.hcm.connector.display", configurationClass = SapHCMConfiguration.class)
public class SapHCMConnector extends AbstractSapConnector<SapHCMConfiguration> implements UpdateDeltaOp {

    private static final Log LOG = Log.getLog(SapHCMConnector.class);

    /** The person object class is, by convention, the FM alias named {@code P}. */
    static final String PERSON_ALIAS = "P";
    /** Backing DB table of Infotype 105 (communication); the only writable HCM table. */
    static final String IT0105_TABLE = "PA0105";
    /** Infotype number used to look up subtypes in T591A. */
    static final String IT0105_INFTY = "0105";
    /** Discriminator column PA0105 is pivoted by. */
    static final String SUBTYPE_COLUMN = "SUBTY";

    /** The two IT0105 communication value (payload) fields; the midPoint mapping writes whichever it maps. */
    static final String FIELD_USRID = "USRID";
    static final String FIELD_USRID_LONG = "USRID_LONG";
    static final String FIELD_BEGDA = "BEGDA";
    static final String FIELD_ENDDA = "ENDDA";
    static final Set<String> IT0105_VALUE_FIELDS = Set.of(FIELD_USRID, FIELD_USRID_LONG);

    /**
     * Infotype record key/validity metadata hidden from the schema and read output (the connector still
     * reads them from SAP). PA tables carry {@code PERNR}, HRP/OM tables {@code OBJID}; both are listed so
     * whichever a table uses is hidden. {@code BEGDA}/{@code ENDDA} are hidden as standalone attributes but
     * re-surface inside each value's validity envelope.
     */
    static final Set<String> HIDDEN_METADATA_FIELDS = Set.of(
            "MANDT", "PERNR", "OBJID", SUBTYPE_COLUMN, "OBJPS", "SPRPS", FIELD_BEGDA, FIELD_ENDDA, "SEQNR");

    static final String HIGH_DATE = "99991231";

    private static final String[] WRITE_FUNCTIONS = {
            "BAPI_EMPLCOMM_CREATESUCCESSOR", "BAPI_EMPLCOMM_DELIMIT", "BAPI_EMPLCOMM_DELETE",
            "BAPI_EMPLCOMM_GETLIST", "BAPI_EMPLOYEET_ENQUEUE", "BAPI_EMPLOYEET_DEQUEUE"
    };

    /** IT0105 subtypes discovered from T591A at init time, used to build the PA0105 pivot schema. */
    private List<String> it0105Subtypes = List.of();

    // ---------------------------------------------------------------------------------------------
    // Read side: convention-driven table naming + PA0105 pivot
    // ---------------------------------------------------------------------------------------------

    @Override
    protected void initConnectorSpecific() {
        it0105Subtypes = resolveIt0105Subtypes();
    }

    /**
     * The IT0105 subtypes to expose/write. Prefers the explicit {@code infotype105Subtypes} config (which
     * lets HCM run over the BAPIs alone, no {@code RFC_READ_TABLE}); only when that is empty does it fall
     * back to reading them from SAP customizing table {@code T591A}.
     */
    private List<String> resolveIt0105Subtypes() {
        List<String> configured = cleanSubtypes(configuration.getInfotype105Subtypes());
        if (!configured.isEmpty()) {
            LOG.info("HCM: using {0} configured IT0105 subtype(s): {1}", configured.size(), configured);
            return configured;
        }
        List<String> fromT591A = readInfotypeSubtypes(IT0105_INFTY);
        LOG.info("HCM: {0} IT0105 subtype(s) discovered from T591A: {1}", fromT591A.size(), fromT591A);
        return fromT591A;
    }

    /** Trims, drops blanks and de-duplicates a configured subtype list, preserving the configured order. */
    static List<String> cleanSubtypes(String[] subtypes) {
        if (subtypes == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String s : subtypes) {
            if (s != null && !s.trim().isEmpty()) {
                out.add(s.trim());
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Reads the configured subtypes of an infotype from SAP customizing table {@code T591A}. On failure
     * this degrades to an empty list (logged) rather than failing {@code init()}: the connector still
     * reads, and {@link #planFunctionModuleTable} then leaves PA0105 flat/read-only so the misconfiguration
     * is visible (no writable IT0105 attributes) instead of bricking the whole resource.
     */
    private List<String> readInfotypeSubtypes(String infotype) {
        try {
            List<Map<String, String>> rows = readTableData("T591A",
                    Arrays.asList(SUBTYPE_COLUMN), "INFTY = '" + infotype + "'");
            Set<String> subtypes = new TreeSet<>();
            for (Map<String, String> row : rows) {
                String subty = row.get(SUBTYPE_COLUMN);
                if (subty != null && !subty.trim().isEmpty()) {
                    subtypes.add(subty.trim());
                }
            }
            return new ArrayList<>(subtypes);
        } catch (JCoException | RuntimeException e) {
            LOG.error("HCM: failed to read IT{0} subtypes from T591A ({1}); IT{0} write will be"
                    + " unavailable until this is fixed", infotype, e.getMessage());
            return List.of();
        }
    }

    /**
     * Strips an optional {@code <prefix>_} from a function-module export-table name so attributes use the
     * backing DB table name. HCM infotype tables (PA/PB/HRP/HRT + digits) never contain an underscore, so
     * taking everything after the last underscore is safe: {@code E_PA0105 -> PA0105}, {@code PA0105 -> PA0105}.
     */
    @Override
    protected String mapFunctionModuleTableName(String rawExportTableName) {
        if (rawExportTableName == null) {
            return null;
        }
        int underscore = rawExportTableName.lastIndexOf('_');
        return underscore >= 0 ? rawExportTableName.substring(underscore + 1) : rawExportTableName;
    }

    /**
     * Every HCM infotype table hides the record key/validity metadata and, when the record carries
     * validity, attaches {@code BEGDA}/{@code ENDDA} to each value as an envelope - so midPoint sees only
     * payload, each value with its validity. {@code PA0105} on the {@code P} class is additionally pivoted
     * by {@code SUBTY} with {@code USRID}/{@code USRID_LONG} writable; everything else is read-only.
     */
    @Override
    protected FmTablePlan planFunctionModuleTable(String alias, String logicalTableName, Set<String> fields) {
        Set<String> hidden = intersect(HIDDEN_METADATA_FIELDS, fields);
        String begin = fields.contains(FIELD_BEGDA) ? FIELD_BEGDA : null;
        String end = fields.contains(FIELD_ENDDA) ? FIELD_ENDDA : null;

        if (PERSON_ALIAS.equals(alias) && IT0105_TABLE.equals(logicalTableName)) {
            if (!fields.contains(SUBTYPE_COLUMN) || it0105Subtypes.isEmpty()) {
                LOG.warn("HCM: cannot pivot {0} on alias {1} ({2}); leaving it flat/read-only",
                        logicalTableName, alias, !fields.contains(SUBTYPE_COLUMN)
                                ? "no " + SUBTYPE_COLUMN + " column" : "no IT0105 subtypes discovered");
                return FmTablePlan.flat(Set.of(), hidden, begin, end);
            }
            Set<String> writable = intersect(IT0105_VALUE_FIELDS, fields);
            return FmTablePlan.pivot(SUBTYPE_COLUMN, it0105Subtypes, writable, hidden, begin, end);
        }
        // other HCM tables (PA0001, HRP1001, ...): read-only, metadata hidden, validity enveloped
        return FmTablePlan.flat(Set.of(), hidden, begin, end);
    }

    private static Set<String> intersect(Set<String> wanted, Set<String> available) {
        Set<String> out = new LinkedHashSet<>();
        for (String f : wanted) {
            if (available.contains(f)) {
                out.add(f);
            }
        }
        return out;
    }

    @Override
    protected void probeConnectorSpecificFunctions(List<String> notFoundFunctions) throws JCoException {
        List<String> probe = new ArrayList<>(Arrays.asList(WRITE_FUNCTIONS));
        if (Boolean.TRUE.equals(configuration.getUseTransaction())) {
            probe.add("BAPI_TRANSACTION_COMMIT");
            probe.add("BAPI_TRANSACTION_ROLLBACK");
        }
        for (String fn : probe) {
            if (destination.getRepository().getFunction(fn) == null) {
                notFoundFunctions.add(fn);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Write side: IT0105 update via BAPI_EMPLCOMM_*
    // ---------------------------------------------------------------------------------------------

    @Override
    public Set<AttributeDelta> updateDelta(ObjectClass objectClass, Uid uid,
            Set<AttributeDelta> modifications, OperationOptions options) {
        if (!PERSON_ALIAS.equals(objectClass.getObjectClassValue())) {
            throw new UnsupportedOperationException("SapHCMConnector supports update only on object class '"
                    + PERSON_ALIAS + "', not '" + objectClass.getObjectClassValue() + "'");
        }
        String pernr = uid.getUidValue();

        // Each delta value is a self-contained IT0105 record (envelope carrying value + validity, or a
        // plain value with default validity). Turn the deltas into a flat list of record operations.
        List<RecordOp> ops = new ArrayList<>();
        for (AttributeDelta delta : modifications) {
            ParsedName parsed = ParsedName.parse(delta.getName());
            if (parsed == null || !IT0105_VALUE_FIELDS.contains(parsed.field)) {
                throw new UnsupportedOperationException("SapHCMConnector can only update " + IT0105_TABLE
                        + ".<SUBTY>.{" + FIELD_USRID + "," + FIELD_USRID_LONG + "}; got '"
                        + delta.getName() + "'");
            }
            collectOps(ops, parsed, delta);
        }
        if (ops.isEmpty()) {
            return null;
        }

        boolean useTx = Boolean.TRUE.equals(configuration.getUseTransaction());
        boolean enqueued = false;
        boolean needRollback = false;
        try {
            if (useTx) {
                JCoContext.begin(destination);
            }
            enqueueEmployee(pernr);
            enqueued = true;
            for (RecordOp op : ops) {
                applyOp(pernr, op);
            }
            if (useTx) {
                transactionCommit();
            }
        } catch (JCoException e) {
            needRollback = useTx;
            throw new ConnectorException("HCM: IT0105 update of " + pernr + " failed: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            needRollback = useTx;
            throw e;
        } finally {
            if (needRollback) {
                safeRollback();
            }
            if (enqueued) {
                safeDequeue(pernr);
            }
            if (useTx) {
                safeEndContext();
            }
        }
        return null;
    }

    /** Turns one attribute delta into per-value record operations. */
    static void collectOps(List<RecordOp> ops, ParsedName name, AttributeDelta delta) {
        for (Object v : nz(delta.getValuesToAdd())) {
            ops.add(RecordOp.create(name.subtype, name.field, v));
        }
        for (Object v : nz(delta.getValuesToRemove())) {
            ops.add(RecordOp.delimit(name.subtype, name.field, v));
        }
        if (delta.getValuesToReplace() != null) {
            if (delta.getValuesToReplace().isEmpty()) {
                ops.add(RecordOp.delimitAll(name.subtype));   // replace-with-empty = clear the subtype
            } else {
                // replace = set the new value(s); SAP delimits the prior TC2 record on create
                for (Object v : delta.getValuesToReplace()) {
                    ops.add(RecordOp.create(name.subtype, name.field, v));
                }
            }
        }
    }

    private static List<Object> nz(List<Object> values) {
        return values == null ? List.of() : values;
    }

    private void applyOp(String pernr, RecordOp op) throws JCoException {
        switch (op.kind) {
            case CREATE:
                // For TC2 subtypes SAP delimits the prior record automatically; for TC1 it just adds.
                createSuccessor(pernr, op.subtype, op.payload,
                        op.begda != null ? op.begda : today(), op.endda != null ? op.endda : HIGH_DATE);
                break;
            case DELIMIT:
                delimitSubtype(pernr, op.subtype, op.payload, op.endda != null ? op.endda : yesterday());
                break;
            case DELIMIT_ALL:
                delimitSubtype(pernr, op.subtype, null, yesterday());
                break;
            default:
                throw new IllegalStateException("unhandled op kind " + op.kind);
        }
    }

    // --- individual BAPI calls --------------------------------------------------------------------

    private void enqueueEmployee(String pernr) throws JCoException {
        JCoFunction f = fn("BAPI_EMPLOYEET_ENQUEUE");
        JCoParameterList ip = f.getImportParameterList();
        setIfPresent(ip, "NUMBER", pernr);
        setIfPresent(ip, "VALIDITYBEGIN", parseSapDate(today()));
        f.execute(destination);
        checkReturnStructure(f);
    }

    private void dequeueEmployee(String pernr) throws JCoException {
        JCoFunction f = fn("BAPI_EMPLOYEET_DEQUEUE");
        JCoParameterList ip = f.getImportParameterList();
        setIfPresent(ip, "NUMBER", pernr);
        setIfPresent(ip, "VALIDITYBEGIN", parseSapDate(today()));
        f.execute(destination);
        checkReturnStructure(f);
    }

    private void createSuccessor(String pernr, String subtype, String value, String begda, String endda)
            throws JCoException {
        JCoFunction f = fn("BAPI_EMPLCOMM_CREATESUCCESSOR");
        JCoParameterList ip = f.getImportParameterList();
        setIfPresent(ip, "EMPLOYEENUMBER", pernr);
        setIfPresent(ip, "SUBTYPE", subtype);
        setIfPresent(ip, "VALIDITYBEGIN", parseSapDate(begda));
        setIfPresent(ip, "VALIDITYEND", parseSapDate(endda));
        setIfPresent(ip, "COMMUNICATIONID", value);
        LOG.ok("HCM: CREATESUCCESSOR pernr={0} subty={1} begda={2} endda={3}", pernr, subtype, begda, endda);
        f.execute(destination);
        checkReturnStructure(f);
    }

    /**
     * Ends the open record(s) of {@code subtype} (optionally only the one matching {@code matchValue}).
     * A record that has already begun is delimited to {@code delimitDate}; a future-dated record is
     * deleted outright (mirroring the reference {@code delimitValue} behaviour).
     */
    private void delimitSubtype(String pernr, String subtype, String matchValue, String delimitDate)
            throws JCoException {
        List<CommRecord> open = listOpenRecords(pernr, subtype, matchValue);
        if (open.isEmpty()) {
            LOG.warn("HCM: no open IT0105 record to delimit for pernr={0} subty={1} value={2}",
                    pernr, subtype, matchValue);
            return;
        }
        Date delim = parseSapDate(delimitDate);
        for (CommRecord rec : open) {
            Date begin = parseSapDate(rec.validBegin);
            if (begin != null && !begin.before(delim)) {
                deleteRecord(pernr, subtype, rec);
            } else {
                delimitRecord(pernr, subtype, rec, delimitDate);
            }
        }
    }

    private List<CommRecord> listOpenRecords(String pernr, String subtype, String matchValue)
            throws JCoException {
        JCoFunction f = fn("BAPI_EMPLCOMM_GETLIST");
        setIfPresent(f.getImportParameterList(), "EMPLOYEENUMBER", pernr);
        f.execute(destination);
        checkReturnStructure(f);

        List<CommRecord> result = new ArrayList<>();
        JCoParameterList tpl = f.getTableParameterList();
        if (tpl == null) {
            return result;
        }
        JCoTable table = firstNonEmptyTable(f);
        if (table == null || table.getNumRows() == 0) {
            return result;
        }
        table.firstRow();
        do {
            CommRecord rec = CommRecord.from(table);
            if (rec.subtype != null && !rec.subtype.equals(subtype)) {
                continue;
            }
            // Only open (not yet ended) records are candidates for delimiting.
            if (rec.validEnd == null || !rec.validEnd.replaceAll("[^0-9]", "").equals(HIGH_DATE)) {
                continue;
            }
            if (matchValue != null && rec.value != null && !matchValue.equals(rec.value)) {
                continue;
            }
            result.add(rec);
        } while (table.nextRow());
        return result;
    }

    private void delimitRecord(String pernr, String subtype, CommRecord rec, String delimitDate)
            throws JCoException {
        JCoFunction f = fn("BAPI_EMPLCOMM_DELIMIT");
        JCoParameterList ip = f.getImportParameterList();
        setIfPresent(ip, "EMPLOYEENUMBER", pernr);
        setIfPresent(ip, "SUBTYPE", subtype);
        setIfPresent(ip, "VALIDITYBEGIN", parseSapDate(rec.validBegin));
        setIfPresent(ip, "VALIDITYEND", parseSapDate(rec.validEnd));
        setIfPresent(ip, "DELIMIT_DATE", parseSapDate(delimitDate));
        setIfPresent(ip, "RECORDNUMBER", rec.recordNumber);
        LOG.ok("HCM: DELIMIT pernr={0} subty={1} to {2}", pernr, subtype, delimitDate);
        f.execute(destination);
        checkReturnStructure(f);
    }

    private void deleteRecord(String pernr, String subtype, CommRecord rec) throws JCoException {
        JCoFunction f = fn("BAPI_EMPLCOMM_DELETE");
        JCoParameterList ip = f.getImportParameterList();
        setIfPresent(ip, "EMPLOYEENUMBER", pernr);
        setIfPresent(ip, "SUBTYPE", subtype);
        setIfPresent(ip, "VALIDITYBEGIN", parseSapDate(rec.validBegin));
        setIfPresent(ip, "VALIDITYEND", parseSapDate(rec.validEnd));
        setIfPresent(ip, "RECORDNUMBER", rec.recordNumber);
        LOG.ok("HCM: DELETE (future-dated) pernr={0} subty={1}", pernr, subtype);
        f.execute(destination);
        checkReturnStructure(f);
    }

    // --- helpers ----------------------------------------------------------------------------------

    private JCoFunction fn(String name) throws JCoException {
        JCoFunction f = destination.getRepository().getFunction(name);
        if (f == null) {
            throw new ConnectorException(name + " not found in SAP repository");
        }
        return f;
    }

    private void safeRollback() {
        try {
            transactionRollback();
        } catch (JCoException e) {
            LOG.warn("HCM: transaction rollback failed: {0}", e.getMessage());
        }
    }

    private void safeDequeue(String pernr) {
        try {
            dequeueEmployee(pernr);
        } catch (JCoException e) {
            LOG.warn("HCM: dequeue of {0} failed: {1}", pernr, e.getMessage());
        }
    }

    private void safeEndContext() {
        try {
            JCoContext.end(destination);
        } catch (JCoException e) {
            LOG.warn("HCM: JCoContext.end failed: {0}", e.getMessage());
        }
    }

    /** Sets a BAPI import field only when the function actually declares it (interfaces vary by release). */
    private static void setIfPresent(JCoParameterList params, String field, Object value) {
        if (params != null && value != null && params.getListMetaData().hasField(field)) {
            params.setValue(field, value);
        }
    }

    /**
     * Throws when the BAPI's {@code RETURN} export structure reports an error (type {@code E}/{@code A}).
     * Unlike {@code BAPI_USER_*}, the {@code BAPI_EMPLCOMM_*}/{@code BAPI_EMPLOYEET_*} family returns a
     * single {@code RETURN} structure rather than a {@code RETURN} table, so {@link #parseReturnMessages}
     * does not apply.
     */
    private void checkReturnStructure(JCoFunction f) {
        JCoParameterList epl = f.getExportParameterList();
        if (epl == null || !epl.getListMetaData().hasField("RETURN")) {
            return;
        }
        JCoStructure ret = epl.getStructure("RETURN");
        String type = ret.getString("TYPE");
        if (type == null || type.trim().isEmpty() || "S".equalsIgnoreCase(type) || "I".equalsIgnoreCase(type)) {
            return;
        }
        String message = buildMessage(ret);
        if ("E".equalsIgnoreCase(type) || "A".equalsIgnoreCase(type)) {
            throw new InvalidAttributeValueException("SAP " + f.getName() + " error: " + message);
        }
        // type W
        if (Boolean.TRUE.equals(configuration.getFailWhenWarning())) {
            throw new InvalidAttributeValueException("SAP " + f.getName() + " warning: " + message);
        }
        LOG.warn("SAP {0} warning: {1}", f.getName(), message);
    }

    private static String buildMessage(JCoStructure ret) {
        StringBuilder sb = new StringBuilder();
        appendField(sb, ret, "TYPE");
        appendField(sb, ret, "ID");
        appendField(sb, ret, "NUMBER");
        String msg = fieldOrNull(ret, "MESSAGE");
        if (msg != null && !msg.isEmpty()) {
            sb.append(' ').append(msg);
        }
        return sb.toString().trim();
    }

    private static void appendField(StringBuilder sb, JCoStructure ret, String field) {
        String v = fieldOrNull(ret, field);
        if (v != null && !v.isEmpty()) {
            sb.append(field).append('=').append(v).append(' ');
        }
    }

    private static String fieldOrNull(JCoRecord rec, String field) {
        return rec.getMetaData().hasField(field) ? rec.getString(field) : null;
    }

    /** First TABLES output of {@code BAPI_EMPLCOMM_GETLIST} that has rows (the communication list). */
    private static JCoTable firstNonEmptyTable(JCoFunction f) {
        JCoParameterList tpl = f.getTableParameterList();
        if (tpl == null) {
            return null;
        }
        for (int i = 0; i < tpl.getFieldCount(); i++) {
            String name = tpl.getListMetaData().getName(i);
            JCoTable t = tpl.getTable(name);
            if (t.getNumRows() > 0) {
                return t;
            }
        }
        return null;
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd").format(new Date());
    }

    private static String yesterday() {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, -1);
        return new SimpleDateFormat("yyyyMMdd").format(c.getTime());
    }

    /** Parses a date carried as a String attribute value ({@code yyyyMMdd} or {@code yyyy-MM-dd}). */
    static Date parseSapDate(String s) {
        if (s == null) {
            return null;
        }
        String digits = s.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return null;
        }
        try {
            return new SimpleDateFormat("yyyyMMdd").parse(digits);
        } catch (ParseException e) {
            throw new InvalidAttributeValueException("invalid date '" + s + "', expected yyyyMMdd");
        }
    }

    // --- value objects ----------------------------------------------------------------------------

    /** Parsed {@code PA0105.<SUBTY>.<FIELD>} attribute name; null for anything else. */
    static final class ParsedName {
        final String subtype;
        final String field;

        private ParsedName(String subtype, String field) {
            this.subtype = subtype;
            this.field = field;
        }

        static ParsedName parse(String attrName) {
            if (attrName == null) {
                return null;
            }
            String prefix = IT0105_TABLE + SEPARATOR;
            if (!attrName.startsWith(prefix)) {
                return null;
            }
            String rest = attrName.substring(prefix.length());
            int dot = rest.indexOf(SEPARATOR);
            if (dot <= 0 || dot >= rest.length() - 1) {
                return null;
            }
            String subtype = rest.substring(0, dot);
            String field = rest.substring(dot + 1);
            if (subtype.isEmpty() || field.isEmpty() || field.contains(SEPARATOR)) {
                return null;
            }
            return new ParsedName(subtype, field);
        }
    }

    /** One IT0105 write operation derived from a single delta value. */
    static final class RecordOp {
        enum Kind { CREATE, DELIMIT, DELIMIT_ALL }

        final Kind kind;
        final String subtype;
        final String payload;   // communication value -> COMMUNICATIONID (null for DELIMIT_ALL)
        final String begda;     // optional validity from the value's envelope
        final String endda;

        private RecordOp(Kind kind, String subtype, String payload, String begda, String endda) {
            this.kind = kind;
            this.subtype = subtype;
            this.payload = payload;
            this.begda = begda;
            this.endda = endda;
        }

        static RecordOp create(String subtype, String field, Object rawValue) {
            String[] p = parseValue(field, rawValue);
            return new RecordOp(Kind.CREATE, subtype, p[0], p[1], p[2]);
        }

        static RecordOp delimit(String subtype, String field, Object rawValue) {
            String[] p = parseValue(field, rawValue);
            return new RecordOp(Kind.DELIMIT, subtype, p[0], p[1], p[2]);
        }

        static RecordOp delimitAll(String subtype) {
            return new RecordOp(Kind.DELIMIT_ALL, subtype, null, null, null);
        }
    }

    /**
     * Parses one delta value into {@code [payload, begda, endda]}. A value is either an {@code <item>}
     * envelope (payload element + {@code BEGDA}/{@code ENDDA}, as produced on read) or a plain string
     * (from a mapping that emits the bare value) - in which case validity is left null and defaults later.
     */
    static String[] parseValue(String field, Object rawValue) {
        String s = rawValue == null ? null : rawValue.toString();
        if (s != null && s.startsWith("<?xml")) {
            try {
                Map<String, String> m = new Item(s, true, null).getValues();
                String payload = m.containsKey(field) ? m.get(field) : firstPayload(m);
                return new String[]{payload, m.get(FIELD_BEGDA), m.get(FIELD_ENDDA)};
            } catch (IOException | SAXException e) {
                throw new InvalidAttributeValueException("unparsable IT0105 value envelope: " + s, e);
            }
        }
        return new String[]{s, null, null};
    }

    /** The first non-validity element of an envelope, used when the payload element name isn't the attr field. */
    private static String firstPayload(Map<String, String> envelope) {
        for (Map.Entry<String, String> e : envelope.entrySet()) {
            if (!FIELD_BEGDA.equals(e.getKey()) && !FIELD_ENDDA.equals(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** One IT0105 record read back from {@code BAPI_EMPLCOMM_GETLIST}, read defensively across releases. */
    static final class CommRecord {
        String subtype;
        String validBegin;
        String validEnd;
        String recordNumber;
        String value;

        static CommRecord from(JCoRecord row) {
            CommRecord r = new CommRecord();
            r.subtype = first(row, "SUBTYPE", "SUBTY");
            r.validBegin = first(row, "VALIDITYBEGIN", "VALIDBEGIN", "VALID_BEGIN", "BEGDA");
            r.validEnd = first(row, "VALIDITYEND", "VALIDEND", "VALID_END", "ENDDA");
            r.recordNumber = first(row, "RECORDNUMBER", "RECORDNR", "CONSECUTIVENO", "SEQNR");
            r.value = first(row, "COMMUNICATIONID", "ID", "COMM_VALUE", "USRID_LONG", "USRID");
            return r;
        }

        private static String first(JCoRecord row, String... names) {
            for (String name : names) {
                if (row.getMetaData().hasField(name)) {
                    String v = row.getString(name);
                    if (v != null && !v.isEmpty()) {
                        return v;
                    }
                }
            }
            return null;
        }
    }
}
