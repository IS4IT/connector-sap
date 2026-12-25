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

import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.spi.ConfigurationProperty;

import java.util.Arrays;
import java.util.List;

/**
 * Configuration for the SAP user-management ("SAP-UM") connector {@link SapConnector}: the shared connection
 * and table/function-module read settings come from {@link AbstractSapConfiguration}; this class adds the
 * account ({@code BAPI_USER_*}) specific knobs (including {@code useNativeNames} and {@code failWhenTruncating},
 * which only the account/profile paths consult). Those knobs use the connector-specific {@code order} band
 * (300-399, see {@link AbstractSapConfiguration}), so in the GUI they appear after the connection settings
 * and before the shared table/function-module read "helpers". Resources reference properties by name, so the
 * ordering is purely cosmetic and existing SapConnector resources keep working unchanged.
 */
public class SapConfiguration extends AbstractSapConfiguration {

    private static final String BASE_ACCOUNT_QUERY_SEPARATOR = ",";

    public SapConfiguration() {
        // SAP-UM ships with example role (AGR_DEFINE) and group (USGRP) table object classes by default,
        // in the legacy positional RFC_GET_TABLE_ENTRIES syntax (SAP-UM's default table-read mode). This
        // default lives here, not in the shared base, so the read-only and HCM connectors don't inherit it.
        setTables(new String[]{
                "AGR_DEFINE as ACTIVITYGROUP=MANDT:3:IGNORE,AGR_NAME:30:KEY,PARENT_AGR:30",
                "USGRP as GROUP=MANDT:3:IGNORE,USERGROUP:12:KEY"});
    }

    /**
     * use transaction in SAP when create/update
     */
    private Boolean useTransaction = true;

    /**
     * if true we use SUSR_USER_CHANGE_PASSWORD_RFC BAPI to change password and user don't need to change his password at next logon
     */
    private Boolean changePasswordAtNextLogon = false;

    /**
     * if true, read also login information over SUSR_GET_ADMIN_USER_LOGIN_INFO
     */
    private Boolean alsoReadLoginInfo = false;

    /**
     * When true, the connector reports the account object class as "USER" instead of the framework default
     * __ACCOUNT__. midPoint's legacySchema detection (presence of __ACCOUNT__/__GROUP__) then auto-flips
     * to false and the generated resource schema uses raw names (ri:USER, ri:GROUP, ri:PROFILE, ri:&lt;alias&gt;)
     * instead of decorated AccountObjectClass / Custom&lt;X&gt;ObjectClass. Intended for new resources only;
     * MUST NOT be changed after a resource is in production (would invalidate its schemaHandling and
     * existing shadows). Default false keeps the legacy behaviour.
     */
    private Boolean useNativeClassNames = false;

    /**
     * if this is true every activitygroup which is assigned to a accounts will be hidden from the result object
     */
    private Boolean hideIndirectActivitygroups = false;

    /**
     * No longer has any effect. The dates of existing role assignments are now always kept when roles are
     * changed. The property still exists so that existing resources can be loaded.
     */
    private Boolean mergeAgrNameWithExistingAcitivitygroupsValue = false;

    /**
     * this tables also have a simplified representation of his tables over his keys to comfortable use in mappings, for example ACTIVITYGROUPS.AGR_NAME
     */
    private String[] tableParameterNames = {"PROFILES", "ACTIVITYGROUPS", "GROUPS"};

    /**
     * this params are set as read only params for the connection to restrict what could be read , for example ISLOCKED", "LASTMODIFIED", "SNC", "ADMINDATA", "IDENTITY"
     */
    private String[] readOnlyParams = {};

    /**
     * Specify how strictly should connector react to password change errors (e.g. user password is too short for SAP).
     */
    private Boolean pwdChangeErrorIsFatal = true;

    /**
     * Simple filter added to all account queries to limit the accounts read by BAPI_USER_GETLIST.
     * Format is "option,parameter,value", commas are currently not escaped.
     * E.g. "CP,USERNAME,1CD*" to limit the query to all accounts with username prefix 1CD.
     */
    private String baseAccountQuery = null;

    /**
     * Include GLOB_LOCK in account status evaluation.
     */
    private boolean considerGlobalLock = false;

    /**
     * Use native SAP attribute names (e.g. ri:USERNAME) for the account/profile UID and NAME instead of the
     * framework's icfs:UID / icfs:NAME. Only the SAP-UM account and profile object classes honour this flag,
     * which is why it lives on the UM configuration rather than the shared base.
     */
    private Boolean useNativeNames = false;

    /**
     * Throw an exception when an attribute value would be truncated to fit its SAP field length (account
     * attributes / password on write). If false, the connector logs the truncation and proceeds. Only the
     * SAP-UM account write paths consult this flag.
     */
    private Boolean failWhenTruncating = true;

