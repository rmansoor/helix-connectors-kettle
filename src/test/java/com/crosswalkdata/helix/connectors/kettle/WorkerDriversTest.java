package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleDatabaseException;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.helix.plugins.connector.runtime.CustomerDrivers;
import org.pentaho.helix.plugins.connector.runtime.DriverStore;

/**
 * CWBA-772: on a worker, a connector waiting for its customer-installed driver still has its type; when a run opens a
 * connection of it, the driver comes from the run's server through the run's grant, is checked and recorded, and the
 * connector loads. A driver whose SHA-256 is not the one the server named is not kept.
 */
class WorkerDriversTest {

  @TempDir
  static Path work;

  private static HttpServer server;
  private static String base;
  private static Path jar;
  private static Path drivers;
  private static volatile String sha;
  private static final List<String> CALLS = new CopyOnWriteArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    KettleEnvironment.init( false );
    jar = TestConnectors.driverJar( "h2-" );
    Path plugins = work.resolve( "plugins" );
    Path folder = TestConnectors.jdbc( plugins, "h2cust", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:", jar );
    // a connector whose driver the customer installs: no driver in its package
    Files.writeString( folder.resolve( "connector.json" ), Files.readString( folder.resolve( "connector.json" ) )
      .replace( "\"driver\": { \"source\": \"bundled\" }",
        "\"driver\": { \"source\": \"customer\", \"files\": [\"h2-*.jar\"], \"accepted\": { \"versions\": \">=1.0.0\" },"
          + " \"downloadUrl\": \"https://h2database.com/\" }" ) );
    Files.delete( folder.resolve( "lib" ).resolve( jar.getFileName() ) );
    drivers = work.resolve( "connector-drivers" );
    ConnectorTypes.register( List.of( plugins ), drivers );
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/api/grants/v1/bind", ex -> {
      ex.getRequestBody().readAllBytes();
      CALLS.add( "bind" );
      answer( ex, 200, "{\"grantId\":\"gid-1\"}".getBytes( StandardCharsets.UTF_8 ) );
    } );
    server.createContext( "/pentaho/api/grants/v1/connections/resolve", ex -> {
      ex.getRequestBody().readAllBytes();
      CALLS.add( "resolve" );
      answer( ex, 200, "{\"url\":\"jdbc:h2:mem:wd;DB_CLOSE_DELAY=-1\",\"properties\":{\"user\":\"sa\",\"password\":\"\"}}"
        .getBytes( StandardCharsets.UTF_8 ) );
    } );
    server.createContext( "/pentaho/api/grants/v1/drivers", ex -> {
      ex.getRequestBody().readAllBytes();
      if ( ex.getRequestURI().getPath().endsWith( "/content" ) ) {
        CALLS.add( "content" );
        answer( ex, 200, Files.readAllBytes( jar ) );
      } else {
        CALLS.add( "drivers" );
        answer( ex, 200, ( "{\"connector\":\"h2cust\",\"files\":[{\"file\":\"" + jar.getFileName() + "\",\"sha256\":\""
          + sha + "\"}]}" ).getBytes( StandardCharsets.UTF_8 ) );
      }
    } );
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/pentaho";
  }

  @AfterAll
  static void stop() {
    server.stop( 0 );
    ConnectorTypes.unregister();
  }

  @AfterEach
  void reset() {
    WorkerGrants.finished( "run-w1" );
    WorkerGrants.finished( "run-w2" );
    CALLS.clear();
  }

  private static void answer( HttpExchange ex, int status, byte[] b ) throws IOException {
    ex.sendResponseHeaders( status, b.length );
    ex.getResponseBody().write( b );
    ex.close();
  }

  private static Variables run( String id ) {
    Variables v = new Variables();
    v.setVariable( WorkerGrants.VAR_RUN, id );
    v.setVariable( WorkerGrants.VAR_GRANT, "hg1.grant-" + id );
    v.setVariable( WorkerGrants.VAR_SERVER, base );
    return v;
  }

  private static Database open( String runId ) {
    Variables vars = run( runId );
    WorkerGrants.register( vars );
    Database db = new Database( null, new DatabaseMeta( "warehouse", "CONNECTOR_H2CUST", "Native", "", "", "", "",
      "" ) );
    db.shareVariablesWith( vars );
    return db;
  }

  @Test
  void aBadCopyIsRefusedThenTheServersDriverIsFetchedOnceAndTheConnectorLoads() throws Exception {
    assertTrue( ConnectorTypes.binding( "CONNECTOR_H2CUST" ).isPresent(), "the waiting connector has its type" );
    assertTrue( ConnectorTypes.connector( "h2cust" ).isEmpty() );

    // the server names a SHA-256 the file doesn't have: the run fails, nothing is kept, the connector still waits
    sha = "0".repeat( 64 );
    Database bad = open( "run-w1" );
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class, bad::connect );
    assertTrue( messages( e ).contains( "failed its check" ), messages( e ) );
    assertFalse( Files.exists( drivers.resolve( "h2cust" ).resolve( jar.getFileName() ) ) );
    assertTrue( ConnectorTypes.connector( "h2cust" ).isEmpty() );
    CALLS.clear();

    sha = CustomerDrivers.sha256( jar );
    Database db = open( "run-w2" );
    db.connect();
    try {
      assertEquals( 1L, db.getOneRow( "SELECT 1 AS N" ).getInteger( "N", 0 ) );
    } finally {
      db.disconnect();
    }
    assertEquals( List.of( "bind", "drivers", "content", "resolve" ), CALLS );
    assertTrue( ConnectorTypes.connector( "h2cust" ).isPresent() );
    DriverStore.Entry entry = new DriverStore( drivers, java.time.Clock.systemUTC() ).record( "h2cust" )
      .entry( jar.getFileName().toString() ).orElseThrow();
    assertEquals( "server", entry.source() );

    // the next connection uses the loaded connector: nothing is fetched again
    CALLS.clear();
    Database again = open( "run-w2" );
    again.connect();
    again.disconnect();
    assertEquals( List.of( "resolve" ), CALLS );
  }

  private static String messages( Throwable t ) {
    StringBuilder b = new StringBuilder();
    for ( Throwable c = t; c != null; c = c.getCause() ) {
      b.append( c.getMessage() ).append( " | " );
    }
    return b.toString();
  }
}
