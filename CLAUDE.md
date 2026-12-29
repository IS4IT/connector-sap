# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A ConnId (Tirasa Identity Connector Framework) connector bundle that lets **midPoint** (and any
IGA built on ConnId) provision and read **SAP ERP** users, roles, profiles, groups and arbitrary
SAP tables, plus read **SAP HCM/HR** objects (persons, positions, org units, jobs) and write Infotype
105 (communication) on persons. It talks to SAP over **SAP JCo** (the Java Connector) using BAPI/RFC
function modules — there is no direct DB access. Built on Evolveum's `connector-parent`; the published
artifact is a connector *bundle* JAR consumed by midPoint at runtime.

Upstream docs: https://docs.evolveum.com/connectors/connectors/com.evolveum.polygon.connector.sap.SapConnector/

## Build, test, run

```bash
mvn package                       # build the connector bundle JAR into target/ (runs tests)
mvn package -DskipTests           # build only
mvn test                          # run all tests
mvn test -Dtest=SapTableParsingTest          # one test class
mvn test -Dtest=SapTableParsingTest#methodName   # one test method
```

- **Java 21**, Maven, parent `com.evolveum.polygon:connector-parent:1.5.2.0`, ConnId 1.6.0.0. The same bundle
  runs in midPoint 4.10 and 4.11. Do not raise `connId.version`: 4.10 does not load a bundle built with a newer ConnId.
  Run Maven with `JAVA_HOME` on JDK 21 or later.
- **SAP JCo is not on Maven Central and is not redistributable.** It is a `provided` dependency
  (midPoint ships it at runtime). Before the first build, install the JCo jar into the local Maven
  repo, e.g.:
  ```bash
  mvn install:install-file -Dfile=/path/to/sapjco3.jar \
      -DgroupId=com.sap.conn.jco -DartifactId=sapjco -Dversion=3.1.13 -Dpackaging=jar
  ```
  JCo also has a **platform-specific native library** (`libsapjco3.so`/`.dylib`/`.dll`). Use the
  macOS build for `mvn test` on this machine and the matching **Linux** build for the Docker rig.
- Tests mix **JUnit 5 (Jupiter)** and **TestNG**; the TestNG classes (e.g. `TestClient`) run under
  the JUnit Platform via the `testng-engine` dependency, so `mvn test` runs both. Keep the whole
  JUnit Platform aligned with `junit-bom` (see the comment in `pom.xml`) or TestNG discovery breaks.
- **Live tests vs parsing tests.** `*ParsingTest` / `*TranslationTest` classes are pure unit tests
  and always run. The `*LiveTest` classes and `TestClient` need a real SAP system (or, for
  `SapResourceLiveTest`, a running midPoint) and read `src/test/resources/test.properties` (copy from
  `test.properties.example`; **git-ignored**, holds credentials). When that file is missing or the
  target is unreachable, those tests **skip** (`assumeTrue`/`SkipException`), so `mvn test` stays green
  without infrastructure.
- **Do not run `TestClient` together with live tests that create users** (`SapAssociationLiveTest`,
  `SapRoleAssignmentLiveTest`, `SapRoleAssignmentResourceLiveTest`): a user search fails if a user is deleted while it runs.
- **`mvn test` also runs `SapHCMWriteLiveTest`**, which changes an existing HR person if it is configured.

## Architecture

The bundle ships **three** ConnId connectors that share a common base (the `connector-ldap` pattern):

- **`AbstractSapConnector<C extends AbstractSapConfiguration>`** — the shared base, *not* itself a
  `@ConnectorClass`. Implements `PoolableConnector, TestOp, SchemaOp, SearchOp<SapFilter>, SyncOp,
  ScriptOnConnectorOp`: JCo connection lifecycle, the generic **table** and **function-module** read
  paths, sub-tables, FM-trigger `sync()`, the associations schema side, the generic `test()` probes,
  and all JCo marshalling. It deliberately does **not** implement `CreateOp/UpdateOp/DeleteOp`. It
  exposes **protected hooks** (`addConnectorSpecificObjectClasses`, `executeConnectorSpecificQuery`,
  `syncConnectorSpecific`, `connectorSpecificLatestSyncToken`, `probeConnectorSpecificFunctions`,
  `afterTestProbe`, `mapConnectorSpecificError`, `initConnectorSpecific`, plus the FM-read hooks
  `mapFunctionModuleTableName` and `planFunctionModuleTable`) that subclasses override to add their own
  object classes/behaviour. It also provides shared write helpers (`transactionCommit`/
  `transactionRollback`, `executeFunction`, `parseReturnMessages`, `readTableData`). Dispatch
  (`executeQuery`/`sync`/`getLatestSyncToken`/`test`/`schema`/`parseReturnMessages`) is **hook-first**,
  so a subclass's classes win over table/FM aliases. `schema()` uses `new SchemaBuilder(getClass())` so
  each concrete connector reports its own SPI ops.
