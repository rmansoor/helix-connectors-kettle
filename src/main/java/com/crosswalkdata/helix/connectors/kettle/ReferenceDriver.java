package com.crosswalkdata.helix.connectors.kettle;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Optional;
import java.util.Properties;
import java.util.logging.Logger;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;

/**
 * Opens the connections of connector types (CWBA-624b), given as {@link ReferenceUrls}, always with that connector's
 * own driver. With a host's resolver, it asks for the connection's URL and properties by its name: the resolved
 * settings and secrets stay in this call, and never reach the transformation, its XML or the log.
 *
 * <p>Without a resolver, or when it doesn't know the connection (or the caller may not use it), the connection's own
 * URL and the user and password Kettle passes are used; a connection without settings of its own then fails.
 */
public final class ReferenceDriver implements Driver {

  @Override
  public boolean acceptsURL( String url ) {
    return ReferenceUrls.is( url );
  }

  @Override
  public Connection connect( String url, Properties info ) throws SQLException {
    if ( !acceptsURL( url ) ) {
      return null;
    }
    ReferenceUrls.Ref ref = ReferenceUrls.parse( url )
      .orElseThrow( () -> new SQLException( "This connection reference can't be read", "08001" ) );
    ConnectorBinding binding = ConnectorTypes.binding( ref.typeId() )
      .orElseThrow( () -> new SQLException( "The connector type " + ref.typeId() + " isn't installed here", "08001" ) );
    Optional<ConnectorRegistry.Connector> found = ConnectorTypes.connector( binding.connectorId() );
    // CWBA-998: a connection of a built-in type whose connector isn't installed on this server
    Optional<String> needed = found.isEmpty() ? ConnectorTypes.missingConnectorOf( ref.typeId() ) : Optional.empty();
    if ( needed.isPresent() ) {
      throw new SQLException( "The connection " + ( ref.name().isEmpty() ? "" : ref.name() + " " ) + "is of type "
        + ref.typeId() + ", which the connector " + needed.get() + " replaces on this server; install it "
        + "(Administration > Plugins)", "08001" );
    }
    if ( found.isEmpty() ) {
      // CWBA-772: on a worker, a connector waiting for its customer-installed driver gets it from the run's server
      found = WorkerDrivers.fetch( binding.connectorId(), ref.run(), ref.name() );
    }
    ConnectorRegistry.Connector connector = found
      .orElseThrow( () -> new SQLException( "The connector " + binding.connectorId() + " isn't loaded", "08001" ) );
    Optional<ConnectionResolver> resolver = ref.name().isEmpty() ? Optional.empty() : ConnectorTypes.resolver( ref.run() );
    Optional<ConnectionResolver.Resolved> resolved;
    try {
      resolved = resolver.flatMap( r -> r.resolve( binding.connectorId(), ref.name() ) );
    } catch ( ConnectorException e ) {
      throw new SQLException( "The connection " + ref.name() + " can't be used: " + e.getMessage(), "08001", e );
    }
    if ( resolved.isPresent() ) {
      Properties p = new Properties();
      p.putAll( resolved.get().properties() );
      return connector.connect( resolved.get().url(), p );
    }
    if ( ref.own().isEmpty() ) {
      throw new SQLException( resolver.isPresent()
        ? "There is no connection named " + ref.name() + " that you can use"
        : "The connection " + ref.name() + " has no host, database or other settings", "08001" );
    }
    return connector.connect( ref.own(), info );
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo( String url, Properties info ) {
    return new DriverPropertyInfo[ 0 ];
  }

  @Override
  public int getMajorVersion() {
    return 1;
  }

  @Override
  public int getMinorVersion() {
    return 0;
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
