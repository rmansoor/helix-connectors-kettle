package com.crosswalkdata.helix.connectors.kettle;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.helix.grants.RunGrantClient;
import org.pentaho.helix.plugins.connector.runtime.ConnectorSync;

/**
 * On a worker on another machine (CWBA-802): a run's pipeline names connector types this worker lacks, so the Tray
 * plugin asks here before it gives up. Each type is fetched from the Helix server that sent the run, with the run's
 * grant ({@link ConnectorSync}): only a connector of an installed plugin in use there, only the files its package
 * installed, each checked against its SHA-256. The plugin then loads the pipeline again.
 *
 * <p>The call's object is a {@code Map<String, Object>}: {@code types} (the connector type ids) and {@code variables}
 * (the run's {@link VariableSpace}, which carries its grant) in; {@code loaded} (the types now registered) and
 * {@code reasons} (type to why it wasn't, one sentence without paths) out.
 *
 * <p>Plain http to the server is refused unless {@value #ALLOW_HTTP}{@code =Y} is set on the worker (system property
 * or environment), like run logs over http.
 */
@ExtensionPoint( id = FetchMissingConnectors.ID, extensionPointId = FetchMissingConnectors.ID,
  description = "Fetches a connector type a run needs from the Helix server that sent it (CWBA-802)" )
public class FetchMissingConnectors implements ExtensionPointInterface {

  public static final String ID = "HelixConnectorTypesMissing";
  public static final String ALLOW_HTTP = "HELIX_CONNECTOR_FETCH_ALLOW_HTTP";
  static final String NOT_IN_USE = "its plugin is turned off or removed on the server";

  @Override
  @SuppressWarnings( "unchecked" )
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    if ( !( object instanceof Map<?, ?> m ) || !( m.get( "types" ) instanceof List<?> types )
      || !( m.get( "variables" ) instanceof VariableSpace variables ) ) {
      return;
    }
    List<String> loaded = new ArrayList<>();
    Map<String, String> reasons = new TreeMap<>();
    for ( Object t : types ) {
      if ( !( t instanceof String type ) || !ConnectorSync.TYPE.matcher( type ).matches() ) {
        continue;
      }
      String why = fetch( type, variables );
      if ( why == null ) {
        loaded.add( type );
      } else {
        reasons.put( type, why );
        log.logError( "Connector type " + type + " couldn't be fetched from the run's server: " + why );
      }
    }
    ( (Map<String, Object>) m ).put( "loaded", loaded );
    ( (Map<String, Object>) m ).put( "reasons", reasons );
  }

  /** Null when type {@code type} is registered now; else why not. */
  static String fetch( String type, VariableSpace variables ) {
    Optional<String> taken = ConnectorTypes.refused( type );
    if ( taken.isPresent() ) {
      return taken.get();
    }
    Optional<RunGrantClient> client = WorkerGrants.client( variables );
    if ( client.isEmpty() ) {
      return "the run has no grant to fetch it with";
    }
    try {
      ConnectorSync.Fetched f = new ConnectorSync( client.get(), cacheRoot(), allowHttp() ).fetch( type );
      String server = client.get().server().getHost();
      return ConnectorTypes.addFetched( f.pluginFolder(), type, server ) ? null
        : "the connector fetched from the server couldn't be loaded; the worker's log says why";
    } catch ( RunGrantClient.Refused e ) {
      return "NOT_IN_USE".equals( e.code() ) ? NOT_IN_USE : "the server refused it: " + e.getMessage();
    } catch ( ConnectorSync.Refused e ) {
      return e.getMessage();
    } catch ( IOException | RuntimeException e ) {
      return "it couldn't be fetched from the server (" + e.getClass().getSimpleName() + ")";
    }
  }

  static boolean allowHttp() {
    return "Y".equalsIgnoreCase( Const.NVL( System.getProperty( ALLOW_HTTP ), System.getenv( ALLOW_HTTP ) ) );
  }

  static Path cacheRoot() {
    return Path.of( Const.getKettleDirectory(), "helix-connectors", "fetched" );
  }
}
