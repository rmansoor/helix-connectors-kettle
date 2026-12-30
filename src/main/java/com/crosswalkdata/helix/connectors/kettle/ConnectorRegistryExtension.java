package com.crosswalkdata.helix.connectors.kettle;

import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.plugins.PluginRegistryExtension;
import org.pentaho.di.core.plugins.PluginTypeInterface;
import org.pentaho.di.core.plugins.RegistryPlugin;

/**
 * Tells Kettle which plugin a connector type belongs to (CWBA-624). Kettle finds a database type's plugin by the
 * class name of its instance; the types of several connectors share classes, so their plugins list no real class
 * name and Kettle asks this extension, which answers with the instance's own type id.
 */
@RegistryPlugin( id = "HelixConnectorTypes", name = "Helix connector types" )
public class ConnectorRegistryExtension implements PluginRegistryExtension {

  @Override
  public void init( PluginRegistry registry ) {
    // nothing to set up: the types are registered by HelixConnectorsLifecycle
  }

  @Override
  public void searchForType( PluginTypeInterface pluginType ) {
    // the connector types aren't found by searching
  }

  @Override
  public String getPluginId( Class<? extends PluginTypeInterface> pluginType, Object pluginClass ) {
    if ( pluginType != DatabasePluginType.class || pluginClass == null ) {
      return null;
    }
    if ( pluginClass instanceof ConnectorType t ) {
      return t.connectorTypeId();
    }
    // the same type from another class loader of this plugin: ask it by name
    for ( Class<?> i : pluginClass.getClass().getInterfaces() ) {
      if ( i.getName().equals( ConnectorType.class.getName() ) ) {
        try {
          Object id = i.getMethod( "connectorTypeId" ).invoke( pluginClass );
          return id instanceof String s ? s : null;
        } catch ( ReflectiveOperationException e ) {
          return null;
        }
      }
    }
    return null;
  }
}
