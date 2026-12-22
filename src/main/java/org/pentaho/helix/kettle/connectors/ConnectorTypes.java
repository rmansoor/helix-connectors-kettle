package org.pentaho.helix.kettle.connectors;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettlePluginException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.runtime.ConnectorRegistry;

/**
 * Registers a Kettle database type for each JDBC connector installed in Kettle's plugin folders (CWBA-624). A
 * connector plugin's PDI part is {@code plugins/<plugin>/connectors/<id>/connector.json} with its jars in
 * {@code lib/}, the same layout as on the server; this plugin, in {@code plugins/helix-connectors-kettle}, loads them
 * all with helix-plugin-core's {@link ConnectorRegistry}, each connector in its own class loader. Kettle then loads
 * the driver from that class loader, so no driver goes in Kettle's lib folder.
 *
 * <p>A connector type's id is the platform's connection type, {@code CONNECTOR_<ID>}, so a connection saved on the
 * server is the same type in a transformation.
 */
public final class ConnectorTypes {

  private static final LogChannelInterface LOG = new LogChannel( "Helix connectors" );

  private static ConnectorRegistry registry;
  private static final Map<String, ConnectorDatabasePlugin> registered = new TreeMap<>();

  private ConnectorTypes() {
  }

  /**
   * Loads the connectors of the plugin folders under {@code pluginBases} and registers their types. Customer-supplied
   * drivers come from {@code drivers} (one folder per connector id), when given. Calling it again replaces what an
   * earlier call registered.
   *
   * @return the connector types now registered, by type id
   */
  public static synchronized Map<String, ConnectorBinding> register( List<Path> pluginBases, Path drivers )
    throws IOException {
    unregister();
    List<Path> plugins = new ArrayList<>();
    for ( Path base : pluginBases ) {
      if ( !Files.isDirectory( base ) ) {
        continue;
      }
      try ( DirectoryStream<Path> s = Files.newDirectoryStream( base ) ) {
        for ( Path p : s ) {
          if ( Files.isDirectory( p.resolve( ConnectorDescriptor.FOLDER ) ) ) {
            plugins.add( p );
          }
        }
      }
    }
    plugins.sort( null );
    ConnectorRegistry.Options options = new ConnectorRegistry.Options( ConnectorTypes.class.getClassLoader(),
      ConnectorRegistry.SHARED_PACKAGES, true );
    registry = ConnectorRegistry.loadPlugins( plugins, drivers, options );
    for ( ConnectorRegistry.Problem p : registry.problems() ) {
      LOG.logError( "The connector " + p.connectorId() + " in " + p.where() + " can't be used: " + p.message() );
    }
    for ( ConnectorRegistry.Waiting w : registry.waiting() ) {
      LOG.logBasic( "The connector " + w.descriptor().id() + " waits for its driver files in " + w.drivers() );
    }
    PluginRegistry kettle = PluginRegistry.getInstance();
    Map<String, ConnectorBinding> out = new TreeMap<>();
    for ( ConnectorRegistry.Connector c : registry.connectors() ) {
      ConnectorDescriptor d = c.descriptor();
      if ( d.kind() != ConnectorDescriptor.Kind.JDBC ) {
        continue; // native connectors get steps of their own (CWBA-624e)
      }
      ConnectorBinding b = ConnectorBinding.of( d );
      if ( kettle.getPlugin( DatabasePluginType.class, b.typeId() ) != null ) {
        LOG.logError( "The connector type " + b.typeId() + " is already registered; the connector " + d.id()
          + " is left out" );
        continue;
      }
      if ( !KettleTypes.known( b.kettleType() ) ) {
        LOG.logBasic( "The connector " + d.id() + " names Kettle type " + b.kettleType()
          + ", which has no SQL of its own here; it uses Kettle's generic SQL" );
      }
      ConnectorDatabasePlugin plugin = new ConnectorDatabasePlugin( b, c.classLoader() );
      try {
        if ( c.classLoader() instanceof URLClassLoader u ) {
          kettle.addClassLoader( u, plugin );
        }
        kettle.registerPlugin( DatabasePluginType.class, plugin );
        registered.put( b.typeId(), plugin );
        out.put( b.typeId(), b );
      } catch ( KettlePluginException e ) {
        LOG.logError( "The connector " + d.id() + " couldn't be registered with Kettle: " + e.getMessage() );
      }
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
    LOG.logBasic( out.isEmpty() ? "No connector types" : "Connector types: " + String.join( ", ", out.keySet() ) );
    return out;
  }

  /** Removes the types this class registered and closes the connectors' class loaders. */
  public static synchronized void unregister() {
    PluginRegistry kettle = PluginRegistry.getInstance();
    for ( PluginInterface p : registered.values() ) {
      kettle.removePlugin( DatabasePluginType.class, p );
    }
    registered.clear();
    if ( registry != null ) {
      registry.close();
      registry = null;
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
  }

  /** The connectors loaded, for the steps of native connectors and for tests. */
  public static synchronized ConnectorRegistry registry() {
    return registry;
  }
}
