package com.crosswalkdata.helix.connectors.kettle.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.plugins.StepPluginType;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.grants.GrantRequestVerifier;
import org.pentaho.helix.grants.GrantSignatures;
import com.crosswalkdata.helix.connectors.kettle.ConnectorTypes;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;
import com.crosswalkdata.helix.connectors.kettle.TestConnectors;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver;

/**
 * CWBA-624e: "Connector input" and "Connector output" read and write tables of native connector connections by name,
 * with the connector from its own class loader; inside the server and on a worker through the run's grant.
 */
class ConnectorStepsTest {

  @TempDir
  static Path work;

  static final String SECRET = "s3cret-token";
  static final String GRANT = "hg1.native-step-grant";
  static final List<String> ASKED = new CopyOnWriteArrayList<>();
  static final AtomicReference<PublicKey> KEY = new AtomicReference<>();
  static final GrantRequestVerifier VERIFIER = new GrantRequestVerifier();
  static HttpServer server;
  static String base;

  @BeforeAll
  static void start() throws Exception {
    KettleEnvironment.init( false );
    StepPluginType.getInstance().registerCustom( ConnectorInputMeta.class, "Input", ConnectorInputMeta.ID,
      "Connector input", "", "" );
    StepPluginType.getInstance().registerCustom( ConnectorOutputMeta.class, "Output", ConnectorOutputMeta.ID,
      "Connector output", "", "" );
    Path plugins = work.resolve( "plugins" );
    TestConnectors.nativeKit( plugins, "memkit" );
    ConnectorTypes.register( List.of( plugins ), null );
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/api/grants/v1/bind", ex -> {
      byte[] body = ex.getRequestBody().readAllBytes();
      if ( !GRANT.equals( ex.getRequestHeaders().getFirst( GrantSignatures.GRANT_HEADER ) ) ) {
        answer( ex, 401, "{\"code\":\"GRANT\"}" );
        return;
      }
      try {
        KEY.set( GrantSignatures.decodeKey( (String) ( (JSONObject) new JSONParser().parse(
          new String( body, StandardCharsets.UTF_8 ) ) ).get( "publicKey" ) ) );
      } catch ( Exception e ) {
        answer( ex, 400, "{}" );
        return;
      }
      answer( ex, 200, "{\"grantId\":\"gid-n\"}" );
    } );
    server.createContext( "/pentaho/api/grants/v1/connections/native", ex -> {
      byte[] body = ex.getRequestBody().readAllBytes();
      try {
        VERIFIER.verify( KEY.get(), "POST", ex.getRequestURI().getRawPath(), null,
          ex.getRequestHeaders().getFirst( GrantSignatures.SIGNATURE_HEADER ), GrantSignatures.bodyHash( body ) );
      } catch ( GrantRequestVerifier.Refused e ) {
        answer( ex, 401, "{\"code\":\"GRANT\"}" );
        return;
      }
      String text = new String( body, StandardCharsets.UTF_8 );
      ASKED.add( "worker " + text );
      if ( text.contains( "\"lake\"" ) ) {
        answer( ex, 200, "{\"connector\":\"memkit\",\"settings\":{\"store\":\"worker\"},\"secrets\":{\"token\":\""
          + SECRET + "\"}}" );
      } else {
        answer( ex, 404, "{\"code\":\"NOT_FOUND\"}" );
      }
    } );
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/pentaho";
  }

  @AfterAll
  static void stop() {
    server.stop( 0 );
    ConnectorHost.setNativeResolver( null );
    ConnectorTypes.unregister();
  }

  @AfterEach
  void reset() {
    ConnectorHost.setNativeResolver( null );
    ASKED.clear();
  }

  static void answer( HttpExchange ex, int status, String body ) throws IOException {
    byte[] b = body.getBytes( StandardCharsets.UTF_8 );
    ex.getResponseHeaders().add( "Content-Type", "application/json" );
    ex.sendResponseHeaders( status, b.length );
    ex.getResponseBody().write( b );
    ex.close();
  }

  static TransMeta copy( String from, String to, String mode ) {
    TransMeta t = new TransMeta();
    t.setName( "copy" );
    ConnectorInputMeta in = new ConnectorInputMeta();
    in.setDefault();
    in.setConnection( "lake" );
    in.setTable( from );
    ConnectorOutputMeta out = new ConnectorOutputMeta();
    out.setDefault();
    out.setConnection( "lake" );
    out.setTable( to );
    out.setMode( mode );
    StepMeta read = new StepMeta( "Connector input", in );
    StepMeta write = new StepMeta( "Connector output", out );
    t.addStep( read );
    t.addStep( write );
    t.addTransHop( new TransHopMeta( read, write ) );
    return t;
  }

  static List<Object[]> rows( Variables vars, String table ) {
    try ( NativeConnections.Open open = NativeConnections.open( vars, "lake",
      NativeConnectionResolver.Access.READ ) ) {
      return open.call( s -> {
        List<Object[]> out = new ArrayList<>();
        try ( RowStream r = s.read( TableRef.of( table ), ReadRequest.ALL ) ) {
          for ( Object[] row = r.next(); row != null; row = r.next() ) {
            out.add( row );
          }
        }
        return out;
      } );
    }
  }

  static Trans run( TransMeta meta, Variables vars ) throws Exception {
    Trans t = new Trans( meta );
    t.copyVariablesFrom( vars );
    t.execute( null );
    t.waitUntilFinished();
    return t;
  }

  @Test
  void insideTheServerATableIsCopiedThroughAConnectionByNameAsTheUser() throws Exception {
    List<String> asked = new ArrayList<>();
    ConnectorHost.setNativeResolver( ( name, access ) -> {
      asked.add( name + " " + access );
      return "lake".equals( name ) ? Optional.of( new NativeConnectionResolver.Resolved( "memkit",
        Map.of( "store", "server", "HELIX_USABLE_BY_WORKERS", "Y" ), Map.of( "token", SECRET ) ) ) : Optional.empty();
    } );
    TransMeta meta = copy( "people", "people_copy", "REPLACE" );
    Trans t = run( meta, new Variables() );
    assertEquals( 0, t.getErrors() );
    assertTrue( asked.contains( "lake READ" ) && asked.contains( "lake WRITE" ), asked.toString() );
    List<Object[]> copied = rows( new Variables(), "people_copy" );
    assertEquals( 3, copied.size() );
    // a DATE stays a DATE through Kettle's one Date type
    assertEquals( List.of( 1L, "Ada", java.time.LocalDate.of( 1815, 12, 10 ), new BigDecimal( "99.50" ) ),
      List.of( copied.get( 0 ) ) );
    assertEquals( null, copied.get( 2 )[ 3 ] );
    // again with REPLACE: still three rows; with APPEND: six
    assertEquals( 0, run( meta, new Variables() ).getErrors() );
    assertEquals( 3, rows( new Variables(), "people_copy" ).size() );
    assertEquals( 0, run( copy( "people", "people_copy", "APPEND" ), new Variables() ).getErrors() );
    assertEquals( 6, rows( new Variables(), "people_copy" ).size() );
    // the steps' fields come from the table, as the connector describes it
    assertEquals( List.of( "id", "name", "born", "score" ), List.of( meta.getStepFields( "Connector input" )
      .getFieldNames() ) );
    // the transformation and its log keep the name only
    String xml = meta.getXML();
    String log = KettleLogStore.getAppender().getBuffer( t.getLogChannelId(), true ).toString();
    // its own tag: tools that read <connection> as a database connection (run copies, repositories) leave it alone
    assertTrue( xml.contains( "<connector_connection>lake</connector_connection>" ) );
    assertFalse( xml.contains( "<connection>" ) );
    for ( String text : List.of( xml, log ) ) {
      assertFalse( text.contains( SECRET ), "the secret leaked" );
      assertFalse( text.contains( "server" ) && text.contains( "<store>" ), "a setting leaked" );
    }
  }

  @Test
  void aDataServiceScansPushDownNarrowsTheReadForThatRunOnly() throws Exception {
    ConnectorHost.setNativeResolver( ( name, access ) -> "lake".equals( name ) ? Optional.of(
      new NativeConnectionResolver.Resolved( "memkit", Map.of( "store", "pushdown" ), Map.of( "token", SECRET ) ) )
      : Optional.empty() );
    TransMeta meta = copy( "people", "people_some", "REPLACE" );
    ConnectorInputMeta in = (ConnectorInputMeta) meta.findStep( "Connector input" ).getStepMetaInterface();
    List<String> left = in.applyPushDown( "{\"step\":\"Connector input\",\"kind\":\"CONNECTOR_INPUT\","
      + "\"columns\":[\"name\",\"id\"],\"filters\":[{\"column\":\"id\",\"op\":\"GE\",\"values\":[2]},"
      + "{\"column\":\"score\",\"op\":\"IS_NULL\",\"values\":[]},"
      + "{\"op\":\"OR\",\"terms\":[]}],\"limit\":5}", meta );
    assertEquals( 1, left.size(), left.toString() );
    assertEquals( 0, run( meta, new Variables() ).getErrors() );
    List<Object[]> got = rows( new Variables(), "people_some" );
    assertEquals( 1, got.size(), "id >= 2 and no score: Grace only" );
    assertEquals( List.of( 3L, "Grace" ), List.of( got.get( 0 ) ), "the table's column order, only the scan's columns" );
    // the filters and limit never reach the saved transformation
    String xml = meta.getXML();
    assertFalse( xml.contains( "GE" ) || xml.contains( "IS_NULL" ), xml );
    assertTrue( xml.contains( "<limit>0</limit>" ), "the step's own limit is unchanged" );
  }

  @Test
  void stepsSavedBeforeTheirOwnTagStillFindTheirConnectionAndSaveTheNewTag() throws Exception {
    String old = "<step><name>s</name><connection>lake</connection><table>people</table></step>";
    String both = "<step><name>s</name><connector_connection>lake</connector_connection><connection>other</connection></step>";
    ConnectorInputMeta in = new ConnectorInputMeta();
    in.loadXML( org.pentaho.di.core.xml.XMLHandler.loadXMLString( old, "step" ), List.of(), (org.pentaho.metastore.api.IMetaStore) null );
    assertEquals( "lake", in.getConnection() );
    assertTrue( in.getXML().contains( "<connector_connection>lake</connector_connection>" ) );
    assertFalse( in.getXML().contains( "<connection>" ) );
    ConnectorOutputMeta out = new ConnectorOutputMeta();
    out.loadXML( org.pentaho.di.core.xml.XMLHandler.loadXMLString( old, "step" ), List.of(), (org.pentaho.metastore.api.IMetaStore) null );
    assertEquals( "lake", out.getConnection() );
    assertTrue( out.getXML().contains( "<connector_connection>lake</connector_connection>" ) );
    // the new tag wins
    in.loadXML( org.pentaho.di.core.xml.XMLHandler.loadXMLString( both, "step" ), List.of(), (org.pentaho.metastore.api.IMetaStore) null );
    assertEquals( "lake", in.getConnection() );
  }

  @Test
  void onAWorkerTheRunsGrantGivesTheConnectionAndAMissingOneFailsClearly() throws Exception {
    Variables vars = new Variables();
    vars.setVariable( "HELIX_RUN_ID", "run-n1" );
    vars.setVariable( "HELIX_RUN_GRANT", GRANT );
    vars.setVariable( "HELIX_SERVER_URL", base );
    TransMeta meta = new TransMeta();
    ConnectorInputMeta in = new ConnectorInputMeta();
    in.setDefault();
    in.setConnection( "lake" );
    in.setTable( "people" );
    in.setColumns( List.of( "name" ) );
    in.setLimit( "2" );
    StepMeta read = new StepMeta( "Connector input", in );
    StepMeta sink = new StepMeta( "Dummy", new DummyTransMeta() );
    meta.addStep( read );
    meta.addStep( sink );
    meta.addTransHop( new TransHopMeta( read, sink ) );
    Trans t = run( meta, vars );
    assertEquals( 0, t.getErrors() );
    assertEquals( 2, t.getSteps().get( 0 ).step.getLinesInput() );
    assertEquals( 1, ASKED.size() );
    assertTrue( ASKED.get( 0 ).contains( "\"access\":\"READ\"" ), ASKED.toString() );

    in.setConnection( "payroll" );
    Trans missing = run( meta, vars );
    assertEquals( 1, missing.getErrors() );
    String log = KettleLogStore.getAppender().getBuffer( missing.getLogChannelId(), true ).toString();
    assertTrue( log.contains( "There is no connector connection named payroll that you can use for reading" ), log );
    assertFalse( log.contains( GRANT ) );
  }

  @Test
  void aDatabaseConnectionInAConnectorStepSaysWhichKettleStepToUse() throws Exception {
    List<String> asked = new ArrayList<>();
    ConnectorHost.setNativeResolver( ( name, access ) -> {
      asked.add( name + " " + access );
      return Optional.empty();
    } );
    TransMeta meta = copy( "people", "people_copy", "APPEND" );
    org.pentaho.di.core.database.DatabaseMeta pg = new org.pentaho.di.core.database.DatabaseMeta();
    pg.setName( "lake" );
    meta.addDatabase( pg );
    Trans t = run( meta, new Variables() );
    assertEquals( 1, t.getErrors() );
    String log = KettleLogStore.getAppender().getBuffer( t.getLogChannelId(), true ).toString();
    assertTrue( log.contains( "The connection lake is a database connection, not a native connector's: use Table input" ),
      log );
    // the server is never asked for a database connection
    assertTrue( asked.isEmpty(), asked.toString() );
    List<org.pentaho.di.core.CheckResultInterface> remarks = new ArrayList<>();
    StepMeta write = meta.findStep( "Connector output" );
    write.getStepMetaInterface().check( remarks, meta, write, null, new String[ 0 ], new String[ 0 ], null,
      new Variables(), null, null );
    assertTrue( remarks.stream().anyMatch( r -> r.getText().contains( "use Table output, Insert/Update or Synchronize "
      + "after merge" ) ), remarks.toString() );

    // not in the transformation (the server's own connection): the server's "no such connection" carries the hint
    TransMeta plain = copy( "people", "people_copy", "APPEND" );
    Trans u = run( plain, new Variables() );
    String log2 = KettleLogStore.getAppender().getBuffer( u.getLogChannelId(), true ).toString();
    assertTrue( log2.contains( "(use Table input for database connections)" ), log2 );
  }
}
