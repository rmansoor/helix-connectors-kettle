package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.RowMetaAndData;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.database.MySQLDatabaseMeta;
import org.pentaho.di.core.database.OracleDatabaseMeta;
import org.pentaho.di.core.database.PostgreSQLDatabaseMeta;
import org.pentaho.di.core.exception.KettleDatabaseException;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;
import com.crosswalkdata.helix.connectors.kettle.types.PostgreSqlConnector;

/**
 * CWBA-998: inside the server, a connection of a built-in type (POSTGRESQL) uses the connector that replaces it: its
 * driver and Kettle's SQL of the type, under the type's own id; a type whose connector isn't installed (MYSQL) says
 * which connector to install. Kettle's own types come back when the host's connectors go. The connector here is H2's
 * driver installed as "postgresql", so the test needs no PostgreSQL.
 */
class BuiltInTypesTest {

  @TempDir
  static Path work;

  private static PluginInterface kettlesPostgres;

  @BeforeAll
  static void kettle() throws Exception {
    KettleEnvironment.init( false );
    kettlesPostgres = PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, "POSTGRESQL" );
    ConnectorTypes.register( List.of( work.resolve( "no-plugins" ) ), null );
  }

  @AfterAll
  static void done() {
    ConnectorTypes.unregister();
  }

  private static ConnectorRegistry host() throws Exception {
    Path plugins = work.resolve( "host-plugins" );
    if ( !java.nio.file.Files.exists( plugins ) ) {
      TestConnectors.jdbc( plugins, "postgresql", "POSTGRESQL", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
        TestConnectors.driverJar( "h2-" ) );
    }
    return ConnectorRegistry.loadPlugins( List.of( plugins.resolve( "connector-postgresql" ) ), null,
      ConnectorRegistry.Options.defaults() );
  }

  @Test
  void insideTheServerABuiltInTypeUsesItsConnector() throws Exception {
    ConnectorRegistry host = host();
    PluginRegistry kettle = PluginRegistry.getInstance();
    try {
      ConnectorHost.setRegistry( host );
      DatabaseMeta meta = new DatabaseMeta( "sales", "POSTGRESQL", "Native", "", "mem:builtin;DB_CLOSE_DELAY=-1", "",
        "sa", "" );
      // Kettle's SQL of the type (bulk loaders check for PostgreSQLDatabaseMeta), the connector's driver
      PostgreSqlConnector type = assertInstanceOf( PostgreSqlConnector.class, meta.getDatabaseInterface() );
      assertInstanceOf( PostgreSQLDatabaseMeta.class, type );
      assertEquals( "POSTGRESQL", meta.getPluginId() );
      assertEquals( "postgresql", type.connectorBinding().connectorId() );
      assertEquals( "POSTGRESQL", kettle.getPluginId( DatabasePluginType.class, meta.getDatabaseInterface() ) );
      Database db = new Database( null, meta );
      try {
        db.connect();
        RowMetaAndData one = db.getOneRow( "SELECT 41 + 1 AS ANSWER" );
        assertEquals( 42L, one.getInteger( "ANSWER", 0 ) );
        assertTrue( db.getConnection().getClass().getClassLoader() != getClass().getClassLoader() );
      } finally {
        db.disconnect();
      }
      // the transformation's XML doesn't change
      DatabaseMeta back = new DatabaseMeta( XMLHandler.getSubNode( XMLHandler.loadXMLString( meta.getXML() ),
        "connection" ) );
      assertEquals( "POSTGRESQL", back.getPluginId() );
      assertTrue( meta.getXML().contains( "<type>POSTGRESQL</type>" ), meta.getXML() );
    } finally {
      ConnectorHost.setRegistry( null );
      host.close();
    }
  }

  @Test
  void aBuiltInTypeWhoseConnectorIsNotInstalledSaysWhichToInstall() throws Exception {
    ConnectorRegistry host = host();
    try {
      ConnectorHost.setRegistry( host );
      DatabaseMeta shop = new DatabaseMeta( "shop", "MYSQL", "Native", "localhost", "shop", "3306", "kit", "pw" );
      assertInstanceOf( MySQLDatabaseMeta.class, shop.getDatabaseInterface() ); // Kettle's SQL, still
      assertEquals( "MYSQL", shop.getPluginId() );
      Database db = new Database( null, shop );
      KettleDatabaseException e = assertThrows( KettleDatabaseException.class, db::connect );
      String all = messages( e );
      assertTrue( all.contains( "the connector mysql replaces on this server; install it" ), all );
      db.disconnect();
      // a type no connector replaces is Kettle's own
      DatabaseMeta erp = new DatabaseMeta( "erp", "ORACLE", "Native", "localhost", "erp", "1521", "kit", "pw" );
      assertSame( OracleDatabaseMeta.class, erp.getDatabaseInterface().getClass() );
    } finally {
      ConnectorHost.setRegistry( null );
      host.close();
    }
  }

  @Test
  void outsideTheServerAndAfterwardsKettlesOwnTypesStay() throws Exception {
    // no host: the designer's or a worker's connectors; Kettle's types are its own (CWDI-348)
    DatabaseMeta meta = new DatabaseMeta( "sales", "POSTGRESQL", "Native", "h", "db", "5432", "u", "" );
    assertSame( PostgreSQLDatabaseMeta.class, meta.getDatabaseInterface().getClass() );
    assertFalse( ConnectorTypes.missingConnectorOf( "MYSQL" ).isPresent() );
    // after a host came and went, Kettle's own plugin is back
    ConnectorRegistry host = host();
    try {
      ConnectorHost.setRegistry( host );
    } finally {
      ConnectorHost.setRegistry( null );
      host.close();
    }
    assertSame( kettlesPostgres, PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, "POSTGRESQL" ) );
    assertNull( ConnectorTypes.binding( "POSTGRESQL" ).orElse( null ) );
  }

  @Test
  void theTableIsThePlatformsUpgradeTable() {
    // the one copy in helix-plugin-core that pentaho-platform's ConnectionUpgrade reads too (CWBA-999)
    assertSame( org.pentaho.helix.plugins.connector.BuiltInTypes.CONNECTOR_OF_TYPE, ConnectorTypes.REPLACED_TYPES );
    assertEquals( "postgresql", ConnectorTypes.REPLACED_TYPES.get( "POSTGRESQL" ) );
    assertEquals( "sqlserver", ConnectorTypes.REPLACED_TYPES.get( "MSSQL" ) );
    assertEquals( "sqlserver", ConnectorTypes.REPLACED_TYPES.get( "MSSQLNATIVE" ) );
    assertEquals( "vertica", ConnectorTypes.REPLACED_TYPES.get( "VERTICA5" ) );
    assertEquals( 15, ConnectorTypes.REPLACED_TYPES.size() );
    assertNull( ConnectorTypes.REPLACED_TYPES.get( "HYPERSONIC" ) );
    assertNull( ConnectorTypes.REPLACED_TYPES.get( "ORACLE" ) );
  }

  private static String messages( Throwable t ) {
    List<String> out = new ArrayList<>();
    for ( Throwable c = t; c != null; c = c.getCause() ) {
      out.add( String.valueOf( c.getMessage() ) );
    }
    return String.join( " | ", out );
  }
}
