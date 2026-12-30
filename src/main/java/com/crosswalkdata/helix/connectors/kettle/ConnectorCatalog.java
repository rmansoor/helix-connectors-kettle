package com.crosswalkdata.helix.connectors.kettle;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;

/**
 * What the "Connector input" and "Connector output" dialogs show in the PDI designer (CWBA-757), from the Helix server
 * whose repository the designer is signed in to, as the signed-in user: the connector connections shared with that
 * user for reading or writing, a connection's tables, a table's columns and its first rows.
 *
 * <p>The server answers from data-access's {@code api/v2/connector-connections/shared} (CWBA-627), which never returns a
 * setting or a secret of a connection; nothing here asks for one, keeps one or logs one.
 */
public final class ConnectorCatalog {

  static final String PATH = "plugin/data-access/api/v2/connector-connections/shared";
  static final Duration TIMEOUT = Duration.ofSeconds( 30 );

  /** A connection shared with the user: its name and its connector's id. */
  public record Shared( String name, String connector ) {
  }

  /** A table: its namespace (may be empty) and name. */
  public record Table( List<String> namespace, String name ) {
    /** The namespace as the steps keep it: its parts joined with dots. */
    public String namespaceText() {
      return String.join( ".", namespace );
    }

    @Override
    public String toString() {
      return namespace.isEmpty() ? name : namespaceText() + "." + name;
    }
  }

  /** A column: its name, its portable type and whether it may be empty. */
  public record Column( String name, String type, boolean nullable ) {
  }

  /** First rows of a table. */
  public record Preview( List<String> columns, List<List<Object>> rows, boolean truncated ) {
  }

  private final URI shared;
  private final Supplier<Optional<String>> authorization;
  private final Supplier<Optional<String>> cookie;
  private final HttpClient http;

  ConnectorCatalog( URI base, Supplier<Optional<String>> authorization, Supplier<Optional<String>> cookie, HttpClient http ) {
    this.shared = base.resolve( PATH );
    this.authorization = authorization;
    this.cookie = cookie;
    this.http = http;
  }

  /** The catalog of the server the designer is signed in to, if it is a Helix server's repository. */
  public static Optional<ConnectorCatalog> ofDesigner() {
    return DesignerConnections.resolver().filter( ServerConnections.class::isInstance ).map( ServerConnections.class::cast )
      .map( ServerConnections::catalog );
  }

  /** The connections shared with the user for {@code write} ? writing : reading, by name. */
  public List<Shared> connections( boolean write ) {
    Object json = get( URI.create( shared + "?access=" + ( write ? "WRITE" : "READ" ) ) );
    List<Shared> out = new ArrayList<>();
    for ( Object o : array( json ) ) {
      if ( o instanceof Map<?, ?> m && m.get( "name" ) instanceof String name ) {
        out.add( new Shared( name, m.get( "connector" ) instanceof String c ? c : "" ) );
      }
    }
    out.sort( ( a, b ) -> a.name().compareToIgnoreCase( b.name() ) );
    return out;
  }

  /** The tables the connection {@code name} offers. */
  public List<Table> tables( String name ) {
    Object json = get( at( name, "tables" ) );
    List<Table> out = new ArrayList<>();
    for ( Object o : array( json ) ) {
      if ( o instanceof Map<?, ?> m && m.get( "name" ) instanceof String t ) {
        out.add( new Table( strings( m.get( "namespace" ) ), t ) );
      }
    }
    return out;
  }

  /** The columns of {@code table}. */
  @SuppressWarnings( "unchecked" )
  public List<Column> columns( String name, Table table ) {
    Object json = post( at( name, "columns" ), body( table ) );
    List<Column> out = new ArrayList<>();
    for ( Object o : array( json ) ) {
      if ( o instanceof Map<?, ?> m && m.get( "name" ) instanceof String c ) {
        out.add( new Column( c, m.get( "type" ) == null ? "" : m.get( "type" ).toString(),
          !Boolean.FALSE.equals( m.get( "nullable" ) ) ) );
      }
    }
    return out;
  }

  /** Up to {@code limit} first rows of {@code table}, of {@code columns} (all when empty). */
  @SuppressWarnings( "unchecked" )
  public Preview preview( String name, Table table, List<String> columns, int limit ) {
    JSONObject body = body( table );
    if ( columns != null && !columns.isEmpty() ) {
      JSONArray cols = new JSONArray();
      cols.addAll( columns );
      body.put( "columns", cols );
    }
    Object json = post( URI.create( at( name, "preview" ) + "?limit=" + Math.max( 1, limit ) ), body );
    if ( !( json instanceof Map<?, ?> m ) ) {
      throw new ConnectorException( ConnectorException.Reason.OTHER, "the server's preview can't be read" );
    }
    List<String> cols = new ArrayList<>();
    for ( Object c : array( m.get( "columns" ) ) ) {
      cols.add( c instanceof Map<?, ?> cm && cm.get( "name" ) != null ? cm.get( "name" ).toString() : String.valueOf( c ) );
    }
    List<List<Object>> rows = new ArrayList<>();
    for ( Object r : array( m.get( "rows" ) ) ) {
      rows.add( r instanceof List<?> l ? new ArrayList<>( l ) : List.of( r ) );
    }
    return new Preview( cols, rows, Boolean.TRUE.equals( m.get( "truncated" ) ) );
  }

