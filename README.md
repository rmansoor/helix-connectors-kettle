# Helix connectors for Kettle

The Kettle side of Helix connector plugins (CWBA-624). One Kettle plugin that gives Kettle (Spoon, Pan, Kitchen, Carte
and the Helix server's own Kettle) a **database type per installed JDBC connector**. Kettle loads each connector's
driver from that connector's own class loader, so no driver goes in Kettle's `lib` folder.

Built for Kettle helix/11.1 only. Apache License 2.0.

## How it works

- A connector plugin's PDI part installs as `plugins/<plugin>/connectors/<id>/connector.json`, with the driver and its
  jars in `lib/`: the same layout as on the server.
- At Kettle's start, this plugin (`plugins/helix-connectors-kettle`) finds those folders under Kettle's plugin folders
  and loads them with helix-plugin-core's `ConnectorRegistry`, each connector in its own class loader.
- For each JDBC connector it registers a Kettle database type with the id `CONNECTOR_<ID>`, the platform's connection
  type for that connector, so a connection saved on the server is the same type in a transformation.
- The type keeps the SQL of the Kettle type the connector names in `jdbc.kettleType` (POSTGRESQL, MYSQL, ORACLE, …;
  see `KettleTypes`). Any other value uses Kettle's generic SQL.
- The URL is Kettle's own for that type when the connector's driver accepts it; otherwise the connector's
  `urlTemplate`, filled from the host, port and database, then the connection's `HELIX_CONNECTOR.<property>`
  attributes, then each property's default. The driver is never given a URL without one of the connector's
  `urlPrefixes`.
- A connector that can't load is logged and left out; Kettle starts either way.

### The server's connectors on its bundled worker (CWBA-799)

A worker on the same machine as its server (the bundled Tray worker) can load the server's installed connectors
instead of having copies of its own: set `HELIX_CONNECTOR_FOLDERS` (a system property or environment variable; several
folders separated by the path separator) to the server's `pentaho-solutions/system`.

- Only `<plugin>/connectors/<id>/connector.json` and that connector's `lib/*.jar` are read. Nothing else under the
  server's folder is: it holds the server's secrets and settings.
- A plugin the server turned off or is removing (`.helix-disabled`, `.plugin-manager-delete`, `.kettle-ignore`) gives
  no connector.
- A connector loads only when its files match the checksums its package installed (`.helix-files.sha256`, written by
  the plugin manager). It is copied, checked, into the worker's own folder (`<KETTLE_HOME>/.kettle/helix-connectors/
  server-copies/<pid>`) and loaded from there. A plugin installed by hand or before the checksums were kept loads
  nothing here; install it again with the plugin manager.
- Every `HELIX_CONNECTOR_RESCAN_SECONDS` (30 by default; 0 turns it off) the worker looks at the folders' listings and
  marker files again, never at file contents. A plugin installed since is added. The types of a plugin turned off or
  removed since are taken back, so new runs can't use them; runs already going keep their connections. A plugin turned
  on again, or changed in place, applies at the worker's next start.
- `HELIX_CONNECTOR_PLUGINS` (CWDI-392, optional): only these plugin folders are looked at, so the worker needn't be able
  to list the server folders, as when it runs under its own account. Plugin folder names separated by commas, or
  `@<file>` with one name per line (`#` starts a comment), read again at each look so the list can change while the
  worker runs. Unset, every plugin folder is listed, as before.
- A connector whose driver the customer supplies keeps waiting for it here, and a run gets it from the server through
  its grant, as on any worker. The worker is not pointed at the server's `connector-drivers` folder.

### A connector type a worker on another machine lacks (CWBA-802)

When a run's pipeline names a connector type this worker doesn't have, the Tray plugin calls the Kettle extension
point `HelixConnectorTypesMissing` before it gives up. `FetchMissingConnectors` then asks the Helix server that sent the
run, with the run's grant, for the plugin that gives the type (`POST api/grants/v1/connectors`), and fetches its
`connector.json` and lib jars.

- **What the server gives:** only a plugin that is installed and in use there, and only when the run's grant covers a
  connection of that connector. Each file must have the SHA-256 the server named, or nothing is kept.
- **Where it goes:** `<KETTLE_HOME>/.kettle/helix-connectors/fetched/<server>/<plugin>-<version>-<checksums>/<plugin>`.
  The connector loads under its own class loader, and the pipeline is loaded again.
- **Plain http:** refused unless `HELIX_CONNECTOR_FETCH_ALLOW_HTTP=Y` is set on the worker (system property or
  environment).
- **When it is refused:** a plugin turned off or removed on the server is named as such in the run's reason.

Customer-installed drivers keep their own path (CWBA-772).

### Built-in types inside the server (CWBA-998)

Kettle inside the Helix server has no JDBC driver of its own: none of the jars under
`pentaho-solutions/system/kettle` registers or holds one. Its built-in types found their drivers in the server's
`WEB-INF/lib` and `tomcat/lib`, and Helix 1.1 keeps only the platform's own there (CWBA-631). So inside the server, a
connection of a built-in type that a connector replaces uses that connector (`ConnectorTypes.REPLACED_TYPES`, the same
table as the platform's connections upgrade, CWBA-999):

| Built-in type | Connector |
|---|---|
| POSTGRESQL | postgresql |
| GREENPLUM | greenplum |
| REDSHIFT | redshift |
| MSSQLNATIVE, MSSQL | sqlserver |
| AZURESQLDB | azuresql |
| MYSQL | mysql |
| MARIADB | mariadb |
| SNOWFLAKEHV | snowflake |
| GOOGLEBIGQUERY | bigquery-jdbc |
| DATABRICKS | databricks |
| SQLITE | sqlite |
| EXASOL4 | exasol |
| VERTICA, VERTICA5 | vertica |

- The type keeps its id and Kettle's SQL for it (bulk loaders still see, for example, a `PostgreSQLDatabaseMeta`), and
  takes the connector's driver from the connector's class loader. A transformation and its XML don't change.
- When that connector isn't installed, connecting fails with "…the connector &lt;id&gt; replaces on this server; install
  it (Administration > Plugins)". It never falls back to the PostgreSQL driver the server keeps for its own databases.
- Other built-in types (Oracle, DB2, HSQLDB, H2, …) stay Kettle's own.
- Only inside the server (the host's connectors). The PDI designer and Carte keep Kettle's types and their own `lib/`
  (CWDI-348). When the server's connectors go, Kettle's own types come back.

### Connections by name

A connection of a connector's type opens through a reference to its name. Where its details come from depends on
where the transformation runs:

- **Inside the Helix server:** from the server's saved connection of that name, read as the run's user. A scheduled
  run uses its owner.
- **In the PDI designer signed in to a Helix server's repository:** from that server. The designer asks
  `POST api/connectors/v1/connections/resolve` as the signed-in user, with their password or browser sign-in. The
  server answers only for connections that user may use. The details stay in memory, and the transformation and its
  file keep only the name.
- **On a Tray or Carte worker, for a run the Helix server sent:** from the server, through the run's grant (CWBA-624d).
  The run carries `HELIX_RUN_GRANT`, `HELIX_RUN_ID` and `HELIX_SERVER_URL`. The connection's URL carries
  `${HELIX_RUN_ID}`, which Kettle fills in from the step's variables, so the driver knows which run's grant to use.
  - The first call binds the grant to a key made for the run. Binding uses the grant up; every later call is signed
    with that key.
  - The server answers as the run's owner, for the connections the grant covers.
  - A connection whose "Usable by workers" switch is off is refused.
  - Plugins get a run's client with `WorkerGrants.client(variables)`.
- **Anywhere else, or when the server has no such connection for that user:** from the connection's own host,
  database and settings.

Customer-supplied drivers (connectors with `"driver": {"source": "customer"}`) come from the folder named by
`HELIX_CONNECTOR_DRIVERS` (system property or environment variable), by default `connector-drivers` next to the first
plugins folder, one folder per connector id.

### Connector input and Connector output (native connectors)

Native connectors (not JDBC) get two steps:

- **Connector input** reads a table of a connection, all of its columns or the ones named, optionally up to a number
  of rows.
- **Connector output** writes the incoming rows to a table: appended, replacing the table's rows, or upserted on the
  key columns named, as the connector allows. The rows pass on unchanged.

Both steps keep only the connection's name, the table and their options; never a setting or secret of the
connection. Where the connection comes from:

- **Inside the Helix server:** the server's native connections, for the user the transformation runs as. The
  connection must be shared with that user for reading (input) or writing (output).
- **On a Tray or Carte worker:** the server, through the run's grant, as the run's owner.
- **In the PDI designer signed in to a Helix repository:** the server, as the signed-in user, with
  `POST api/connectors/v1/connections/native`.

**In a Helix data service scan (CWDI-511)**, the Tray worker hands the Connector input that feeds the service the
scan's columns, filters and row limit before the run, through the step's `applyPushDown(json, variables)`. The read
then asks the connector for only those columns and adds the filters (combined with AND) to its request, and the
smaller of the step's own limit and the scan's. A connector returns exactly the rows a request asks for, pushing to
its source what it can and filtering the rest itself. Left to the data services engine, and named in the worker's log
without their values:

- OR filters and prefix matches (a connector read takes AND and plain comparisons only);
- a value that doesn't convert exactly to the column's type (2.5 on a whole-number column, times, binary);
- `<>`, `<`, `<=`, `>`, `>=` on text, because a source may compare text by a case- or accent-insensitive collation;
- the row limit when a text filter was handed over, because such a source may return extra rows the engine drops.

The engine applies the whole query to the rows anyway; what is left out costs speed, never correctness. The
filters and limit are for that run only and are never saved with the transformation.

The connector itself must be installed where the step runs (the server's connectors inside the server, this plugin's
folders elsewhere). A connection whose "Usable by workers" setting is off is refused outside the server.

**Database (JDBC) connectors use Kettle's own database steps, not these two.** A JDBC connector's connection is a
Kettle database connection of the connector's type, so read it with **Table input** and write it with **Table output**
(append; tick "Truncate table" to replace the rows), **Insert/Update** (upsert on key columns) or **Synchronize after
merge**. Those steps already handle each database's SQL. Choosing a database connection in Connector input or Connector
output fails with a message that names the step to use instead, both when the transformation is checked and when it
runs.

### Their dialogs in the PDI designer (helix-connectors-kettle-ui)

`ui/` is a separate build, so this plugin itself never needs kettle-ui or SWT. Copy
`ui/target/helix-connectors-kettle-ui-<version>.jar` into the designer's `plugins/helix-connectors-kettle/` folder,
next to this plugin's jar; Spoon loads the dialogs through the plugin's class loader. Workers and the server don't
need it.

Signed in to a Helix repository, the dialogs list what the server shares with you (data-access's
`api/v2/connector-connections/shared`), never a setting or a secret:

- **Connector input:** the connection (shared with you for reading), the table from the connection's browse (its
  namespace filled in), the columns (**Get columns...**, all when empty), a row limit, and **Preview** of the first
  rows from the server.
- **Connector output:** the connection (shared with you for writing), the table, the write mode (only the modes the
  connector declares: APPEND with `write`, REPLACE with `replace`, UPSERT with `upsert`) and, for UPSERT, the key
  columns.

Without a Helix repository the fields still take names and variables by hand.

Build: `mvn install` here first, then `mvn package` in `ui/` (needs `kettle-ui-swt`).

## Install

Unzip `helix-connectors-kettle-<version>-plugin.zip` into Kettle's `plugins` folder, then install connector plugins'
PDI parts next to it.

## Build

    mvn verify

Kettle 11.1 and helix-plugin-core come from the GitHub Packages registry (see `.github/workflows/build.yml` for the
settings). The unit tests run on H2. `KettlePluginFolderIT` installs the packaged plugin into a Kettle plugins folder
and starts Kettle with neither the plugin nor its driver on the class path; with `HELIX_TEST_PG_*` set it also runs
against PostgreSQL.

The classes in `types/` are generated by `scripts/gen-types.py`. To add a Kettle type, add it there and run it.

<!-- CWDI-608 probe: docs-only change, do not merge -->
