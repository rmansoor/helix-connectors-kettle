package com.crosswalkdata.helix.connectors.kettle;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver;

/**
 * Asks a Helix server for a saved connection's details by its name, as the user signed in to its repository (CWBA-624c).
 * The PDI designer uses it while it is connected to the server's repository: the connection list comes from the
 * repository as before, and when a transformation opens a connection of a connector's type, its URL, user, password
 * and other settings come from the server, in memory only, if that user may use the connection.
 *
 * <p>The server answers {@code POST api/connectors/v1/connections/resolve}: 200 with the details, 404 when the user
 * has no such connection (Kettle then uses the transformation's own settings), 403 when it refuses, 409 when the
 * connection can't be opened as saved. Nothing here is logged or cached; the values are passed straight to the driver.
 */
public final class ServerConnections implements ConnectionResolver, NativeConnectionResolver {

  static final String PATH = "api/connectors/v1/connections/resolve";
  /** Native connections (CWBA-624e): the connector, its settings and secrets, for the access a step needs. */
  static final String NATIVE_PATH = "api/connectors/v1/connections/native";
  static final Duration TIMEOUT = Duration.ofSeconds( 15 );

  private final URI base;
  private final URI endpoint;
  private final URI nativeEndpoint;
  private final Supplier<Optional<String>> authorization;
  private final Supplier<Optional<String>> cookie;
  private final HttpClient http;

  /**
   * @param server        the server's base URL, as the repository has it ({@code http://host:8080/pentaho})
   * @param authorization the {@code Authorization} header for each call, if the user signed in with a password
   * @param cookie        the {@code Cookie} header for each call, if the user signed in through the browser
   */
  public ServerConnections( String server, Supplier<Optional<String>> authorization, Supplier<Optional<String>> cookie ) {
    this( server, authorization, cookie, HttpClient.newBuilder().connectTimeout( TIMEOUT )
      .followRedirects( HttpClient.Redirect.NEVER ).build() );
  }

  ServerConnections( String server, Supplier<Optional<String>> authorization, Supplier<Optional<String>> cookie,
                     HttpClient http ) {
    this.endpoint = endpoint( server );
    this.base = URI.create( server.endsWith( "/" ) ? server : server + "/" );
    this.nativeEndpoint = endpoint.resolve( "native" );
    this.authorization = Objects.requireNonNull( authorization );
    this.cookie = Objects.requireNonNull( cookie );
    this.http = http;
  }

  static URI endpoint( String server ) {
    if ( server == null || server.isBlank() ) {
      throw new IllegalArgumentException( "no server URL" );
    }
    URI base = URI.create( server.endsWith( "/" ) ? server : server + "/" );
    if ( !"http".equalsIgnoreCase( base.getScheme() ) && !"https".equalsIgnoreCase( base.getScheme() ) ) {
      throw new IllegalArgumentException( "the server URL must be http or https" );
    }
    if ( base.getRawUserInfo() != null ) {
      throw new IllegalArgumentException( "the server URL must not carry a user" );
    }
    return base.resolve( PATH );
  }

  /**
   * What the designer's step dialogs may list on this server (CWBA-757): the connector connections shared with the
   * signed-in user, their tables, columns and first rows. Never a setting or a secret.
   */
  public ConnectorCatalog catalog() {
    return new ConnectorCatalog( base, authorization, cookie, http );
  }

  /** Where the requests go, for messages. */
  public URI endpoint() {
    return endpoint;
  }

  @Override
  @SuppressWarnings( "unchecked" )
  public Optional<ConnectionResolver.Resolved> resolve( String connectorId, String connectionName ) {
    if ( connectionName == null || connectionName.isBlank() ) {
      return Optional.empty();
    }
    JSONObject body = new JSONObject();
    body.put( "connector", connectorId );
    body.put( "name", connectionName );
    HttpResponse<String> res = send( endpoint, body );
    int status = res.statusCode();
    if ( status == 404 ) {
      return Optional.empty();
    }
    JSONObject json = parse( res.body() );
    if ( status == 200 && json != null && json.get( "url" ) instanceof String url ) {
      Map<String, String> props = new HashMap<>();
      if ( json.get( "properties" ) instanceof Map<?, ?> m ) {
        m.forEach( ( k, v ) -> {
          if ( k != null && v != null ) {
            props.put( k.toString(), v.toString() );
          }
        } );
      }
      return Optional.of( new ConnectionResolver.Resolved( url, props ) );
    }
    throw refusal( res );
  }

  @Override
  @SuppressWarnings( "unchecked" )
  public Optional<NativeConnectionResolver.Resolved> resolve( String connectionName, Access access ) {
    if ( connectionName == null || connectionName.isBlank() ) {
      return Optional.empty();
    }
    JSONObject body = new JSONObject();
    body.put( "name", connectionName );
    body.put( "access", access.name() );
    HttpResponse<String> res = send( nativeEndpoint, body );
    if ( res.statusCode() == 404 ) {
      return Optional.empty();
    }
    if ( res.statusCode() == 200 ) {
      return Optional.of( NativeConnections.parse( res.body() ) );
    }
    throw refusal( res );
  }

  private static ConnectorException refusal( HttpResponse<String> res ) {
    int status = res.statusCode();
    JSONObject json = parse( res.body() );
    String reason = json != null && json.get( "message" ) instanceof String s ? s : null;
    if ( status == 401 ) {
      return new ConnectorException( ConnectorException.Reason.AUTH,
        "the server wants you to sign in to its repository again" );
    }
    if ( status == 403 ) {
      return new ConnectorException( ConnectorException.Reason.AUTH,
        reason != null ? reason : "the server doesn't let you use it here" );
    }
    if ( status == 409 ) {
      return new ConnectorException( ConnectorException.Reason.CONFIG,
        reason != null ? reason : "the server can't open it as saved" );
    }
    return new ConnectorException( ConnectorException.Reason.OTHER,
      "the server answered " + status + " when asked for its details" );
  }

  private HttpResponse<String> send( URI to, JSONObject body ) {
    HttpRequest.Builder req = HttpRequest.newBuilder( to ).timeout( TIMEOUT )
      .header( "Content-Type", "application/json" ).header( "Accept", "application/json" )
      .POST( HttpRequest.BodyPublishers.ofString( body.toJSONString() ) );
    authorization.get().ifPresent( a -> req.header( "Authorization", a ) );
    cookie.get().ifPresent( c -> req.header( "Cookie", c ) );
    try {
      return http.send( req.build(), HttpResponse.BodyHandlers.ofString() );
    } catch ( IOException e ) {
      throw new ConnectorException( ConnectorException.Reason.UNREACHABLE,
        "the server " + endpoint.getHost() + " can't be reached for its details" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new ConnectorException( ConnectorException.Reason.CANCELLED, "cancelled" );
    }
  }

  private static JSONObject parse( String body ) {
    if ( body == null || body.isBlank() ) {
      return null;
    }
    try {
      return new JSONParser().parse( body ) instanceof JSONObject o ? o : null;
    } catch ( ParseException | RuntimeException e ) {
      return null;
    }
  }

  @Override
  public String toString() {
    return "ServerConnections[" + endpoint + "]";
  }
}
