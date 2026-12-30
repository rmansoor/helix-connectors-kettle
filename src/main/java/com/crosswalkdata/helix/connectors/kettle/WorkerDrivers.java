package com.crosswalkdata.helix.connectors.kettle;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.helix.grants.RunGrantClient;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;
import org.pentaho.helix.plugins.connector.runtime.DriverStore;
import org.pentaho.helix.plugins.connector.runtime.DriverSync;

/**
 * On a Tray or Carte worker (CWBA-772): when a run opens a connection whose connector waits for its
 * customer-installed driver, the driver comes from the Helix server that sent the run, with the run's grant, and the
 * connector loads. Only the server the worker is registered with is asked, never the internet; the server gives the
 * driver only for a connection the run's grant covers. What was fetched is in the worker's log and recorded in the
 * drivers folder with source {@code server}.
 */
final class WorkerDrivers {

  private static final LogChannelInterface LOG = new LogChannel( "Helix connectors" );

  private WorkerDrivers() {
  }

  /**
   * The connector, loaded with the driver its server gives for connection {@code connection}; empty when the
   * connector doesn't wait for a driver here or the run has no grant.
   */
  static Optional<ConnectorRegistry.Connector> fetch( String connectorId, String runId, String connection )
    throws SQLException {
    Optional<ConnectorDescriptor> d = ConnectorTypes.waiting( connectorId );
    if ( d.isEmpty() || connection == null || connection.isEmpty() ) {
      return Optional.empty();
    }
    Optional<RunGrantClient> client = WorkerGrants.client( runId );
    Optional<Path> drivers = ConnectorTypes.drivers();
    if ( client.isEmpty() || drivers.isEmpty() ) {
      throw new SQLException( "The connector " + connectorId + " waits for its driver ("
        + String.join( ", ", d.get().driver().files() ) + "); install it on this machine", "08001" );
    }
    // one fetch at a time: two steps of a run may open the connection together
    synchronized ( WorkerDrivers.class ) {
      Optional<ConnectorRegistry.Connector> already = ConnectorTypes.connector( connectorId );
      if ( already.isPresent() ) {
        return already;
      }
      try {
        List<DriverStore.Change> changes = new DriverSync( client.get(), drivers.get(), Clock.systemUTC() )
          .fetch( d.get(), connection );
        for ( DriverStore.Change c : changes ) {
          LOG.logBasic( c.line() + " run=" + runId );
        }
        Optional<ConnectorRegistry.Connector> loaded = ConnectorTypes.loadWaiting( connectorId );
        if ( loaded.isEmpty() ) {
          throw new SQLException( "The connector " + connectorId + " still waits for its driver after the server's "
            + "files were fetched", "08001" );
        }
        return loaded;
      } catch ( RunGrantClient.Refused e ) {
        throw new SQLException( "The connector " + connectorId + " waits for its driver, and the server refused it: "
          + e.getMessage(), "08001", e );
      } catch ( DriverStore.RefusedChange e ) {
        LOG.logError( "connector driver check failed: connector=" + connectorId + " run=" + runId + " reason=\""
          + e.getMessage() + "\"" );
        throw new SQLException( "The driver of the connector " + connectorId + " failed its check: " + e.getMessage(),
          "08001", e );
      } catch ( IOException e ) {
        throw new SQLException( "The connector " + connectorId + " waits for its driver, and it couldn't be fetched "
          + "from the server: " + e.getMessage(), "08001", e );
      }
    }
  }
}
