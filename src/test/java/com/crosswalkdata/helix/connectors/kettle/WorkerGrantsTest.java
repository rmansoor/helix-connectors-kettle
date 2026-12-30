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
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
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
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;
import org.pentaho.di.trans.steps.tableoutput.TableOutputMeta;
import org.pentaho.helix.grants.GrantRequestVerifier;
import org.pentaho.helix.grants.GrantSignatures;

/**
 * CWBA-624d: a run on a worker opens connector connections with the details the server gives through the run's grant,
 * as the run's owner; the grant is sent once, signed calls follow, and nothing of it reaches the run's log or XML.
 */
class WorkerGrantsTest {

  @TempDir
  static Path work;

  private static HttpServer server;
  private static String base;
  private static final String GRANT = "hg1.worker-test-grant-value";
  private static final GrantRequestVerifier VERIFIER = new GrantRequestVerifier();
  private static final AtomicReference<PublicKey> KEY = new AtomicReference<>();
  private static volatile boolean grantUnused = true;
  private static final List<String> CALLS = new CopyOnWriteArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    KettleEnvironment.init( false );
    Path plugins = work.resolve( "plugins" );
    TestConnectors.jdbc( plugins, "h2kit", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      TestConnectors.driverJar( "h2-" ) );
    ConnectorTypes.register( List.of( plugins ), null );
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/api/grants/v1/bind", ex -> {
      byte[] body = ex.getRequestBody().readAllBytes();
      if ( !grantUnused || !GRANT.equals( ex.getRequestHeaders().getFirst( GrantSignatures.GRANT_HEADER ) ) ) {
        answer( ex, 401, "{\"code\":\"GRANT\",\"message\":\"this run's grant can't be used\"}" );
        return;
      }
      grantUnused = false;
      try {
        KEY.set( GrantSignatures.decodeKey( (String) ( (JSONObject) new JSONParser().parse(
          new String( body, StandardCharsets.UTF_8 ) ) ).get( "publicKey" ) ) );
      } catch ( Exception e ) {
        answer( ex, 400, "{}" );
        return;
      }
      CALLS.add( "bind" );
      answer( ex, 200, "{\"grantId\":\"gid-1\"}" );
    } );
    server.createContext( "/pentaho/api/grants/v1/connections/resolve", ex -> {
      byte[] body = ex.getRequestBody().readAllBytes();
      try {
        VERIFIER.verify( KEY.get(), "POST", ex.getRequestURI().getRawPath(), null,
          ex.getRequestHeaders().getFirst( GrantSignatures.SIGNATURE_HEADER ), GrantSignatures.bodyHash( body ) );
      } catch ( GrantRequestVerifier.Refused e ) {
        answer( ex, 401, "{\"code\":\"GRANT\",\"message\":\"this run's grant can't be used\"}" );
        return;
      }
      String text = new String( body, StandardCharsets.UTF_8 );
      CALLS.add( "resolve " + text );
      if ( text.contains( "\"vault\"" ) ) {
        answer( ex, 403, "{\"code\":\"SERVER_ONLY\",\"message\":\"the connection vault is kept on the server\"}" );
      } else if ( text.contains( "\"warehouse\"" ) ) {
        answer( ex, 200, "{\"url\":\"jdbc:h2:mem:worker;DB_CLOSE_DELAY=-1\",\"properties\":{\"user\":\"sa\",\"password\":\"\"}}" );
      } else {
        answer( ex, 404, "{\"code\":\"NOT_FOUND\",\"message\":\"no\"}" );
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
    WorkerGrants.finished( "run-7" );
    CALLS.clear();
    grantUnused = true;
  }

  private static void answer( HttpExchange ex, int status, String body ) throws IOException {
    byte[] b = body.getBytes( StandardCharsets.UTF_8 );
    ex.getResponseHeaders().add( "Content-Type", "application/json" );
    ex.sendResponseHeaders( status, b.length );
    ex.getResponseBody().write( b );
    ex.close();
  }

  private static DatabaseMeta named( String name ) {
    return new DatabaseMeta( name, "CONNECTOR_H2KIT", "Native", "", "", "", "", "" );
  }

  private static Variables run() {
    Variables v = new Variables();
    v.setVariable( WorkerGrants.VAR_RUN, "run-7" );
    v.setVariable( WorkerGrants.VAR_GRANT, GRANT );
    v.setVariable( WorkerGrants.VAR_SERVER, base );
    return v;
  }

  @Test
  void aRunOnAWorkerCopiesRowsWithTheServersConnectionThroughItsGrant() throws Exception {
    DatabaseMeta meta = named( "warehouse" );
    Database setup = new Database( null, meta );
    Variables vars = run();
    setup.shareVariablesWith( vars );
    WorkerGrants.register( vars );
    setup.connect();
    try {
      setup.execStatements( "CREATE TABLE src ( id INT ); INSERT INTO src VALUES ( 1 ), ( 2 ); CREATE TABLE dst ( id INT );" );
      TransMeta trans = new TransMeta();
      trans.setName( "copy" );
      trans.addDatabase( meta );
      TableInputMeta in = new TableInputMeta();
      in.setDefault();
      in.setDatabaseMeta( meta );
      in.setSQL( "SELECT id FROM src" );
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
      t.copyVariablesFrom( vars );
      t.execute( null );
      t.waitUntilFinished();
      assertEquals( 0, t.getErrors() );
      assertEquals( 2L, setup.getOneRow( "SELECT COUNT(*) AS N FROM dst" ).getInteger( "N", 0 ) );
      // the run's XML and log hold neither the grant nor the details
      String xml = trans.getXML();
      String log = org.pentaho.di.core.logging.KettleLogStore.getAppender().getBuffer( t.getLogChannelId(), true ).toString();
      for ( String text : List.of( xml, log, meta.getURL() ) ) {
        assertFalse( text.contains( GRANT ), "the grant leaked" );
        assertFalse( text.contains( "mem:worker" ), "the details leaked" );
      }
      // the end of the top-level run drops its client
      new WorkerGrants.OnTransFinish().callExtensionPoint( null, t );
      assertTrue( WorkerGrants.client( "run-7" ).isEmpty() );
    } finally {
      setup.disconnect();
    }
    // the grant went once, every connection was a signed resolve
    assertEquals( "bind", CALLS.get( 0 ) );
    assertEquals( 1, CALLS.stream().filter( "bind"::equals ).count() );
    assertTrue( CALLS.size() >= 3, CALLS.toString() );
  }

  @Test
  void aConnectionKeptOnTheServerOrNotGivenFailsClearly() {
    Variables vars = run();
    WorkerGrants.register( vars );
    Database kept = new Database( null, named( "vault" ) );
    kept.shareVariablesWith( vars );
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class, kept::connect );
    assertTrue( messages( e ).contains( "The connection vault can't be used: the connection vault is kept on the server" ),
      messages( e ) );
    Database missing = new Database( null, named( "payroll" ) );
    missing.shareVariablesWith( vars );
    assertTrue( messages( assertThrows( KettleDatabaseException.class, missing::connect ) )
      .contains( "There is no connection named payroll that you can use" ) );
  }

  @Test
  void withoutAGrantNothingIsAskedAndTheRunIdStaysAVariable() throws Exception {
    Variables plain = new Variables();
    plain.setVariable( WorkerGrants.VAR_RUN, "run-8" );
    WorkerGrants.register( plain );
    assertTrue( WorkerGrants.client( plain ).isEmpty() );
    ReferenceUrls.Ref r = ReferenceUrls.parse( named( "x" ).getURL() ).orElseThrow();
    assertEquals( "", r.run() );
    assertEquals( "CONNECTOR_H2KIT", r.typeId() );
    assertEquals( "run-9", ReferenceUrls.parse( named( "x" ).getURL().replace( "${HELIX_RUN_ID}", "run-9" ) )
      .orElseThrow().run() );
    assertTrue( CALLS.isEmpty() );
  }

  private static String messages( Throwable t ) {
    StringBuilder b = new StringBuilder();
    for ( Throwable c = t; c != null; c = c.getCause() ) {
      b.append( c.getMessage() ).append( " | " );
    }
    return b.toString();
  }
}