- **`SapConnector`** (`@ConnectorClass`, FQN unchanged) — the SAP user-management ("SAP-UM") connector:
  `extends AbstractSapConnector<SapConfiguration> implements CreateOp, DeleteOp, UpdateOp,
  UpdateDeltaOp`. Adds the
  Account/`PROFILE` object classes and all `BAPI_USER_*` account create/update/delete/sync/password/
  role logic by overriding the hooks.
- **`SapGenericConnector`** (`@ConnectorClass`) — a **read-only** connector:
  `extends AbstractSapConnector<SapGenericConfiguration>` with no write SPI and *no* hook overrides, so
  it exposes only the table-/function-module-backed object classes and needs none of the `BAPI_USER_*`
  function modules.
- **`SapHCMConnector`** (`@ConnectorClass`) — the SAP **HCM/HR** connector:
  `extends AbstractSapConnector<SapHCMConfiguration> implements UpdateDeltaOp`. Reads SAP HCM native
  object types (`P` person, `S` position, `O` org unit, `C` job, …) entirely through the shared
  function-module read path (e.g. `Z_IDM_READ_P as P keys PERNR`), and adds **write limited to Infotype
  105 (communication / IT0105) on the `P` object class** via the `BAPI_EMPLCOMM_*` family. It is
  **convention-driven** (see "SAP HCM specifics" below): no per-subtype/per-field write config.

**Configuration mirrors the connector hierarchy.** **`AbstractSapConfiguration`** holds the shared
`@ConfigurationProperty` knobs (connection + table/FM read) and, in `validate()`, parses the
string-array config into the lookup maps; `validate()` re-runs the `parse*` methods idempotently (they
`clear()` first). **`SapConfiguration`** extends it with the SAP-UM-only params (and overrides
`getAccountClassName()` to honour `useNativeClassNames`); **`SapGenericConfiguration`** extends it and
adds nothing; **`SapHCMConfiguration`** extends it adding `infotype105Subtypes` (optional explicit IT0105
subtype list) and `useTransaction` (its `validate()` only requires `RFC_READ_TABLE` mode when
`infotype105Subtypes` is unset, i.e. when T591A discovery is needed). ConnId picks up inherited
`@ConfigurationProperty` getters, so each connector's config schema = base props (+ its own). Property
`order` ints are preserved across the split, so existing `SapConnector` resources are unaffected.

**JCo connection.** `CustomDestinationDataProvider` is registered once with the JCo `Environment`;
`AbstractSapConfiguration.getDestinationProperties()` produces the JCo destination properties (direct or
load-balanced logon, plus optional **SNC** / **x509** certificate auth instead of a password).

**Object classes** the schema exposes, and how `executeQuery` routes them (the first two are
`SapConnector`-only, via the UM hooks; the last two are shared by **both** connectors, in the base):
- **Account** *(SapConnector only)* — SAP users via the `BAPI_USER_*` family (`BAPI_USER_GETLIST`,
  `BAPI_USER_GET_DETAIL`, `BAPI_USER_CREATE1`, `BAPI_USER_CHANGE`, lock/unlock, password, role/profile
  assign…). The ConnId class name is `__ACCOUNT__` by default, or `USER` when `useNativeClassNames=true`
  (`SapConfiguration.getAccountClassName()` is the single source of truth for this comparison; the base
  `AbstractSapConfiguration.getAccountClassName()` returns `__ACCOUNT__`, which never matches an alias).
