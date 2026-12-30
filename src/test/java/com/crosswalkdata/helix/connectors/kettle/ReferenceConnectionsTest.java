package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleDatabaseException;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;
import org.pentaho.di.trans.steps.tableoutput.TableOutputMeta;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;

/**
 * CWBA-624b: with a host's resolver, a transformation names a connection and the host supplies its details when it
 * opens; nothing resolved reaches the transformation. With a host's connectors, the types are the host's.
 */
class ReferenceConnectionsTest {

  @TempDir
  static Path work;

  /** What the fake host resolves: connector id and connection name to its details. */
  private static final Map<String, ConnectionResolver.Resolved> HOST = new java.util.concurrent.ConcurrentHashMap<>();
  private static final List<String> ASKED = new java.util.concurrent.CopyOnWriteArrayList<>();

  @BeforeAll
  static void kettle() throws Exception {
    KettleEnvironment.init( false );
    Path plugins = work.resolve( "plugins" );
    TestConnectors.jdbc( plugins, "h2kit", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      TestConnectors.driverJar( "h2-" ) );
    ConnectorTypes.register( List.of( plugins ), null );
  }

  @AfterAll
  static void done() {
    ConnectorTypes.unregister();
  }

  @AfterEach
  void noHost() {
    ConnectorHost.setResolver( null );
    HOST.clear();
    ASKED.clear();
  }

  private static void hostResolves() {
    ConnectorHost.setResolver( ( connectorId, name ) -> {
      ASKED.add( connectorId + "/" + name );
      if ( "broken".equals( name ) ) {
        throw new ConnectorException( ConnectorException.Reason.CONFIG, "its secret can't be read" );
      }
      return Optional.ofNullable( HOST.get( connectorId + "/" + name ) );
    } );
  }

  /** A connection as a transformation stores it: the name and the type, nothing else. */
  private static DatabaseMeta named( String name ) {
    return new DatabaseMeta( name, "CONNECTOR_H2KIT", "Native", "", "", "", "", "" );
  }

  @Test
  void aNamedConnectionOpensWithTheDetailsTheHostResolves() throws Exception {
    HOST.put( "h2kit/warehouse", new ConnectionResolver.Resolved( "jdbc:h2:mem:warehouse;DB_CLOSE_DELAY=-1",
      Map.of( "user", "sa", "password", "" ) ) );
    hostResolves();
    DatabaseMeta meta = named( "warehouse" );
    assertTrue( meta.getURL().startsWith( ReferenceUrls.PREFIX ), meta.getURL() );
    Database db = new Database( null, meta );
    try {
      db.connect();
      assertEquals( "WAREHOUSE", db.getOneRow( "SELECT UPPER(DATABASE()) AS D" ).getString( "D", null ) );
    } finally {
      db.disconnect();
    }
    assertEquals( List.of( "h2kit/warehouse" ), ASKED );
    // nothing the host resolved is in the connection Kettle keeps or saves
    String xml = meta.getXML();
    assertFalse( xml.contains( "mem:warehouse" ), xml );
    assertFalse( meta.getURL().contains( "mem:warehouse" ) );
  }

  @Test
  void tableInputAndTableOutputRunOnNamedConnections() throws Exception {
    HOST.put( "h2kit/sales", new ConnectionResolver.Resolved( "jdbc:h2:mem:sales;DB_CLOSE_DELAY=-1",
      Map.of( "user", "sa", "password", "" ) ) );
    hostResolves();
    DatabaseMeta meta = named( "sales" );
    Database db = new Database( null, meta );
    db.connect();
    try {
      db.execStatements( "CREATE TABLE src ( id INT, name VARCHAR(20) );"
        + "INSERT INTO src VALUES ( 1, 'Ann' ), ( 2, 'Bo' ), ( 3, 'Cy' );"
        + "CREATE TABLE dst ( id INT, name VARCHAR(20) );" );
      TransMeta trans = new TransMeta();
      trans.setName( "copy" );
      trans.addDatabase( meta );
      TableInputMeta in = new TableInputMeta();
      in.setDefault();
      in.setDatabaseMeta( meta );
      in.setSQL( "SELECT id, name FROM src" );
      TableOutputMeta out = new TableOutputMeta();
      out.setDefault();
      out.setDatabaseMeta( meta );
      out.setTableName( "dst" );
      StepMeta read = new StepMeta( "Table input", in );
      StepMeta write = new StepMeta( "Table output", out );
      trans.addStep( read );
      trans.addStep( write );
      trans.addTransHop( new TransHopMeta( read, write ) );
      Trans t = new Trans( trans );
      t.execute( null );
      t.waitUntilFinished();
      assertEquals( 0, t.getErrors() );
      assertEquals( 3L, db.getOneRow( "SELECT COUNT(*) AS N FROM dst" ).getInteger( "N", 0 ) );
      assertFalse( trans.getXML().contains( "mem:sales" ) );
    } finally {
      db.disconnect();
    }
  }