  /**
   * The write modes a connector declares (APPEND with {@code write}, REPLACE with {@code replace}, UPSERT with
   * {@code upsert}), from the connectors installed here; all three when the connector isn't installed here, since
   * the server checks again at each run.
   */
  public static Set<WriteMode> modes( String connectorId ) {
    ConnectorRegistry registry = ConnectorTypes.registry();
    ConnectorDescriptor d = registry == null || connectorId == null ? null
      : registry.connector( connectorId ).map( ConnectorRegistry.Connector::descriptor ).orElse( null );
    if ( d == null ) {
      return EnumSet.allOf( WriteMode.class );
    }
    return modes( d.capabilities().stream().map( ConnectorDescriptor.Capability::json ).toList() );
  }

  static Set<WriteMode> modes( java.util.Collection<String> capabilities ) {
    Set<WriteMode> out = EnumSet.noneOf( WriteMode.class );
    Set<String> caps = new java.util.HashSet<>();
    capabilities.forEach( c -> caps.add( c.toLowerCase( Locale.ROOT ) ) );
    if ( caps.contains( "write" ) ) {
      out.add( WriteMode.APPEND );
      if ( caps.contains( "replace" ) ) {
        out.add( WriteMode.REPLACE );
      }
      if ( caps.contains( "upsert" ) ) {
        out.add( WriteMode.UPSERT );
      }
    }
    return out;
  }

  private URI at( String name, String what ) {
    return URI.create( shared + "/" + URLEncoder.encode( name, StandardCharsets.UTF_8 ).replace( "+", "%20" ) + "/" + what );
  }

  @SuppressWarnings( "unchecked" )
  private static JSONObject body( Table table ) {
    JSONObject o = new JSONObject();
    JSONArray ns = new JSONArray();
    ns.addAll( table.namespace() );
    o.put( "namespace", ns );
    o.put( "name", table.name() );
    return o;
  }

  private Object get( URI to ) {
    return send( HttpRequest.newBuilder( to ).GET() );
  }

  private Object post( URI to, JSONObject body ) {
    return send( HttpRequest.newBuilder( to ).header( "Content-Type", "application/json" )
      .POST( HttpRequest.BodyPublishers.ofString( body.toJSONString() ) ) );
  }

  private Object send( HttpRequest.Builder req ) {
    req.timeout( TIMEOUT ).header( "Accept", "application/json" );
    authorization.get().ifPresent( a -> req.header( "Authorization", a ) );
    cookie.get().ifPresent( c -> req.header( "Cookie", c ) );
    HttpResponse<String> res;
    try {
      res = http.send( req.build(), HttpResponse.BodyHandlers.ofString() );
    } catch ( IOException e ) {
      throw new ConnectorException( ConnectorException.Reason.UNREACHABLE, "the server " + shared.getHost()
        + " can't be reached" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new ConnectorException( ConnectorException.Reason.CANCELLED, "cancelled" );
    }
    Object json = parse( res.body() );
    int status = res.statusCode();
    if ( status == 200 ) {
      return json;
    }
    String reason = json instanceof Map<?, ?> m && m.get( "message" ) instanceof String s ? s : null;
    if ( status == 401 ) {
      throw new ConnectorException( ConnectorException.Reason.AUTH, "the server wants you to sign in to its repository again" );
    }
    if ( status == 403 || status == 404 ) {
      throw new ConnectorException( ConnectorException.Reason.AUTH, reason != null ? reason
        : "the server has no such connection shared with you" );
    }
    throw new ConnectorException( ConnectorException.Reason.OTHER, reason != null ? reason
      : "the server answered " + status );
  }

  private static Object parse( String body ) {
    try {
      return body == null || body.isBlank() ? null : new JSONParser().parse( body );
    } catch ( Exception e ) {
      return null;
    }
  }

  private static List<?> array( Object o ) {
    return o instanceof List<?> l ? l : List.of();
  }

  private static List<String> strings( Object o ) {
    List<String> out = new ArrayList<>();
    for ( Object x : array( o ) ) {
      if ( x != null ) {
        out.add( x.toString() );
      }
    }
    return out;
  }
}
