package com.crosswalkdata.helix.connectors.kettle;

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
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver;

/**
 * A connection's details for a run on a worker (CWBA-624d), from the Helix server, through the run's grant: the server
 * answers as the run's owner, for the connections the grant covers, unless the connection is kept on the server
 * ("Usable by workers" off). The details stay in memory and go straight to the driver.
 */
public final class GrantConnections implements ConnectionResolver, NativeConnectionResolver {

  static final String PATH = RunGrantClient.API + "connections/resolve";
  static final String NATIVE_PATH = RunGrantClient.API + "connections/native";

  private final RunGrantClient client;

  public GrantConnections( RunGrantClient client ) {
    this.client = client;
  }

  @Override
  @SuppressWarnings( "unchecked" )
  public Optional<ConnectionResolver.Resolved> resolve( String connectorId, String connectionName ) {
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
      return Optional.of( new ConnectionResolver.Resolved( url, props ) );
    }
    String message = json != null && json.get( "message" ) instanceof String s ? s : null;
    throw refusal( res.statusCode(), message );
  }

  /** A native connection for a step of this run (CWBA-624e), as the run's owner, if the grant covers it. */
  @Override
  @SuppressWarnings( "unchecked" )
  public Optional<NativeConnectionResolver.Resolved> resolve( String connectionName, Access access ) {
    JSONObject body = new JSONObject();
    body.put( "name", connectionName );
    body.put( "access", access.name() );
    HttpResponse<String> res;
    try {
      res = client.post( NATIVE_PATH, body.toJSONString().getBytes( StandardCharsets.UTF_8 ) );
    } catch ( RunGrantClient.Refused e ) {
      throw refusal( e.status(), e.getMessage() );
    } catch ( IOException e ) {
      throw new ConnectorException( ConnectorException.Reason.UNREACHABLE,
        "the server " + client.server().getHost() + " can't be reached for its details" );
    }
    if ( res.statusCode() == 404 ) {
      return Optional.empty();
    }
    if ( res.statusCode() == 200 ) {
      return Optional.of( NativeConnections.parse( res.body() ) );
    }
    JSONObject json = parse( res.body() );
    throw refusal( res.statusCode(), json != null && json.get( "message" ) instanceof String s ? s : null );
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
