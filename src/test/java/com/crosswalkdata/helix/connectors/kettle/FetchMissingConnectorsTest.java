package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.helix.plugins.connector.runtime.ConnectorSync;
import org.pentaho.helix.plugins.connector.runtime.CustomerDrivers;

/**
 * CWBA-802: a worker on another machine fetches a connector type a run needs from the server that sent the run, with
 * the run's grant, checks it and loads it; a plugin the server turned off, a changed file and plain http are refused.
 */
class FetchMissingConnectorsTest {

  static final String TYPE = "CONNECTOR_FETCHPG";

  @TempDir
  Path work;

  static Path h2;
  HttpServer server;
  String base;
  Path serverPlugin;
  volatile int listStatus = 200;
  volatile String listError;
  final Map<String, byte[]> files = new HashMap<>();

  @BeforeAll
  static void kettle() throws Exception {
    KettleEnvironment.init( false );
    h2 = TestConnectors.driverJar( "h2-" );
  }

  @BeforeEach
  void start() throws Exception {
    System.setProperty( "KETTLE_HOME", work.resolve( "kettle-home" ).toString() );
    Path serverSystem = Files.createDirectories( work.resolve( "server-system" ) );
    TestConnectors.jdbc( serverSystem, "fetchpg", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:", h2 );
    serverPlugin = serverSystem.resolve( "connector-fetchpg" );
    serve();
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/api/grants/v1/bind", ex -> {
      ex.getRequestBody().readAllBytes();
      answer( ex, 200, "{\"grantId\":\"g-1\"}".getBytes( StandardCharsets.UTF_8 ) );
    } );
    server.createContext( "/pentaho/api/grants/v1/connectors", ex -> {
      ex.getRequestBody().readAllBytes();
      if ( ex.getRequestURI().getPath().endsWith( "/content" ) ) {
        String q = ex.getRequestURI().getRawQuery();
        byte[] b = files.get( URLDecoder.decode( q.substring( q.indexOf( "file=" ) + 5 ), StandardCharsets.UTF_8 ) );
        answer( ex, b == null ? 404 : 200, b == null ? "{}".getBytes( StandardCharsets.UTF_8 ) : b );
      } else if ( listError != null ) {
        answer( ex, listStatus, ( "{\"code\":\"" + listError + "\",\"message\":\"no\"}" )
          .getBytes( StandardCharsets.UTF_8 ) );
      } else {
        Map<String, String> sums = new TreeMap<>();
        for ( Map.Entry<String, byte[]> f : files.entrySet() ) {
          sums.put( f.getKey(), sha( serverPlugin.resolve( f.getKey() ) ) );
        }
        answer( ex, 200, new ObjectMapper().writeValueAsBytes(
          ConnectorSync.answer( "connector-fetchpg", "0.1.0", "fetchpg", sums ) ) );
      }
    } );
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/pentaho/";
    ConnectorTypes.register( List.of( Files.createDirectories( work.resolve( "worker-plugins" ) ) ), List.of(), null,
      0 );
  }

  @AfterEach
  void stop() {
    server.stop( 0 );
    ConnectorTypes.unregister();
    System.clearProperty( "KETTLE_HOME" );
    System.clearProperty( FetchMissingConnectors.ALLOW_HTTP );
  }

  void serve() throws IOException {
    files.clear();
    try ( var w = Files.walk( serverPlugin ) ) {
      for ( Path p : (Iterable<Path>) w.filter( Files::isRegularFile )::iterator ) {
        files.put( serverPlugin.relativize( p ).toString().replace( '\\', '/' ), Files.readAllBytes( p ) );
      }
    }
  }

  static String sha( Path p ) throws IOException {
    return CustomerDrivers.sha256( p );
  }

  static void answer( HttpExchange ex, int status, byte[] body ) throws IOException {
    ex.sendResponseHeaders( status, body.length );
    ex.getResponseBody().write( body );
    ex.close();
  }

  @SuppressWarnings( "unchecked" )
  Map<String, Object> call() throws Exception {
    Variables v = new Variables();
    v.setVariable( WorkerGrants.VAR_RUN, "run-" + UUID.randomUUID() );
    v.setVariable( WorkerGrants.VAR_GRANT, "hg1.grant" );
    v.setVariable( WorkerGrants.VAR_SERVER, base );
    Map<String, Object> m = new HashMap<>();
    m.put( "types", List.of( TYPE ) );
    m.put( "variables", v );
    new FetchMissingConnectors().callExtensionPoint( new LogChannel( "test" ), m );
    return m;
  }

  static boolean registered() {
    return PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, TYPE ) != null;
  }

  @Test
  void aMissingTypeIsFetchedCheckedAndLoaded() throws Exception {
    System.setProperty( FetchMissingConnectors.ALLOW_HTTP, "Y" );
    assertFalse( registered() );
    Map<String, Object> m = call();
    assertEquals( List.of( TYPE ), m.get( "loaded" ), String.valueOf( m.get( "reasons" ) ) );
    assertTrue( registered() );
    assertEquals( TYPE, DatabaseMeta.getDatabaseInterface( TYPE ).getPluginId() );
  }

  @Test
  void plainHttpIsRefusedUnlessAllowed() throws Exception {
    Map<String, Object> m = call();
    assertEquals( List.of(), m.get( "loaded" ) );
    assertTrue( ( (Map<?, ?>) m.get( "reasons" ) ).get( TYPE ).toString().contains( "plain http" ), m.toString() );
    assertFalse( registered() );
  }

  @Test
  void aPluginTheServerTurnedOffIsNamedSo() throws Exception {
    System.setProperty( FetchMissingConnectors.ALLOW_HTTP, "Y" );
    listStatus = 404;
    listError = "NOT_IN_USE";
    Map<String, Object> m = call();
    assertEquals( FetchMissingConnectors.NOT_IN_USE, ( (Map<?, ?>) m.get( "reasons" ) ).get( TYPE ) );
    assertFalse( registered() );
  }

  @Test
  void aFileThatDoesntMatchIsNeverLoaded() throws Exception {
    System.setProperty( FetchMissingConnectors.ALLOW_HTTP, "Y" );
    String jar = files.keySet().stream().filter( k -> k.endsWith( ".jar" ) ).findFirst().orElseThrow();
    files.put( jar, "tampered".getBytes( StandardCharsets.UTF_8 ) );
    Map<String, Object> m = call();
    assertTrue( ( (Map<?, ?>) m.get( "reasons" ) ).get( TYPE ).toString().contains( "SHA-256" ), m.toString() );
    assertFalse( registered() );
  }
}
