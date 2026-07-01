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

/**
 * Configuration for the read-only {@link SapGenericConnector}. It adds no properties to
 * {@link AbstractSapConfiguration}: the generic connector only needs the shared connection settings and the
 * generic table / function-module read configuration. A concrete (non-abstract) class is required because
 * ConnId instantiates the configuration; it also gives the generic connector its own configuration namespace
 * and a home for any future read-only-specific properties. Notably it carries none of the SAP-UM
 * ({@code BAPI_USER_*}) parameters declared by {@link SapConfiguration}.
 *
 * <p>It does change one inherited default: unlike the SAP-UM connector (which keeps the legacy
 * {@code RFC_GET_TABLE_ENTRIES}), the read-only connector defaults {@code tableReadFunction} to the
 * self-describing {@code RFC_READ_TABLE} - the modern, DDIC-driven path for new resources. A resource can
 * still override it.
 */
public class SapGenericConfiguration extends AbstractSapConfiguration {

    public SapGenericConfiguration() {
        setTableReadFunction(FN_READ_TABLE);
    }
}