  @Test
  void aConnectionTheHostDoesntKnowUsesItsOwnSettings() throws Exception {
    hostResolves();
    DatabaseMeta own = new DatabaseMeta( "local", "CONNECTOR_H2KIT", "Native", "", "mem:local;DB_CLOSE_DELAY=-1", "",
      "sa", "" );
    Database db = new Database( null, own );
    try {
      db.connect();
      assertEquals( "LOCAL", db.getOneRow( "SELECT UPPER(DATABASE()) AS D" ).getString( "D", null ) );
    } finally {
      db.disconnect();
    }
    assertEquals( List.of( "h2kit/local" ), ASKED );
  }

  @Test
  void aNamedConnectionTheHostDoesntKnowFailsClearly() {
    hostResolves();
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class,
      () -> new Database( null, named( "nobody-knows" ) ).connect() );
    assertTrue( messages( e ).contains( "There is no connection named nobody-knows that you can use" ),
      messages( e ) );
  }

  @Test
  void aConnectionTheHostCantResolveSaysWhy() {
    hostResolves();
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class,
      () -> new Database( null, named( "broken" ) ).connect() );
    assertTrue( messages( e ).contains( "The connection broken can't be used: its secret can't be read" ),
      messages( e ) );
  }

  @Test
  void kettlesExtraOptionsGoOnTheOwnUrl() throws Exception {
    DatabaseMeta own = new DatabaseMeta( "opts", "CONNECTOR_H2KIT", "Native", "", "mem:opts", "", "sa", "" );
    own.addExtraOption( "CONNECTOR_H2KIT", "DB_CLOSE_DELAY", "-1" );
    String url = own.getURL();
    assertTrue( url.startsWith( ReferenceUrls.PREFIX ), url );
    assertTrue( TestConnectors.own( url ).startsWith( "jdbc:h2:mem:opts" ), TestConnectors.own( url ) );
    assertTrue( TestConnectors.own( url ).contains( "DB_CLOSE_DELAY=-1" ), TestConnectors.own( url ) );
  }

  @Test
  void referenceUrlsSurviveVariablesAndOddNames() {
    String url = ReferenceUrls.of( "CONNECTOR_X", "sales/eu ${DB}", "jdbc:x://h:1/d?a=b" );
    assertFalse( url.contains( "${" ) );
    ReferenceUrls.Ref r = ReferenceUrls.parse( url ).orElseThrow();
    assertEquals( "CONNECTOR_X", r.typeId() );
    assertEquals( "sales/eu ${DB}", r.name() );
    assertEquals( "jdbc:x://h:1/d?a=b", r.own() );
    assertEquals( "jdbc:x://h:1/d?a=b&c=d", ReferenceUrls.parse( url + "?c=d" ).orElseThrow().own() );
    assertEquals( "jdbc:x://h:1/d?a=b;c=d", ReferenceUrls.parse( url + ";c=d" ).orElseThrow().own() );
    assertEquals( "", ReferenceUrls.parse( ReferenceUrls.of( "CONNECTOR_X", "n", null ) ).orElseThrow().own() );
    assertTrue( ReferenceUrls.parse( "jdbc:helix-connection:nothing" ).isEmpty() );
  }

  @Test
  void withoutAResolverConnectionsAreTheirOwn() throws Exception {
    DatabaseMeta own = new DatabaseMeta( "local", "CONNECTOR_H2KIT", "Native", "", "mem:x", "", "sa", "" );
    assertEquals( "jdbc:h2:mem:x", TestConnectors.own( own.getURL() ) );
    assertTrue( ConnectorTypes.resolver().isEmpty() );
  }

  @Test
  void theTypesFollowTheHostsConnectors() throws Exception {
    Path hostPlugins = work.resolve( "host-plugins" );
    TestConnectors.jdbc( hostPlugins, "h2host", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      TestConnectors.driverJar( "h2-" ) );
    ConnectorRegistry host = ConnectorRegistry.loadPlugins( List.of( hostPlugins.resolve( "connector-h2host" ) ), null,
      ConnectorRegistry.Options.defaults() );
    PluginRegistry kettle = PluginRegistry.getInstance();
    try {
      ConnectorHost.setRegistry( host );
      assertNotNull( kettle.getPlugin( DatabasePluginType.class, "CONNECTOR_H2HOST" ) );
      assertNull( kettle.getPlugin( DatabasePluginType.class, "CONNECTOR_H2KIT" ) );
      DatabaseMeta meta = new DatabaseMeta( "h", "CONNECTOR_H2HOST", "Native", "", "mem:host", "", "sa", "" );
      Database db = new Database( null, meta );
      try {
        db.connect();
      } finally {
        db.disconnect();
      }
    } finally {
      ConnectorHost.setRegistry( null );
      host.close();
    }
    // back to the connectors of Kettle's own plugin folders
    assertNotNull( kettle.getPlugin( DatabasePluginType.class, "CONNECTOR_H2KIT" ) );
    assertNull( kettle.getPlugin( DatabasePluginType.class, "CONNECTOR_H2HOST" ) );
  }

  private static String messages( Throwable t ) {
    List<String> out = new ArrayList<>();
    for ( Throwable c = t; c != null; c = c.getCause() ) {
      out.add( String.valueOf( c.getMessage() ) );
    }
    return String.join( " | ", out );
  }
}
