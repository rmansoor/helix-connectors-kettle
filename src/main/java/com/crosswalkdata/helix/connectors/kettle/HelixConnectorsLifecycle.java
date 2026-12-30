package com.crosswalkdata.helix.connectors.kettle;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.annotations.KettleLifecyclePlugin;
import org.pentaho.di.core.lifecycle.KettleLifecycleListener;
import org.pentaho.di.core.lifecycle.LifecycleException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.plugins.PluginFolder;
import org.pentaho.di.core.plugins.PluginFolderInterface;

/**
 * At Kettle's start (Spoon, Pan, Kitchen, Carte), registers the connector types of the installed connector plugins
 * (CWBA-624). A connector that can't load is logged and left out; Kettle starts either way.
 *
 * <p>Customer-supplied drivers come from {@code HELIX_CONNECTOR_DRIVERS} (a Kettle variable or system property), by
 * default {@code connector-drivers} next to the first plugins folder: one folder per connector id.
 *
 * <p>{@code HELIX_CONNECTOR_FOLDERS}: server folders whose installed plugins' connectors also load, checked (CWBA-799,
 * {@link ServerConnectors}); {@code HELIX_CONNECTOR_RESCAN_SECONDS}: how often those are looked at again (30; 0: never).
 * {@code HELIX_CONNECTOR_PLUGINS}: only these plugin folders of them, so the folders needn't be listable (CWDI-392).
 */
@KettleLifecyclePlugin( id = "HelixConnectors", name = "Helix connectors" )
public class HelixConnectorsLifecycle implements KettleLifecycleListener {

  public static final String DRIVERS = "HELIX_CONNECTOR_DRIVERS";

  @Override
  public void onEnvironmentInit() throws LifecycleException {
    try {
      List<Path> bases = new ArrayList<>();
      for ( PluginFolderInterface f : PluginFolder.populateFolders( null ) ) {
        bases.add( Path.of( f.getFolder() ).toAbsolutePath().normalize() );
      }
      String d = Const.NVL( System.getProperty( DRIVERS ), System.getenv( DRIVERS ) );
      Path drivers = d != null && !d.isBlank() ? Path.of( d )
        : bases.isEmpty() ? null : bases.get( 0 ).resolveSibling( "connector-drivers" );
      // CWBA-799: the bundled worker also loads its server's installed connectors, checked
      List<Path> serverFolders = ServerConnectors.configured( setting( ServerConnectors.FOLDERS ) );
      int rescan = ServerConnectors.rescanSeconds( setting( ServerConnectors.RESCAN_SECONDS ) );
      ConnectorTypes.register( bases, serverFolders, drivers, rescan );
    } catch ( Exception | LinkageError e ) {
      new LogChannel( "Helix connectors" ).logError( "Connector types couldn't be registered: " + e.getMessage(), e );
    }
  }

  private static String setting( String name ) {
    return Const.NVL( System.getProperty( name ), System.getenv( name ) );
  }

  @Override
  public void onEnvironmentShutdown() {
    ConnectorTypes.unregister();
  }
}