- **`PROFILE`** *(SapConnector only)* — SAP profiles.
- **Table-backed classes** — one ConnId object class per `tables` alias (e.g. `AGR_DEFINE as
  ACTIVITYGROUP` → object class `ACTIVITYGROUP`).
- **Function-module-backed classes** — one per `functionModules` alias, read via a custom Z read FM,
  optionally synced via a trigger FM.

**Alias, not table, is the key.** Throughout `AbstractSapConfiguration` the maps (`tableNames`, `tableKeys`,
`tableIgnores`, `tableMetadatas`, `tableWhere`, sub-tables, FM metadata) are keyed by the **alias =
ConnId object class**, never by the SAP table name. The same SAP table can therefore back several
object classes with different WHERE clauses (`AGR_DEFINE as ACTIVITYGROUP` vs `AGR_DEFINE as
AUDITROLES WHERE …`). Aliases must be unique across `tables` and `functionModules`.

### The configuration mini-languages

Several connector features are driven by string-array properties with their own grammar (all
documented in detail in the Javadoc on the corresponding fields in `AbstractSapConfiguration`, except
`tableParameterNames` which is SAP-UM-only and lives on `SapConfiguration`). When changing parsing,
that Javadoc is the spec and the `*ParsingTest` classes are the guard:

- **`tables`** — defines table object classes. Two modes, selected by **`tableReadFunction`** (whose
  default is **`RFC_GET_TABLE_ENTRIES`** for `SapConnector`/SAP-UM but **`RFC_READ_TABLE`** for
  `SapGenericConnector` and `SapHCMConnector`, set in their config constructors):
  - `RFC_GET_TABLE_ENTRIES` (legacy): positional `TABLE as ALIAS=COL:len:KEY|IGNORE,...`;
    column lengths are mandatory.
  - `RFC_READ_TABLE` / `BBP_RFC_READ_TABLE` / a custom Z-FM with the same interface: self-describing.
    Lengths come from SAP DDIC, keys default to the DDIC primary key (MANDT excluded), `:len` is
    ignored, `:KEY` overrides the key, `:IGNORE` drops a column, and an optional trailing
    `WHERE <clause>` is passed as OPTIONS. RFC_READ_TABLE DDIC structure + key lookups are **cached
    per connector instance** (`tableStructureCache` / `tableKeyCache`, cleared in `dispose()`).
- **`subTables`** — extra related tables fetched per root row, emitted as a virtual attribute in
  `XML` or `TSV` form. Joined to the root via `MATCH` columns or a `WHERE` referencing
  `<rootAlias>.<field>`.
- **`functionModules`** — `<READ_FM> as <ALIAS> keys <keySpec>,... [trigger <TRIGGER_FM>]`. Output
  table fields become multi-valued attributes named `<logicalTable>.<fieldName>`; the trigger FM drives
  `sync()`. The `<logicalTable>` comes from the `mapFunctionModuleTableName` hook (identity by default;
  the HCM connector strips a `<prefix>_`), and the per-table read/write shape from the
  `planFunctionModuleTable` hook (flat & read-only by default; the HCM connector pivots `PA0105` — see
  below). The shared row-grouping for a table lives in `AbstractSapConnector.collectTableAttributes`
  (unit-tested in `SapHCMTranslationTest`).
- **`associations`** — native ConnId `ConnectorObjectReference` associations:
  `<srcClass>.<srcField> -> <tgtClass>.<tgtField> as <NAME> [with <fields>...]`.
  Empty (default) keeps the legacy behaviour where roles/profiles/groups are only multi-valued
  XML/key string attributes; each line adds a native reference attribute on top.
  On `USER.ACTIVITYGROUPS`, `with FROM_DAT, TO_DAT` makes each value an object of its own; see "SAP role assignments".
- **`tableParameterNames`** — which `BAPI_USER_*` table parameters (`PROFILES`, `ACTIVITYGROUPS`,
  `GROUPS`, …) are surfaced as multi-valued account attributes; values are restricted to
  `SapConnector.TABLETYPE_PARAMETER_LIST`.

**Supporting classes:** `SapFilter` + `SapBasicFilterTranslator` / `SapAccountFilterTranslator`
(filter translation), `Table` / `Item` / `TableColumnDefinition` / `ReadTableStructure` /
`SubTableMetadata` / `AssociationSpec` / `FmTablePlan` (parsed metadata + row marshalling).

