package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;

/**
 * CWBA-624a as installed: Kettle starts with {@code plugins/helix-connectors-kettle} (this plugin, packaged) and
 * {@code plugins/connector-h2kit/connectors/h2kit} (a connector package's PDI part). Neither this plugin, nor
 * helix-plugin-core, nor the H2 driver is on the class path: Kettle finds the plugin, the plugin finds the connector,
 * and a connection of the connector's type connects.
 */
class KettlePluginFolderIT {

  @TempDir
  static Path work;

  @BeforeAll
  static void kettle() throws Exception {
    assertThrows( ClassNotFoundException.class,
      () -> Class.forName( "com.crosswalkdata.helix.connectors.kettle.ConnectorTypes" ) );
    assertThrows( ClassNotFoundException.class,
      () -> Class.forName( "org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry" ) );

    Path plugins = work.resolve( "plugins" );
    Path self = Files.createDirectories( plugins.resolve( "helix-connectors-kettle" ) );
    Path jar = Path.of( System.getProperty( "plugin.jar" ) );
    Files.copy( jar, self.resolve( jar.getFileName() ) );
    Path lib = Files.createDirectories( self.resolve( "lib" ) );
    try ( var s = Files.list( Path.of( System.getProperty( "plugin.lib" ) ) ) ) {
      for ( Path p : s.toList() ) {
        Files.copy( p, lib.resolve( p.getFileName() ), StandardCopyOption.REPLACE_EXISTING );
      }
    }
    TestConnectors.jdbc( plugins, "h2kit", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      TestConnectors.driverJar( "h2-" ) );
    TestConnectors.jdbc( plugins, "pgkit", "POSTGRESQL", "org.postgresql.Driver",
      "jdbc:postgresql://{host}:{port}/{database}", "jdbc:postgresql:", TestConnectors.driverJar( "postgresql-" ) );

    System.setProperty( Const.PLUGIN_BASE_FOLDERS_PROP, plugins.toString() );
    KettleEnvironment.init( false );
  }

  @AfterAll
  static void done() {
    KettleEnvironment.shutdown();
  }

  @Test
  void kettleRegistersTheConnectorTypeAtStartAndConnectsThroughIt() throws Exception {
    assertNotNull( PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, "CONNECTOR_H2KIT" ),
      "the lifecycle plugin registered no type for the h2kit connector" );
    DatabaseMeta meta = new DatabaseMeta( "h2kit", "CONNECTOR_H2KIT", "Native", "", "mem:it;DB_CLOSE_DELAY=-1", "",
      "sa", "" );
    assertTrue( meta.getURL().startsWith( "jdbc:helix-connection:CONNECTOR_H2KIT@${HELIX_RUN_ID}/h2kit/" ), meta.getURL() );
    // CWBA-624c: Spoon finds the repository hook in the plugin folder by its annotation
    assertNotNull( PluginRegistry.getInstance().getPlugin(
      org.pentaho.di.core.extension.ExtensionPointPluginType.class, "HelixConnectorsRepositoryChanging" ),
      "the designer's repository hook is registered" );
    // CWBA-624e: the steps of native connectors
    for ( String id : new String[] { "HelixConnectorInput", "HelixConnectorOutput" } ) {
      assertNotNull( PluginRegistry.getInstance().getPlugin( org.pentaho.di.core.plugins.StepPluginType.class, id ), id );
    }
    // CWBA-624d: the run grant hooks for workers
    for ( String id : new String[] { "HelixRunGrantStep", "HelixRunGrantJobStart", "HelixRunGrantTransFinish",
      "HelixRunGrantJobFinish" } ) {
      assertNotNull( PluginRegistry.getInstance().getPlugin(
        org.pentaho.di.core.extension.ExtensionPointPluginType.class, id ), id );
    }
    assertEquals( "CONNECTOR_H2KIT",
      PluginRegistry.getInstance().getPluginId( DatabasePluginType.class, meta.getDatabaseInterface() ) );
    Database db = new Database( null, meta );
    try {
      db.connect();
      assertEquals( 7L, db.getOneRow( "SELECT 3 + 4 AS N" ).getInteger( "N", 0 ) );
    } finally {
      db.disconnect();
    }
  }

  /**
   * A connector that reuses Kettle's PostgreSQL SQL, against a real PostgreSQL: CI runs one as a service and sets
   * HELIX_TEST_PG_HOST, _PORT, _DB, _USER and _PASSWORD. Skipped elsewhere.
   */
  @Test
  void aPostgreSqlConnectorRunsWithKettlesPostgreSqlSql() throws Exception {
    String host = System.getenv( "HELIX_TEST_PG_HOST" );
    assumeTrue( host != null && !host.isBlank(), "no PostgreSQL for this run (HELIX_TEST_PG_HOST)" );
    DatabaseMeta meta = new DatabaseMeta( "pgkit", "CONNECTOR_PGKIT", "Native", host,
      System.getenv( "HELIX_TEST_PG_DB" ), System.getenv().getOrDefault( "HELIX_TEST_PG_PORT", "5432" ),
      System.getenv( "HELIX_TEST_PG_USER" ), System.getenv( "HELIX_TEST_PG_PASSWORD" ) );
    assertEquals( "org.postgresql.Driver", meta.getDriverClass() );
    Database db = new Database( null, meta );
    try {
      db.connect();
      db.execStatement( "CREATE TABLE IF NOT EXISTS helix_it ( id INT PRIMARY KEY, name VARCHAR(20) )" );
      db.execStatement( "DELETE FROM helix_it" );
      db.execStatement( "INSERT INTO helix_it VALUES ( 1, 'Ann' ), ( 2, 'Bo' )" );
      assertEquals( 2L, db.getOneRow( "SELECT COUNT(*) AS n FROM helix_it" ).getInteger( "n", 0 ) );
      // Kettle's PostgreSQL type, not the generic one, makes the SQL: its sequence statement runs on PostgreSQL
      db.execStatement( "CREATE SEQUENCE IF NOT EXISTS helix_it_seq" );
      String next = meta.getDatabaseInterface().getSQLNextSequenceValue( "helix_it_seq" );
      assertTrue( next.contains( "nextval" ), next );
      assertNotNull( db.getOneRow( next ) );
    } finally {
      db.disconnect();
    }
  }
}
