# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A ConnId (Tirasa Identity Connector Framework) connector that lets **midPoint** (and any
IGA built on ConnId) provision and read **SAP ERP** users, roles, profiles, groups and arbitrary
SAP tables. It talks to SAP over **SAP JCo** (the Java Connector) using BAPI/RFC function modules —
there is no direct DB access. Built on Evolveum's `connector-parent`; the published artifact is a
connector *bundle* JAR consumed by midPoint at runtime.

Upstream docs: https://docs.evolveum.com/connectors/connectors/com.evolveum.polygon.connector.sap.SapConnector/

## Build, test, run

```bash
mvn package                       # build the connector bundle JAR into target/ (runs tests)
mvn package -DskipTests           # build only
mvn test                          # run all tests
mvn test -Dtest=SapTableParsingTest          # one test class
mvn test -Dtest=SapTableParsingTest#methodName   # one test method
```

- **Java 17**, Maven, parent `com.evolveum.polygon:connector-parent:1.5.2.0`.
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

## Architecture

Two classes carry almost everything:

- **`SapConnector`** implements the ConnId SPI: `PoolableConnector, TestOp, SchemaOp,
  SearchOp<SapFilter>, CreateOp, DeleteOp, UpdateOp, SyncOp, ScriptOnConnectorOp`. It builds the
  schema, dispatches `executeQuery`/`create`/`update`/`delete`/`sync` by object class, and does all
  JCo calls (BAPI invocation, structure/table marshalling).
- **`SapConfiguration`** holds every `@ConfigurationProperty` and, in `validate()`, parses the
  string-array config knobs into the lookup maps the connector uses. `validate()` re-runs the
  `parse*` methods idempotently (they `clear()` first), so calling it twice is safe.

**JCo connection.** `CustomDestinationDataProvider` is registered once with the JCo `Environment`;
`SapConfiguration.getDestinationProperties()` produces the JCo destination properties (direct or
load-balanced logon, plus optional **SNC** / **x509** certificate auth instead of a password).

**Object classes** the schema exposes, and how `executeQuery` routes them:
- **Account** — SAP users via the `BAPI_USER_*` family (`BAPI_USER_GETLIST`, `BAPI_USER_GET_DETAIL`,
  `BAPI_USER_CREATE1`, `BAPI_USER_CHANGE`, lock/unlock, password, role/profile assign…). The ConnId
  class name is `__ACCOUNT__` by default, or `USER` when `useNativeClassNames=true`
  (`SapConfiguration.getAccountClassName()` is the single source of truth for this comparison).
- **`PROFILE`** — SAP profiles.
- **Table-backed classes** — one ConnId object class per `tables` alias (e.g. `AGR_DEFINE as
  ACTIVITYGROUP` → object class `ACTIVITYGROUP`).
- **Function-module-backed classes** — one per `functionModules` alias, read via a custom Z read FM,
  optionally synced via a trigger FM.

**Alias, not table, is the key.** Throughout `SapConfiguration` the maps (`tableNames`, `tableKeys`,
`tableIgnores`, `tableMetadatas`, `tableWhere`, sub-tables, FM metadata) are keyed by the **alias =
ConnId object class**, never by the SAP table name. The same SAP table can therefore back several
object classes with different WHERE clauses (`AGR_DEFINE as ACTIVITYGROUP` vs `AGR_DEFINE as
AUDITROLES WHERE …`). Aliases must be unique across `tables` and `functionModules`.

### The configuration mini-languages

Several connector features are driven by string-array properties with their own grammar (all
documented in detail in the Javadoc on the corresponding fields in `SapConfiguration`). When changing
parsing, that Javadoc is the spec and the `*ParsingTest` classes are the guard:

- **`tables`** — defines table object classes. Two modes, selected by **`tableReadFunction`**:
  - `RFC_GET_TABLE_ENTRIES` (default, legacy): positional `TABLE as ALIAS=COL:len:KEY|IGNORE,...`;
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
  table fields become multi-valued attributes named `<tableName>.<fieldName>`; the trigger FM drives
  `sync()`.
- **`associations`** — native ConnId 1.6 `ConnectorObjectReference` associations:
  `<srcClass>.<srcField> -> <tgtClass>.<tgtField> as <NAME> [with <fields>...]`.
  Empty (default) keeps the legacy behaviour where roles/profiles/groups are only multi-valued
  XML/key string attributes; each line adds a native reference attribute on top.
- **`tableParameterNames`** — which `BAPI_USER_*` table parameters (`PROFILES`, `ACTIVITYGROUPS`,
  `GROUPS`, …) are surfaced as multi-valued account attributes; values are restricted to
  `SapConnector.TABLETYPE_PARAMETER_LIST`.

**Supporting classes:** `SapFilter` + `SapBasicFilterTranslator` / `SapAccountFilterTranslator`
(filter translation), `Table` / `Item` / `TableColumnDefinition` / `ReadTableStructure` /
`SubTableMetadata` / `AssociationSpec` (parsed metadata + row marshalling).

## Docker test rig (`docker/`)

A self-contained midPoint + PostgreSQL 17 stack for exercising the connector end-to-end through the
midPoint GUI/REST. See `docker/README.md` for the full workflow; the essentials:

```bash
docker compose -f docker/docker-compose.yml up -d   # start midPoint + DB
docker/deploy-connector.sh                          # mvn package + docker cp bundle/JCo + restart
```

- Versions and the GUI host port are pinned in `docker/.env` (`MP_VER`, `PG_VER`, `MP_PORT`).
- **JCo for the container is the Linux build** and must be dropped into `docker/jco/`
  (`sapjco3.jar` + `libsapjco3.so`, both git-ignored). Without it midPoint starts but the connector
  cannot instantiate.
- Bundles/JCo are **not bind-mounted** (single-file bind mounts are flaky on Colima/Docker Desktop on
  macOS); `deploy-connector.sh` `docker cp`s them in and restarts the server.
- The deploy also renders `docker/connector-template.xml` from `test.properties` — **every** non-`test.*`
  key becomes a `<cfg:KEY>` property (single source of truth for connection + table settings;
  `r3name`→`systemId`, `password`→encrypted `clearValue`, `;`-separated values become repeated
  elements). `SapResourceLiveTest` then drives this rig over REST.

## Platform notes

- Shell scripts target **macOS/BSD** as well as Linux: use `grep -E` (BSD grep has no `\|`), and
  `deploy-connector.sh` disables bash `patsub_replacement` so `&` stays literal during XML escaping.
- Files contain `.DS_Store` noise; ignore it.
