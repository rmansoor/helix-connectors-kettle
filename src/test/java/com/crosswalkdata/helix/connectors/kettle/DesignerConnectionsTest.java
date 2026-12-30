package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.json.simple.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.Database;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleDatabaseException;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.repository.RepositoryMeta;
import org.pentaho.di.repository.UserInfo;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;

/**
 * CWBA-624c: in the PDI designer signed in to a Helix server's repository, a connection of a connector's type opens
 * with the details the server gives that user; any other repository changes nothing.
 */
class DesignerConnectionsTest {

  @TempDir
  static Path work;

  private static HttpServer server;
  private static String base;
  /** What the fake server answers: status and body. */
  private static final AtomicReference<Object[]> ANSWER = new AtomicReference<>();
  private static final List<String> SEEN = new CopyOnWriteArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    KettleEnvironment.init( false );
    Path plugins = work.resolve( "plugins" );
    TestConnectors.jdbc( plugins, "h2kit", "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:",
      TestConnectors.driverJar( "h2-" ) );
    ConnectorTypes.register( List.of( plugins ), null );
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/api/connectors/v1/connections/resolve", ex -> {
      String body = new String( ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8 );
      SEEN.add( ex.getRequestMethod() + " " + ex.getRequestHeaders().getFirst( "Content-Type" ) + " "
        + ex.getRequestHeaders().getFirst( "Authorization" ) + " " + ex.getRequestHeaders().getFirst( "Cookie" )
        + " " + body );
      Object[] a = ANSWER.get();
      byte[] out = ( (String) a[ 1 ] ).getBytes( StandardCharsets.UTF_8 );
      ex.getResponseHeaders().add( "Content-Type", "application/json" );
      ex.sendResponseHeaders( (Integer) a[ 0 ], out.length == 0 ? -1 : out.length );
      if ( out.length > 0 ) {
        ex.getResponseBody().write( out );
      }
      ex.close();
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
    new DesignerConnections().callExtensionPoint( null, null );
    ConnectorHost.setResolver( null );
    SEEN.clear();
  }

  private static void answer( int status, String body ) {
    ANSWER.set( new Object[] { status, body } );
  }

  @SuppressWarnings( "unchecked" )
  private static RepositoryMeta meta( String id, String url ) {
    return (RepositoryMeta) Proxy.newProxyInstance( RepositoryMeta.class.getClassLoader(),
      new Class<?>[] { RepositoryMeta.class }, ( p, m, args ) -> switch ( m.getName() ) {
        case "getId" -> id;
        case "toJSONObject" -> {
          JSONObject o = new JSONObject();
          o.put( "url", url );
          yield o;
        }
        case "hashCode" -> 1;
        case "equals" -> p == args[ 0 ];
        default -> null;
      } );
  }

  private static Repository repository( RepositoryMeta meta, String login, String password ) {
    UserInfo user = new UserInfo( login, password, login, login, true );
    return (Repository) Proxy.newProxyInstance( Repository.class.getClassLoader(),
      new Class<?>[] { Repository.class }, ( p, m, args ) -> switch ( m.getName() ) {
        case "getRepositoryMeta" -> meta;
        case "getUserInfo" -> user;
        case "hashCode" -> 1;
        case "equals" -> p == args[ 0 ];
        default -> null;
      } );
  }

  private static void signIn( String repositoryType ) {
    new DesignerConnections().callExtensionPoint( null, repository( meta( repositoryType, base ), "suzy", "s3cret" ) );
  }

  private static DatabaseMeta named( String name ) {
    return new DatabaseMeta( name, "CONNECTOR_H2KIT", "Native", "", "", "", "", "" );
  }

  @Test
  void signedInToTheServersRepositoryANamedConnectionOpensWithTheServersDetails() throws Exception {
    answer( 200, "{\"url\":\"jdbc:h2:mem:designer;DB_CLOSE_DELAY=-1\",\"properties\":{\"user\":\"sa\",\"password\":\"\"}}" );
    signIn( "PentahoEnterpriseRepository" );
    assertTrue( DesignerConnections.resolver().isPresent() );
    DatabaseMeta meta = named( "warehouse" );
    Database db = new Database( null, meta );
    try {
      db.connect();
      assertEquals( "DESIGNER", db.getOneRow( "SELECT UPPER(DATABASE()) AS D" ).getString( "D", null ) );
    } finally {
      db.disconnect();
    }
    String basic = "Basic " + Base64.getEncoder().encodeToString( "suzy:s3cret".getBytes( StandardCharsets.UTF_8 ) );
    assertEquals( 1, SEEN.size(), SEEN.toString() );
    String seen = SEEN.get( 0 );
    assertTrue( seen.startsWith( "POST application/json " + basic + " null {" ), seen );
    assertTrue( seen.contains( "\"name\":\"warehouse\"" ), seen );
    assertTrue( seen.contains( "\"connector\":\"h2kit\"" ), seen );
    assertFalse( meta.getXML().contains( "mem:designer" ) );
  }

  @Test
  void aConnectionTheServerDoesntGiveThisUserUsesItsOwnSettingsOrFailsClearly() throws Exception {
    answer( 404, "" );
    signIn( "PentahoEnterpriseRepository" );
    DatabaseMeta own = new DatabaseMeta( "local", "CONNECTOR_H2KIT", "Native", "", "mem:own;DB_CLOSE_DELAY=-1", "",
      "sa", "" );
    Database db = new Database( null, own );
    try {
      db.connect();
      assertEquals( "OWN", db.getOneRow( "SELECT UPPER(DATABASE()) AS D" ).getString( "D", null ) );
    } finally {
      db.disconnect();
    }
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class,
      () -> new Database( null, named( "hidden" ) ).connect() );
    assertTrue( messages( e ).contains( "There is no connection named hidden that you can use" ), messages( e ) );
  }

  @Test
  void aRefusalSaysWhyWithoutDetails() {
    answer( 403, "{\"code\":\"SERVER_ONLY\",\"message\":\"the connection is kept on the server\"}" );
    signIn( "PentahoEnterpriseRepository" );
    KettleDatabaseException e = assertThrows( KettleDatabaseException.class,
      () -> new Database( null, named( "vault" ) ).connect() );
    assertTrue( messages( e ).contains( "The connection vault can't be used: the connection is kept on the server" ),
      messages( e ) );
    answer( 401, "" );
    ConnectorException auth = assertThrows( ConnectorException.class,
      () -> DesignerConnections.resolver().orElseThrow().resolve( "h2kit", "vault" ) );
    assertEquals( ConnectorException.Reason.AUTH, auth.reason() );
  }

  @Test
  void otherRepositoriesAndDisconnectingChangeNothing() {
    signIn( "KettleFileRepository" );
    assertTrue( DesignerConnections.resolver().isEmpty() );
    signIn( "PentahoEnterpriseRepository" );
    assertTrue( DesignerConnections.resolver().isPresent() );
    new DesignerConnections().callExtensionPoint( null, null );
    assertTrue( DesignerConnections.resolver().isEmpty() );
  }

  @Test
  void theServersOwnResolverWinsInsideTheServer() {
    signIn( "PentahoEnterpriseRepository" );
    ConnectionResolver host = ( c, n ) -> Optional.empty();
    ConnectorHost.setResolver( host );
    assertEquals( host, ConnectorTypes.resolver().orElseThrow() );
  }

  @Test
  void aBrowserSignInSendsNoPasswordAndOnlyServerUrlsAreAccepted() {
    UserInfo browser = new UserInfo( "suzy", DesignerConnections.SESSION_AUTH, "s", "s", true );
    assertTrue( DesignerConnections.basic( browser ).isEmpty() );
    // outside Spoon there is no browser session to send
    assertTrue( DesignerConnections.browserSession( browser, base ).isEmpty() );
    assertThrows( IllegalArgumentException.class, () -> ServerConnections.endpoint( "file:///etc/pentaho" ) );
    assertThrows( IllegalArgumentException.class, () -> ServerConnections.endpoint( "http://u:p@host/pentaho" ) );
    assertEquals( "http://host:8080/pentaho/api/connectors/v1/connections/resolve",
      ServerConnections.endpoint( "http://host:8080/pentaho" ).toString() );
    assertEquals( "http://host:8080/pentaho/api/connectors/v1/connections/resolve",
      ServerConnections.endpoint( "http://host:8080/pentaho/" ).toString() );
  }

  private static String messages( Throwable t ) {
    StringBuilder b = new StringBuilder();
    for ( Throwable c = t; c != null; c = c.getCause() ) {
      b.append( c.getMessage() ).append( " | " );
    }
    return b.toString();
  }
}
