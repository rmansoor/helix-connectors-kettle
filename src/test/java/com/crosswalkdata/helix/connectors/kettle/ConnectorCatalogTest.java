package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.WriteMode;

class ConnectorCatalogTest {

  HttpServer server;
  final List<String> asked = new CopyOnWriteArrayList<>();
  ConnectorCatalog catalog;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/pentaho/plugin/data-access/api/v2/connector-connections/shared", ex -> {
      String body = new String( ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8 );
      asked.add( ex.getRequestMethod() + " " + ex.getRequestURI() + ( body.isEmpty() ? "" : " " + body ) + " "
        + ex.getRequestHeaders().getFirst( "Authorization" ) );
      String path = ex.getRequestURI().getRawPath();
      String answer;
      int status = 200;
      if ( path.endsWith( "/shared" ) ) {
        answer = "[{\"id\":\"1\",\"name\":\"lake\",\"connector\":\"memkit\",\"access\":\"WRITE\"},"
          + "{\"id\":\"2\",\"name\":\"Archive\",\"connector\":\"s3x\",\"access\":\"WRITE\"}]";
      } else if ( path.endsWith( "/My%20lake/tables" ) ) {
        answer = "[{\"namespace\":[\"sales\"],\"name\":\"orders\"},{\"namespace\":[],\"name\":\"people\"}]";
      } else if ( path.endsWith( "/lake/columns" ) ) {
        answer = "[{\"name\":\"id\",\"type\":\"INTEGER\",\"nullable\":false},{\"name\":\"name\",\"type\":\"STRING\"}]";
      } else if ( path.endsWith( "/lake/preview" ) ) {
        answer = "{\"columns\":[{\"name\":\"id\"},{\"name\":\"name\"}],\"rows\":[[1,\"Ada\"],[2,null]],\"truncated\":true}";
      } else {
        status = 404;
        answer = "{\"code\":\"not_found\",\"message\":\"There is no connection named x shared with you\"}";
      }
      byte[] b = answer.getBytes( StandardCharsets.UTF_8 );
      ex.sendResponseHeaders( status, b.length );
      ex.getResponseBody().write( b );
      ex.close();
    } );
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/pentaho";
    catalog = new ServerConnections( base, () -> Optional.of( "Basic dGVzdA==" ), Optional::empty ).catalog();
  }

  @AfterEach
  void stop() {
    server.stop( 0 );
  }

  @Test
  void listsWhatTheServerSharesWithTheUserAndNoMore() {
    assertEquals( List.of( new ConnectorCatalog.Shared( "Archive", "s3x" ), new ConnectorCatalog.Shared( "lake", "memkit" ) ),
      catalog.connections( true ) );
    assertTrue( asked.get( 0 ).startsWith( "GET /pentaho/plugin/data-access/api/v2/connector-connections/shared?access=WRITE" ),
      asked.toString() );
    assertTrue( asked.get( 0 ).endsWith( "Basic dGVzdA==" ), "as the signed-in user" );
    catalog.connections( false );
    assertTrue( asked.get( 1 ).contains( "access=READ" ) );

    List<ConnectorCatalog.Table> tables = catalog.tables( "My lake" );
    assertEquals( "sales.orders", tables.get( 0 ).toString() );
    assertEquals( "sales", tables.get( 0 ).namespaceText() );
    assertEquals( "people", tables.get( 1 ).toString() );

    ConnectorCatalog.Table people = new ConnectorCatalog.Table( List.of(), "people" );
    assertEquals( List.of( new ConnectorCatalog.Column( "id", "INTEGER", false ), new ConnectorCatalog.Column( "name", "STRING", true ) ),
      catalog.columns( "lake", people ) );
    assertTrue( asked.get( 3 ).contains( "POST" ) && asked.get( 3 ).contains( "\"name\":\"people\"" ), asked.get( 3 ) );

    ConnectorCatalog.Preview p = catalog.preview( "lake", people, List.of( "id", "name" ), 2 );
    assertEquals( List.of( "id", "name" ), p.columns() );
    assertEquals( 2, p.rows().size() );
    assertTrue( p.truncated() );
    assertTrue( asked.get( 4 ).contains( "/lake/preview?limit=2" ) && asked.get( 4 ).contains( "\"columns\":[\"id\",\"name\"]" ),
      asked.get( 4 ) );

    ConnectorException e = assertThrows( ConnectorException.class, () -> catalog.tables( "x" ) );
    assertEquals( "There is no connection named x shared with you", e.getMessage() );
  }

  @Test
  void theModesOfferedAreTheOnesTheConnectorDeclares() {
    assertEquals( EnumSet.of( WriteMode.APPEND ), ConnectorCatalog.modes( List.of( "read", "write" ) ) );
    assertEquals( EnumSet.allOf( WriteMode.class ), ConnectorCatalog.modes( List.of( "write", "replace", "upsert" ) ) );
    assertEquals( EnumSet.noneOf( WriteMode.class ), ConnectorCatalog.modes( List.of( "read", "upsert" ) ) );
    // not installed here: the server checks at each run
    assertEquals( EnumSet.allOf( WriteMode.class ), ConnectorCatalog.modes( "not-installed-here" ) );
  }
}
