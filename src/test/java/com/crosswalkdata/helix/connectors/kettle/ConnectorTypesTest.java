package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.RowMetaAndData;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;
import org.pentaho.di.trans.steps.tableoutput.TableOutputMeta;
import com.crosswalkdata.helix.connectors.kettle.types.GenericConnector;
import com.crosswalkdata.helix.connectors.kettle.types.H2Connector;

/**
 * CWBA-624a: Kettle gets a database type per installed JDBC connector, loads its driver from the connector's own class
 * loader, and Table input and Table output run on such a connection. The H2 driver is never on the test class path.
 */
class ConnectorTypesTest {

  @TempDir
  static Path work;

  @BeforeAll
  static void kettle() throws Exception {
    KettleEnvironment.init( false );
    Path plugins = work.resolve( "plugins" );
    Path h2 = TestConnectors.driverJar( "h2-" );
    TestConnectors.jdbc( plugins, "h2kit", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:", h2 );
    TestConnectors.jdbc( plugins, "h2-generic", "SOMETHINGNEW", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      h2 );
    Map<String, ConnectorBinding> types = ConnectorTypes.register( List.of( plugins ), null );
    assertEquals( List.of( "CONNECTOR_H2KIT", "CONNECTOR_H2_GENERIC" ).stream().sorted().toList(),
      new ArrayList<>( types.keySet() ) );
  }

  @AfterAll
  static void done() {
    ConnectorTypes.unregister();
  }

  private static DatabaseMeta connection( String type, String database ) {
    return new DatabaseMeta( "conn-" + type, type, "Native", "", database, "", "sa", "" );
  }

  @Test
  void theDriverIsNotOnKettlesClassPath() {
    assertThrows( ClassNotFoundException.class, () -> Class.forName( "org.h2.Driver" ) );
  }

  @Test
  void eachConnectorIsAKettleDatabaseTypeWithTheKettleTypesSql() throws Exception {
    PluginRegistry r = PluginRegistry.getInstance();
    assertNotNull( r.getPlugin( DatabasePluginType.class, "CONNECTOR_H2KIT" ) );
    assertEquals( "Helix connectors", r.getPlugin( DatabasePluginType.class, "CONNECTOR_H2KIT" ).getCategory() );

    DatabaseMeta kit = connection( "CONNECTOR_H2KIT", "mem:types" );
    H2Connector h2 = assertInstanceOf( H2Connector.class, kit.getDatabaseInterface() );
    assertEquals( "CONNECTOR_H2KIT", kit.getPluginId() );
    assertEquals( "org.h2.Driver", h2.getDriverClass() );
    assertEquals( "jdbc:h2:mem:types", TestConnectors.own( kit.getURL() ) );
    assertEquals( "CONNECTOR_H2KIT", r.getPluginId( DatabasePluginType.class, kit.getDatabaseInterface() ) );

    // a kettleType with no SQL of its own here uses the generic type, still with the connector's driver and URL
    DatabaseMeta generic = connection( "CONNECTOR_H2_GENERIC", "mem:generic" );
    assertInstanceOf( GenericConnector.class, generic.getDatabaseInterface() );
    assertEquals( "jdbc:h2:mem:generic", TestConnectors.own( generic.getURL() ) );
    assertEquals( "CONNECTOR_H2_GENERIC", r.getPluginId( DatabasePluginType.class, generic.getDatabaseInterface() ) );
  }

  @Test
  void aConnectionKeepsItsConnectorTypeThroughXml() throws Exception {
    DatabaseMeta kit = connection( "CONNECTOR_H2KIT", "mem:xml" );
    DatabaseMeta back = new DatabaseMeta( XMLHandler.getSubNode( XMLHandler.loadXMLString( kit.getXML() ),
      "connection" ) );
    assertEquals( "CONNECTOR_H2KIT", back.getPluginId() );
    assertInstanceOf( H2Connector.class, back.getDatabaseInterface() );
    assertEquals( "jdbc:h2:mem:xml", TestConnectors.own( back.getURL() ) );
    DatabaseMeta copy = (DatabaseMeta) kit.clone();
    assertEquals( "CONNECTOR_H2KIT", copy.getPluginId() );
    assertEquals( "org.h2.Driver", copy.getDriverClass() );
  }

  @Test
  void kettleConnectsThroughTheConnectorsDriver() throws Exception {
    for ( String type : List.of( "CONNECTOR_H2KIT", "CONNECTOR_H2_GENERIC" ) ) {
      DatabaseMeta meta = connection( type, "mem:connect-" + type + ";DB_CLOSE_DELAY=-1" );
      Database db = new Database( null, meta );
      try {
        db.connect();
        RowMetaAndData one = db.getOneRow( "SELECT 41 + 1 AS ANSWER" );
        assertEquals( 42L, one.getInteger( "ANSWER", 0 ) );
        assertTrue( db.getConnection().getClass().getClassLoader() != getClass().getClassLoader() );
      } finally {
        db.disconnect();
      }
    }
  }

  @Test
  void tableInputAndTableOutputRunOnAConnectorConnection() throws Exception {
    DatabaseMeta meta = connection( "CONNECTOR_H2KIT", "mem:trans;DB_CLOSE_DELAY=-1" );
    Database db = new Database( null, meta );
    db.connect();
    try {
      db.execStatements( "CREATE TABLE src ( id INT, name VARCHAR(20) );"
        + "INSERT INTO src VALUES ( 1, 'Ann' );"
        + "INSERT INTO src VALUES ( 2, 'Bo' );"
        + "CREATE TABLE dst ( id INT, name VARCHAR(20) );" );

      TransMeta trans = new TransMeta();
      trans.setName( "copy" );
      trans.addDatabase( meta );
      TableInputMeta in = new TableInputMeta();
      in.setDefault();
      in.setDatabaseMeta( meta );
      in.setSQL( "SELECT id, name FROM src ORDER BY id" );
      StepMeta read = new StepMeta( "Table input", in );
      TableOutputMeta out = new TableOutputMeta();
      out.setDefault();
      out.setDatabaseMeta( meta );
      out.setTableName( "dst" );
      StepMeta write = new StepMeta( "Table output", out );
      trans.addStep( read );
      trans.addStep( write );
      trans.addTransHop( new TransHopMeta( read, write ) );

      Trans t = new Trans( trans );
      t.execute( null );
      t.waitUntilFinished();
      assertEquals( 0, t.getErrors() );

      assertEquals( 2L, db.getOneRow( "SELECT COUNT(*) AS N FROM dst" ).getInteger( "N", 0 ) );
      assertEquals( "Bo", db.getOneRow( "SELECT name FROM dst WHERE id = 2" ).getString( "NAME", null ) );
    } finally {
      db.disconnect();
    }
  }

  @Test
  void theUrlIsKettlesWhenTheDriverTakesItElseTheConnectorsTemplate() throws Exception {
    TestConnectorsUrls.check();
  }

  @Test
  void aConnectorsOwnSettingsAlwaysReachTheDriver() throws Exception {
    TestConnectorsSettings.check();
  }

  @Test
  void aTypeThatIsntInstalledIsUnknownToKettle() {
    assertNull( PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, "CONNECTOR_NOT_INSTALLED" ) );
    assertThrows( KettleException.class, () -> DatabaseMeta.getDatabaseInterface( "CONNECTOR_NOT_INSTALLED" ) );
  }
}
