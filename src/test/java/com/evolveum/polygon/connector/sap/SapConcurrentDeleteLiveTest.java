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

import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.SyncDelta;
import org.identityconnectors.framework.common.objects.SyncToken;
import org.identityconnectors.framework.common.objects.Uid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests for users that are deleted in SAP while a search or a live synchronization runs. Both read the
 * list of users first and the details of each user later. The tests create two users. As soon as the first one
 * is returned, they delete the other one, which is still in the list.
 */
public class SapConcurrentDeleteLiveTest {

    private static final ObjectClass ACCOUNT = ObjectClass.ACCOUNT;
    private static final String USER_PREFIX = "ZZTEST_DEL_";
    private static final List<String> USER_NAMES = List.of(USER_PREFIX + "A", USER_PREFIX + "B");
    private static final String USER_PATTERN = USER_PREFIX + "*";

    private static boolean sapReachable;

    /** Creates and deletes the users, independently of the connector under test. */
    private SapConnector otherConnector;
    private SapConnector connector;
    private SyncToken beforeCreate;
    private final List<Uid> existing = new ArrayList<>();
    private final List<String> returned = new ArrayList<>();

    @BeforeAll
    static void checkSap() throws Exception {
        SapAssociationLiveTest.loadProps();
        sapReachable = SapAssociationLiveTest.isSapReachable();
    }

    @BeforeEach
    void createUsers() {
        assumeTrue(sapReachable, "live SAP system not available - skipping concurrent delete live test");
        otherConnector = connect(SapAssociationLiveTest.buildConfig());
        beforeCreate = otherConnector.getLatestSyncToken(ACCOUNT);
        for (String userName : USER_NAMES) {
            existing.add(SapAssociationLiveTest.createBareUser(otherConnector, userName));
        }
    }

    @AfterEach
    void deleteUsers() {
        if (connector != null) {
            connector.dispose();
        }
        if (otherConnector != null) {
            List.copyOf(existing).forEach(this::delete);
            otherConnector.dispose();
        }
    }

    @Test
    public void searchByNamePattern_skipsDeletedUser() {
        connector = connect(SapAssociationLiveTest.buildConfig());

        connector.executeQuery(ACCOUNT, namePattern(), this::handle, null);

        assertOnlyRemainingUserReturned();
    }

    @Test
    public void searchAll_skipsDeletedUser() {
        connector = connect(configForTestUsers());

        connector.executeQuery(ACCOUNT, null, this::handle, null);

        assertOnlyRemainingUserReturned();
    }

    @Test
    public void pagedSearch_skipsDeletedUser() {
        connector = connect(configForTestUsers());
        OperationOptions firstPage = new OperationOptionsBuilder().setPageSize(10).setPagedResultsOffset(0).build();

        connector.executeQuery(ACCOUNT, null, this::handle, firstPage);

        assertOnlyRemainingUserReturned();
    }

    @Test
    public void searchWithLoginInfo_skipsDeletedUser() {
        SapConfiguration configuration = configForTestUsers();
        configuration.setAlsoReadLoginInfo(true);
        connector = connect(configuration);

        connector.executeQuery(ACCOUNT, null, this::handle, null);

        assertOnlyRemainingUserReturned();
    }

    @Test
    public void loginInfoOfMissingUser_isReportedAsUnknownUid() {
        SapConfiguration configuration = SapAssociationLiveTest.buildConfig();
        configuration.setAlsoReadLoginInfo(true);
        connector = connect(configuration);

        assertThrows(UnknownUidException.class, () -> connector.runUserLoginInfoFunction(USER_PREFIX + "X"));
    }

    @Test
    public void liveSync_skipsDeletedUser() {
        connector = connect(SapAssociationLiveTest.buildConfig());

        connector.sync(ACCOUNT, beforeCreate, this::handle, null);

        assertOnlyRemainingUserReturned();
    }

    @Test
    public void errorOfHandler_isNotSwallowed() {
        connector = connect(configForTestUsers());
        UnknownUidException error = new UnknownUidException("thrown by the handler");

        UnknownUidException thrown = assertThrows(UnknownUidException.class,
                () -> connector.executeQuery(ACCOUNT, null, user -> { throw error; }, null));

        assertSame(error, thrown);
    }

    @Test
    public void readingMissingUserByName_stillFails() {
        connector = connect(SapAssociationLiveTest.buildConfig());

        assertThrows(UnknownUidException.class,
                () -> SapAssociationLiveTest.readUser(connector, new Uid(USER_PREFIX + "X")));
    }

    private static SapConnector connect(SapConfiguration configuration) {
        SapConnector connector = new SapConnector();
        connector.init(configuration);
        return connector;
    }

    private static SapConfiguration configForTestUsers() {
        SapConfiguration configuration = SapAssociationLiveTest.buildConfig();
        configuration.setBaseAccountQuery("CP,USERNAME," + USER_PATTERN);
        return configuration;
    }

    private static SapFilter namePattern() {
        return new SapFilter(SapFilter.OPERATOR_CONTAINS_PATTERN, SapConnector.USERNAME, USER_PATTERN);
    }

    private boolean handle(ConnectorObject user) {
        return handle(user.getUid());
    }

    private boolean handle(SyncDelta delta) {
        return handle(delta.getUid());
    }

    /** Remembers a test user and deletes the other one. Live synchronization can report other users as well. */
    private boolean handle(Uid uid) {
        if (USER_NAMES.contains(uid.getUidValue())) {
            returned.add(uid.getUidValue());
            existing.stream().filter(other -> !other.equals(uid)).toList().forEach(this::delete);
        }
        return true;
    }

    private void delete(Uid uid) {
        otherConnector.delete(ACCOUNT, uid, null);
        existing.remove(uid);
    }

    private void assertOnlyRemainingUserReturned() {
        assertEquals(1, existing.size(), "one of the two users must have been deleted during the operation");
        assertEquals(List.of(existing.get(0).getUidValue()), returned);
    }
}
