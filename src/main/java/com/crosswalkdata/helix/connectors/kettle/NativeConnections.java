package com.crosswalkdata.helix.connectors.kettle;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.helix.connector.spi.ConnectionSettings;
import org.pentaho.helix.connector.spi.ConnectorContext;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ConnectorSession;
import org.pentaho.helix.connector.spi.SourceConnector;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver.Access;

/**
 * Opens a native connector connection by its name for the "Connector input" and "Connector output" steps (CWBA-624e).
 * Its connector, settings and secrets come from the Helix server: inside the server from the server itself, as the
 * user the transformation runs as; on a Tray or Carte worker through the run's grant; in the PDI designer from the
 * repository's server, as the signed-in user. The connector itself comes from the connectors loaded here (inside the
 * server, the server's). Secrets stay in memory, in the session only.
 */
public final class NativeConnections {

  static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes( 5 );

  private NativeConnections() {
  }

  /** A session open on a connection, with the class loader of its connector for each call. */
  public static final class Open implements AutoCloseable {
    private final ConnectorSession session;
    private final ClassLoader loader;
    private final String name;

    Open( ConnectorSession session, ClassLoader loader, String name ) {
      this.session = session;
      this.loader = loader;
      this.name = name;
    }

    public String name() {
      return name;
    }

    /** Runs {@code call} on the session with the connector's class loader as the thread's. */
    public <T> T call( java.util.function.Function<ConnectorSession, T> call ) {
      return in( loader, () -> call.apply( session ) );
    }

    @Override
    public void close() {
      in( loader, () -> {
        session.close();
        return null;
      } );
    }
  }

  /** Who gives native connections where this runs, for a step with these variables. */
  static Optional<NativeConnectionResolver> resolver( VariableSpace variables ) {
    Optional<NativeConnectionResolver> host = ConnectorHost.nativeResolver();
    if ( host.isPresent() ) {
      return host;
    }
    Optional<NativeConnectionResolver> worker = WorkerGrants.client( variables ).map( GrantConnections::new );
    if ( worker.isPresent() ) {
      return worker;
    }
    return DesignerConnections.resolver().filter( NativeConnectionResolver.class::isInstance )
      .map( NativeConnectionResolver.class::cast );
  }

  /**
   * Opens the connection {@code name} for {@code access}.
   *
   * @throws ConnectorException with a message that names the connection and never a value of it
   */
  public static Open open( VariableSpace variables, String name, Access access ) {
    if ( name == null || name.isBlank() ) {
      throw new ConnectorException( ConnectorException.Reason.CONFIG, "Choose a connector connection" );
    }
    NativeConnectionResolver resolver = resolver( variables ).orElseThrow( () -> new ConnectorException(
      ConnectorException.Reason.CONFIG, "The connector connection " + name + " needs a Helix server: run it in Helix,"
      + " on a worker Helix sent it to, or in the designer signed in to a Helix repository" ) );
    NativeConnectionResolver.Resolved r = resolver.resolve( name, access ).orElseThrow( () -> new ConnectorException(
      ConnectorException.Reason.AUTH, "There is no connector connection named " + name + " that you can use for "
      + ( access == Access.WRITE ? "writing" : "reading" ) ) );
    ConnectorRegistry registry = ConnectorHost.registry().orElseGet( ConnectorTypes::registry );
    ConnectorRegistry.Connector connector = registry == null ? null : registry.connector( r.connectorId() ).orElse( null );
    SourceConnector source = connector == null ? null : connector.source().orElse( null );
    if ( source == null ) {
      throw new ConnectorException( ConnectorException.Reason.CONFIG, "The connector " + r.connectorId()
        + " of the connection " + name + " isn't installed here" );
    }
    Duration timeout = timeout( connector );
    Map<String, String> secrets = r.secrets();
    ConnectorSession session = in( connector.classLoader(), () -> source.open( new ConnectionSettings( connectorSettings( r.settings() ) ),
      secrets::get, ConnectorContext.of( timeout ) ) );
    return new Open( session, connector.classLoader(), name );
  }

  private static Duration timeout( ConnectorRegistry.Connector connector ) {
    try {
      Integer s = connector.descriptor().limits() == null ? null : connector.descriptor().limits().queryTimeoutSeconds();
      return s == null || s <= 0 ? DEFAULT_TIMEOUT : Duration.ofSeconds( s );
    } catch ( RuntimeException e ) {
      return DEFAULT_TIMEOUT;
    }
  }

  static <T> T in( ClassLoader loader, Supplier<T> call ) {
    Thread t = Thread.currentThread();
    ClassLoader before = t.getContextClassLoader();
    t.setContextClassLoader( loader );
    try {
      return call.get();
    } finally {
      t.setContextClassLoader( before );
    }
  }

  /** Helix's own "Usable by workers" setting is the server's to check, never the connector's. */
  static final String USABLE_BY_WORKERS = "HELIX_USABLE_BY_WORKERS";

  static java.util.Map<String, String> connectorSettings( java.util.Map<String, String> settings ) {
    java.util.Map<String, String> s = new java.util.LinkedHashMap<>( settings );
    s.remove( USABLE_BY_WORKERS );
    return s;
  }

  /** A server's answer: {@code {"connector": id, "settings": {...}, "secrets": {...}}}. */
  static NativeConnectionResolver.Resolved parse( String body ) {
    Object json;
    try {
      json = body == null ? null : new JSONParser().parse( body );
    } catch ( Exception e ) {
      json = null;
    }
    if ( !( json instanceof JSONObject o ) || !( o.get( "connector" ) instanceof String connector ) ) {
      throw new ConnectorException( ConnectorException.Reason.OTHER, "the server's answer can't be read" );
    }
    return new NativeConnectionResolver.Resolved( connector, strings( o.get( "settings" ) ), strings( o.get( "secrets" ) ) );
  }

  private static Map<String, String> strings( Object o ) {
    Map<String, String> out = new HashMap<>();
    if ( o instanceof Map<?, ?> m ) {
      m.forEach( ( k, v ) -> {
        if ( k != null && v != null ) {
          out.put( k.toString(), v.toString() );
        }
      } );
    }
    return out;
  }
}
