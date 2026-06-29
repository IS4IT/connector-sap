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

import org.identityconnectors.framework.spi.ConnectorClass;

/**
 * Read-only SAP connector. It reads {@code <cfg:tables>} and {@code <cfg:functionModules>} object classes
 * (and supports function-module-trigger {@code sync()}), sharing the connection and read code with
 * {@link SapConnector} via {@link AbstractSapConnector}.
 * <p>
 * It deliberately does <strong>not</strong> implement {@code CreateOp}/{@code UpdateOp}/{@code DeleteOp} and
 * exposes no account/profile object classes, so it needs none of the SAP-UM ({@code BAPI_USER_*}) function
 * modules and none of the UM configuration parameters. All behaviour comes from the base with its default
 * (no-op) connector-specific hooks, so this class is intentionally empty.
 */
@ConnectorClass(displayNameKey = "sap.generic.connector.display", configurationClass = SapGenericConfiguration.class)
public class SapGenericConnector extends AbstractSapConnector<SapGenericConfiguration> {
}