### SAP role assignments (`SapConnector`)

`BAPI_USER_ACTGROUPS_ASSIGN` always replaces the complete list of a user, so every role change goes through one path:

- **`AccountDeltas`** splits the deltas of `updateDelta` into role changes and other attributes. midPoint uses
  `UpdateDeltaOp` for all user attributes; `UpdateOp` stays for other callers and uses the same write path.
- **`RoleAssignmentPlanner`** (no JCo, unit-tested) applies the change to the rows just read from SAP and returns the
  complete list. An assignment (`RoleAssignment`) is identified by role + from + to. Rows with `ORG_FLAG` are never
  sent back. A requested direct assignment that equals a row from a composite role (`C`) is sent, and SAP makes it direct;
  one that equals a row from HR (`X`) is not, because SAP ignores it.
- After the commit, the connector reads the rows again and fails if they differ from the plan.
- Every `BAPI_USER_GET_DETAIL` call must send a blank `CACHE_RESULTS` (`readUserDetail`), otherwise SAP returns old data.
- **`RoleAssignmentObject`** builds the embedded class `USER_<NAME>` for an association with dates. Its UID is
  `user|role|from|to`. It is a `ConnectorObjectReference` to a full object, not an `EmbeddedObject`: midPoint 4.11.2 does
  not link the role inside an `EmbeddedObject` to its shadow.
- `examples/midgie/sap-um/` holds the midPoint configuration for both directions, as a resource template for midgie.
  `SapRoleAssignmentResourceLiveTest` uses the same files. It works around several limits of 4.11.2, so read the
  `documentation` elements before changing a mapping. `function-library-sap-role-assignments.xml` tells assignments from
  business roles and direct ones apart; import it before the resource. Limits for users are in `README.md`.

### SAP HCM specifics (`SapHCMConnector`)

The HCM connector is **convention-driven** — there is no per-subtype/per-field write config:

- **Object class `P` is the person type, by definition.** The `functionModules` alias declared `as P`
  (e.g. `Z_IDM_READ_P as P keys PERNR,OBJID trigger Z_IDM_TRIGGER_P`) is the one made writable for IT0105.
  `P`'s `Uid` = PERNR. Use `keys PERNR,OBJID` because `Z_IDM_READ_P` also returns an OM relations table
  (`E_PA1001`) keyed by `OBJID`, not `PERNR`; for a person `OBJID == PERNR`, so grouping stays coherent.
  `S`/`O`/`C`/… are ordinary read-only FM classes (keyed by `OBJID`).
- **Table-name prefix convention.** FM export tables are named after the infotype's backing DB table
  (`PA0105`, `HRP1001`) and may carry a leading `<prefix>_` (e.g. `E_PA0105`).
  `mapFunctionModuleTableName` strips it (everything after the last `_`; HCM infotype tables never
  contain `_`), so attributes read `PA0105.<…>` regardless of the FM's export-table naming.
