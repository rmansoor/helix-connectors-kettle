package com.crosswalkdata.helix.connectors.kettle;

import java.util.List;
import java.util.Map;
import org.pentaho.di.core.database.DatabaseInterface;
import org.pentaho.di.core.plugins.ClassLoadingPluginInterface;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.Plugin;

/**
 * The Kettle database plugin of one connector (CWBA-624). It makes its own instances ({@link ClassLoadingPluginInterface})
 * and names no loadable class, so Kettle never confuses it with Kettle's own type of the same SQL family. Its class
 * loader, registered with Kettle's registry, is the connector's: Kettle loads the driver from there.
 */
public final class ConnectorDatabasePlugin extends Plugin implements ClassLoadingPluginInterface {

  /** The category Kettle shows the connector types under. */
  public static final String CATEGORY = "Helix connectors";

  private final ConnectorBinding binding;
  private final ClassLoader connectorLoader;

  public ConnectorDatabasePlugin( ConnectorBinding binding, ClassLoader connectorLoader ) {
    super( new String[] { binding.typeId() }, DatabasePluginType.class, DatabaseInterface.class, CATEGORY,
      binding.name(), binding.descriptor().description(), null, false, false,
      Map.of( DatabaseInterface.class, virtualClassName( binding ) ), List.of(), null, null );
    this.binding = binding;
    this.connectorLoader = connectorLoader;
  }

  /** A class name no class has: Kettle must not find this plugin by the class of another type's instance. */
  static String virtualClassName( ConnectorBinding binding ) {
    return ConnectorTypes.class.getName() + "$" + binding.typeId();
  }

  public ConnectorBinding binding() {
    return binding;
  }

  @Override
  @SuppressWarnings( "unchecked" )
  public <T> T loadClass( Class<T> pluginClass ) {
    if ( pluginClass != DatabaseInterface.class ) {
      return null;
    }
    ConnectorType t = KettleTypes.newType( binding.kettleType() );
    t.bind( binding );
    ( (DatabaseInterface) t ).setPluginId( binding.typeId() );
    ( (DatabaseInterface) t ).setPluginName( binding.name() );
    return (T) t;
  }

  @Override
  public ClassLoader getClassLoader() {
    return connectorLoader;
  }
}