    @Override
    public void validate() {
        super.validate();
        checkParameterNames();
        parseBaseAccountQuery();
        checkRoleAssignmentAssociations();
    }

    void checkRoleAssignmentAssociations() {
        for (AssociationSpec association : getAssociationSpecs().values()) {
            if (!association.isRoleAssignmentObject()) {
                continue;
            }
            List<String> fields = association.getWithFields();
            if (!fields.containsAll(RoleAssignmentObject.REQUIRED_FIELDS)
                    || !RoleAssignmentObject.SUPPORTED_FIELDS.containsAll(fields)) {
                throw new ConfigurationException("association '" + association.getName() + "': 'with' on "
                        + association.getSourceField() + " needs FROM_DAT and TO_DAT, and optionally ORG_FLAG; got "
                        + fields);
            }
            String className = association.getReferencedClass();
            if (getTableNames().containsKey(className) || getFunctionModuleReadNames().containsKey(className)) {
                throw new ConfigurationException("association '" + association.getName() + "' needs the object class '"
                        + className + "', which is already defined as an alias");
            }
        }
    }

    public SapFilter parseBaseAccountQuery() {

        if (baseAccountQuery == null) {
            return null;
        } else {
            String[] fields = baseAccountQuery.split(BASE_ACCOUNT_QUERY_SEPARATOR);
            if (fields.length != 3) {
                throw new ConfigurationException("Parameter baseAccountQuery is not empty but is not in the form 'option,parameter,value' - " + baseAccountQuery);
            }

            return new SapFilter(fields[0], fields[1], fields[2]);
        }
    }

    private void checkParameterNames() {
        // if empty, update length
        if (tableParameterNames != null && tableParameterNames.length == 1 && "".equals(tableParameterNames[0])) {
            tableParameterNames = new String[0];
        }

        for (String table : tableParameterNames) {
            boolean ok = false;
            for (String supportedTable : SapConnector.TABLETYPE_PARAMETER_LIST) {
                if (supportedTable.equals(table)) {
                    ok = true;
                }
            }
            if (!ok) {
                throw new ConfigurationException("Parameter name " + table + " not exists");
            }
        }
    }

    /**
     * The ConnId object-class name the connector uses for accounts. Returns {@code "USER"} when
     * {@link #getUseNativeClassNames()} is true (so midPoint renders the class as {@code ri:USER}), else
     * the framework's {@code __ACCOUNT__}. Single source of truth for every account-class comparison and
     * construction in the connector.
     */
    @Override
    public String getAccountClassName() {
        return Boolean.TRUE.equals(useNativeClassNames) ? "USER" : ObjectClass.ACCOUNT_NAME;
    }

    @ConfigurationProperty(order = 330, displayMessageKey = "sap.config.useTransaction",
            helpMessageKey = "sap.config.useTransaction.help")
    public Boolean getUseTransaction() {
        return useTransaction;
    }

    public void setUseTransaction(Boolean useTransaction) {
        this.useTransaction = useTransaction;
    }

    @ConfigurationProperty(order = 310, displayMessageKey = "sap.config.tableParameterNames",
            helpMessageKey = "sap.config.tableParameterNames.help")
    public String[] getTableParameterNames() {
        return tableParameterNames;
    }

    public void setTableParameterNames(String[] tableParameterNames) {
        this.tableParameterNames = tableParameterNames;
    }

    @ConfigurationProperty(order = 335, displayMessageKey = "sap.config.changePasswordAtNextLogon",
            helpMessageKey = "sap.config.changePasswordAtNextLogon.help")
    public Boolean getChangePasswordAtNextLogon() {
        return changePasswordAtNextLogon;
    }

    public void setChangePasswordAtNextLogon(Boolean changePasswordAtNextLogon) {
        this.changePasswordAtNextLogon = changePasswordAtNextLogon;
    }

    @ConfigurationProperty(order = 360, displayMessageKey = "sap.config.alsoReadLoginInfo",
            helpMessageKey = "sap.config.alsoReadLoginInfo.help")
    public Boolean getAlsoReadLoginInfo() {
        return alsoReadLoginInfo;
    }

    public void setAlsoReadLoginInfo(Boolean alsoReadLoginInfo) {
        this.alsoReadLoginInfo = alsoReadLoginInfo;
    }

    @ConfigurationProperty(order = 300, displayMessageKey = "sap.config.useNativeClassNames",
            helpMessageKey = "sap.config.useNativeClassNames.help")
    public Boolean getUseNativeClassNames() {
        return useNativeClassNames;
    }