- **PA0105 pivot + payload/metadata split.** `planFunctionModuleTable` pivots `PA0105` on the `P` class
  by `SUBTY`, so attributes are `PA0105.<SUBTY>.<PAYLOAD_FIELD>` (e.g. `PA0105.0010.USRID_LONG`,
  `PA0105.0001.USRID`). Record key/validity **metadata** (`HIDDEN_METADATA_FIELDS` =
  `MANDT, PERNR, OBJID, SUBTY, OBJPS, SPRPS, BEGDA, ENDDA, SEQNR`) is hidden from the schema (still read
  by the connector); each value instead carries its own validity as an `<item>` **envelope**
  (`<item><USRID>…</USRID><BEGDA>…</BEGDA><ENDDA>…</ENDDA></item>`, the ACTIVITYGROUPS FROM_DAT/TO_DAT
  pattern), so time-sliced records stay coherent through midPoint's set semantics. Hiding + enveloping are
  generic `FmTablePlan` options applied to **every** HCM infotype table (flat ones like `PA0001` too);
  only `USRID`/`USRID_LONG` on `PA0105` are writable, the midPoint mapping picking which (both map to the
  BAPI's `COMMUNICATIONID`). **Never use `:` in attribute names** — midPoint maps each to an `ri:` XML
  NCName, which allows `.` but forbids `:`.
- **Subtype source.** The pivot's subtype set comes from the optional **`infotype105Subtypes`** config if
  set (then HCM runs over the BAPIs alone — no `RFC_READ_TABLE`); otherwise it is read from SAP
  customizing **`T591A`** (`INFTY='0105'`) at schema time via the shared `readTableData()` — which is why
  `SapHCMConfiguration.validate()` requires `RFC_READ_TABLE` mode only in that fallback case. A T591A read
  failure degrades to "no writable IT0105 attributes" (logged) rather than failing `init()`.
- **IT0105 write (`UpdateDeltaOp`).** Each delta value on `PA0105.<SUBTY>.{USRID,USRID_LONG}` is a full
  record — an `<item>` envelope (value + `BEGDA`/`ENDDA`) or a plain value with default validity
  (`BEGDA=today`, `ENDDA=99991231`). `SapHCMConnector.parseValue` handles both. The connector maps delta
  **direction** to a `BAPI_EMPLCOMM_*` call and lets SAP enforce the subtype's time constraint:
  add/replace → `BAPI_EMPLCOMM_CREATESUCCESSOR` (SAP auto-delimits the prior record for TC2); remove →
  `BAPI_EMPLCOMM_GETLIST` to find the open record, then `BAPI_EMPLCOMM_DELIMIT` (or `BAPI_EMPLCOMM_DELETE`
  for a same-day / future-dated record; delimit defaults to today-1). Writes are wrapped in
  `BAPI_EMPLOYEET_ENQUEUE`/`DEQUEUE` and (when `useTransaction`) `JCoContext` +
  `BAPI_TRANSACTION_COMMIT`/`ROLLBACK`. These BAPIs return a `RETURN` **structure** (not table), so the
  connector checks it directly rather than via `parseReturnMessages`. Note: midPoint's REST modify cannot
  express a dotted attribute path, so IT0105 writes are driven from mappings/GUI; the direct-connector
  path is covered by `SapHCMWriteLiveTest`.

## Docker test rig (`docker/`)

A self-contained midPoint + PostgreSQL 17 stack for exercising the connector end-to-end through the
midPoint GUI/REST. See `docker/README.md` for the full workflow; the essentials:

```bash
docker compose -f docker/docker-compose.yml up -d   # start midPoint + DB
docker/deploy-connector.sh                          # mvn package + docker cp bundle/JCo + refresh connectors + restart
```

- `MP_VER`, `PG_VER` (complete image tags) and `MP_PORT` can be set in `docker/.env` or in the shell. Each `MP_VER` has its
  own volumes, so 4.10 and 4.11 can be tested in turn.
- **JCo for the container is the Linux build** and must be dropped into `docker/jco/`
  (`sapjco3.jar` + `libsapjco3.so`, both git-ignored). Without it midPoint starts but the connector
  cannot instantiate.
- Bundles/JCo are **not bind-mounted** (single-file bind mounts are flaky on Colima/Docker Desktop on
  macOS); `deploy-connector.sh` `docker cp`s them in and restarts the server.
- The deploy also renders `docker/connector-template.xml` from `test.properties` — **every** non-`test.*`
  key becomes a `<cfg:KEY>` property (single source of truth for connection + table settings;
  `r3name`→`systemId`, `password`→encrypted `clearValue`, `;`-separated values become repeated
  elements). `SapResourceLiveTest` then drives this rig over REST.
- **Before the restart** the deploy DELETEs the bundle's SAP `ConnectorType` objects via REST. midPoint
  builds a connector's configuration schema once per connector key (bundle + **version** + class) and
  does not rebuild it on restart while the version is unchanged (a `-SNAPSHOT`), so without this a config
  change in a rebuilt bundle would stay invisible. On restart midPoint rediscovers the connectors and
  regenerates their schema from the new JAR; the template's filter-based `connectorRef` re-resolves to
  the rediscovered object. Best-effort (skipped if midPoint is down).

## Platform notes

- Shell scripts target **macOS/BSD** as well as Linux: use `grep -E` (BSD grep has no `\|`), and
  `deploy-connector.sh` disables bash `patsub_replacement` so `&` stays literal during XML escaping.
- Files contain `.DS_Store` noise; ignore it.
