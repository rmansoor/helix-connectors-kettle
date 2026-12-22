package org.pentaho.helix.kettle.connectors;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.grants.RunGrantClient;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;

/**
 * A connection's details for a run on a worker (CWBA-624d), from the Helix server, through the run's grant: the server
 * answers as the run's owner, for the connections the grant covers, unless the connection is kept on the server
 * ("Usable by workers" off). The details stay in memory and go straight to the driver.
 */
public final class GrantConnections implements ConnectionResolver {

  static final String PATH = RunGrantClient.API + "connections/resolve";

  private final RunGrantClient client;

  public GrantConnections( RunGrantClient client ) {
    this.client = client;
  }

  @Override
  @SuppressWarnings( "unchecked" )
  public Optional<Resolved> resolve( String connectorId, String connectionName ) {
    JSONObject body = new JSONObject();
    body.put( "connector", connectorId );
    body.put( "name", connectionName );
    HttpResponse<String> res;
    try {
      res = client.post( PATH, body.toJSONString().getBytes( StandardCharsets.UTF_8 ) );
    } catch ( RunGrantClient.Refused e ) {
      throw refusal( e.status(), e.getMessage() );
    } catch ( IOException e ) {
      throw new ConnectorException( ConnectorException.Reason.UNREACHABLE,
        "the server " + client.server().getHost() + " can't be reached for its details" );
    }
    if ( res.statusCode() == 404 ) {
      return Optional.empty();
    }
    JSONObject json = parse( res.body() );
    if ( res.statusCode() == 200 && json != null && json.get( "url" ) instanceof String url ) {
      Map<String, String> props = new HashMap<>();
      if ( json.get( "properties" ) instanceof Map<?, ?> m ) {
        m.forEach( ( k, v ) -> {
          if ( k != null && v != null ) {
            props.put( k.toString(), v.toString() );
          }
        } );
      }
      return Optional.of( new Resolved( url, props ) );
    }
    String message = json != null && json.get( "message" ) instanceof String s ? s : null;
    throw refusal( res.statusCode(), message );
  }

  private static ConnectorException refusal( int status, String message ) {
    if ( status == 401 ) {
      return new ConnectorException( ConnectorException.Reason.AUTH, "this run's grant can't be used" );
    }
    if ( status == 403 ) {
      return new ConnectorException( ConnectorException.Reason.AUTH, message != null ? message : "the server refused it" );
    }
    if ( status == 409 ) {
      return new ConnectorException( ConnectorException.Reason.CONFIG, message != null ? message : "the server can't open it as saved" );
    }
    return new ConnectorException( ConnectorException.Reason.OTHER, "the server answered " + status );
  }

  private static JSONObject parse( String body ) {
    try {
      return body == null || body.isBlank() ? null : new JSONParser().parse( body ) instanceof JSONObject o ? o : null;
    } catch ( Exception e ) {
      return null;
    }
  }

  @Override
  public String toString() {
    return "GrantConnections[" + client.server() + "]";
  }
}