    public void setUseNativeClassNames(Boolean useNativeClassNames) {
        this.useNativeClassNames = useNativeClassNames;
    }

    @ConfigurationProperty(order = 315, displayMessageKey = "sap.config.read.only.params",
            helpMessageKey = "sap.config.read.only.params.help")
    public String[] getReadOnlyParams() {
        return readOnlyParams;
    }

    public void setReadOnlyParams(String[] readOnlyParams) {
        this.readOnlyParams = readOnlyParams;
    }

    @ConfigurationProperty(order = 370, displayMessageKey = "sap.config.hideIndirectActivitygroups",
            helpMessageKey = "sap.config.hideIndirectActivitygroups.help")
    public Boolean getHideIndirectActivitygroups() {
        return hideIndirectActivitygroups;
    }

    public void setHideIndirectActivitygroups(Boolean hideIndirectActivitygroups) {
        this.hideIndirectActivitygroups = hideIndirectActivitygroups;
    }

    @ConfigurationProperty(order = 340, displayMessageKey = "sap.config.pwdChangeErrorIsFatal",
            helpMessageKey = "sap.config.pwdChangeErrorIsFatal.help")
    public Boolean getPwdChangeErrorIsFatal() {
        return pwdChangeErrorIsFatal;
    }

    public void setPwdChangeErrorIsFatal(Boolean pwdChangeErrorIsFatal) {
        this.pwdChangeErrorIsFatal = pwdChangeErrorIsFatal;
    }

    @ConfigurationProperty(order = 350, displayMessageKey = "sap.config.mergeAgrNameWithExistingAcitivitygroupsValue",
            helpMessageKey = "sap.config.mergeAgrNameWithExistingAcitivitygroupsValue.help")
    public Boolean getMergeAgrNameWithExistingAcitivitygroupsValue() {
        return mergeAgrNameWithExistingAcitivitygroupsValue;
    }

    public void setMergeAgrNameWithExistingAcitivitygroupsValue(Boolean mergeAgrNameWithExistingAcitivitygroupsValue) {
        this.mergeAgrNameWithExistingAcitivitygroupsValue = mergeAgrNameWithExistingAcitivitygroupsValue;
    }

    @ConfigurationProperty(order = 375, displayMessageKey = "sap.config.baseAccountQuery",
            helpMessageKey = "sap.config.baseAccountQuery.help")
    public String getBaseAccountQuery() {
        return baseAccountQuery;
    }

    public void setBaseAccountQuery(String baseAccountQuery) {
        this.baseAccountQuery = baseAccountQuery;
    }

    @ConfigurationProperty(order = 365, displayMessageKey = "sap.config.considerGlobalLock",
            helpMessageKey = "sap.config.considerGlobalLock.help")
    public boolean getConsiderGlobalLock() {
        return this.considerGlobalLock;
    }

    public void setConsiderGlobalLock(boolean considerGlobalLock) {
        this.considerGlobalLock = considerGlobalLock;
    }

    @ConfigurationProperty(order = 305, displayMessageKey = "sap.config.useNativeNames",
            helpMessageKey = "sap.config.useNativeNames.help")
    public Boolean getUseNativeNames() {
        return useNativeNames;
    }

    public void setUseNativeNames(Boolean useNativeNames) {
        this.useNativeNames = useNativeNames;
    }

    @ConfigurationProperty(order = 345, displayMessageKey = "sap.config.failWhenTruncating",
            helpMessageKey = "sap.config.failWhenTruncating.help")
    public Boolean getFailWhenTruncating() {
        return failWhenTruncating;
    }

    public void setFailWhenTruncating(Boolean failWhenTruncating) {
        this.failWhenTruncating = failWhenTruncating;
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "{" + baseFieldsToString() +
                ", useTransaction=" + useTransaction +
                ", changePasswordAtNextLogon=" + changePasswordAtNextLogon +
                ", alsoReadLoginInfo=" + alsoReadLoginInfo +
                ", useNativeClassNames=" + useNativeClassNames +
                ", useNativeNames=" + useNativeNames +
                ", failWhenTruncating=" + failWhenTruncating +
                ", tableParameterNames=" + Arrays.toString(tableParameterNames) +
                ", readOnlyParams=" + Arrays.toString(readOnlyParams) +
                ", hideIndirectActivitygroups=" + hideIndirectActivitygroups +
                ", mergeAgrNameWithExistingAcitivitygroupsValue=" + mergeAgrNameWithExistingAcitivitygroupsValue +
                ", pwdChangeErrorIsFatal=" + pwdChangeErrorIsFatal +
                ", baseAccountQuery='" + baseAccountQuery + '\'' +
                ", considerGlobalLock=" + considerGlobalLock +
                '}';
    }
}
