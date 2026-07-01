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

import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.spi.ConfigurationProperty;

/**
 * Configuration for {@link SapHCMConnector}, the SAP HCM (HR) connector. It adds little to
 * {@link AbstractSapConfiguration}: HCM read is driven entirely by the shared {@code <cfg:functionModules>}
 * configuration (the person object class is the FM declared {@code as P}), and IT0105 write is
 * convention-driven, so there is no per-subtype / per-field write configuration.
 *
 * <p>Added knobs:
 * <ul>
 *   <li>{@link #getInfotype105Subtypes() infotype105Subtypes} - optional explicit list of IT0105
 *       subtypes to expose/write. When set, the connector uses it verbatim and never reads
 *       {@code T591A}, so HCM can be connected over the supported BAPIs alone (no
 *       {@code RFC_READ_TABLE}). When left empty, the subtypes are discovered from SAP customizing table
 *       {@code T591A} at schema time via {@code readTableData()}, which needs the self-describing
 *       {@code RFC_READ_TABLE} interface.</li>
 *   <li>{@link #getUseTransaction() useTransaction} - commit/rollback around writes, mirroring
 *       {@link SapConfiguration}.</li>
 * </ul>
 *
 * <p>{@code validate()} therefore only requires {@code RFC_READ_TABLE} mode when
 * {@code infotype105Subtypes} is <em>not</em> set (i.e. when T591A discovery is needed).
 */
public class SapHCMConfiguration extends AbstractSapConfiguration {

    private String[] infotype105Subtypes;
    private Boolean useTransaction = true;

    public SapHCMConfiguration() {
        // Like the read-only connector and unlike SAP-UM, default to the self-describing RFC_READ_TABLE
        // (the modern, DDIC-driven path, also needed for T591A subtype discovery). Transactions default ON
        // (useTransaction field above). A resource can still override either.
        setTableReadFunction(FN_READ_TABLE);
    }

    @Override
    public void validate() {
        super.validate();
        // ConnId can pass a single "" for an empty multivalued property - normalize it to empty.
        if (infotype105Subtypes != null && infotype105Subtypes.length == 1
                && "".equals(infotype105Subtypes[0])) {
            infotype105Subtypes = new String[0];
        }
        boolean subtypesConfigured = infotype105Subtypes != null && infotype105Subtypes.length > 0;
        if (!subtypesConfigured && !isReadTableMode()) {
            throw new ConfigurationException("SapHCMConnector needs the IT0105 subtypes: either set"
                    + " 'infotype105Subtypes' explicitly (then HCM works over the BAPIs alone), or use a"
                    + " self-describing table-read function (tableReadFunction = RFC_READ_TABLE /"
                    + " BBP_RFC_READ_TABLE / a compatible Z-FM) so they can be read from T591A. Configured"
                    + " tableReadFunction: " + getTableReadFunction());
        }
    }

    @ConfigurationProperty(order = 320, displayMessageKey = "sap.config.infotype105Subtypes",
            helpMessageKey = "sap.config.infotype105Subtypes.help")
    public String[] getInfotype105Subtypes() {
        return infotype105Subtypes;
    }

    public void setInfotype105Subtypes(String[] infotype105Subtypes) {
        this.infotype105Subtypes = infotype105Subtypes;
    }

    @ConfigurationProperty(order = 330, displayMessageKey = "sap.config.useTransaction",
            helpMessageKey = "sap.config.useTransaction.help")
    public Boolean getUseTransaction() {
        return useTransaction;
    }

    public void setUseTransaction(Boolean useTransaction) {
        this.useTransaction = useTransaction;
    }
}
