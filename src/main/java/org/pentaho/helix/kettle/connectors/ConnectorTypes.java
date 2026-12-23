package org.pentaho.helix.kettle.connectors;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.database.DelegatingDriver;
import org.pentaho.di.core.exception.KettlePluginException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;
import org.pentaho.helix.plugins.connector.runtime.ConnectorHost;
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
 *
 * <p>Inside a host that loaded connectors itself (the Helix server, through {@link ConnectorHost}), the host's
 * connectors are used and none is loaded here; the types follow the host's changes. With the host's
 * {@link ConnectionResolver}, a connection's details come from the host when it opens (CWBA-624b,
 * {@link ReferenceDriver}).
 */
public final class ConnectorTypes {

  private static final LogChannelInterface LOG = new LogChannel( "Helix connectors" );
  /**
   * The start-up summary also goes to SLF4J under this name, so a host whose log hides Kettle's own messages (the Helix
   * server logs org.pentaho at ERROR) can show it.
   */
  public static final String LOGGER = "org.pentaho.helix.connectors.kettle";
  private static final org.slf4j.Logger SLF4J = org.slf4j.LoggerFactory.getLogger( LOGGER );

  private static ConnectorRegistry registry;
  /** Whether {@link #registry} was loaded here, and so is closed here. */
  private static boolean ownRegistry;
  private static final Map<String, ConnectorDatabasePlugin> registered = new TreeMap<>();
  /** The registered types whose connector waits for its customer-installed driver (CWBA-772). */
  private static final java.util.Set<String> waitingTypes = new java.util.TreeSet<>();
  private static List<Path> lastBases = List.of();
  private static Path lastDrivers;
  private static DelegatingDriver referenceDriver;
  private static final Runnable HOST_CHANGED = ConnectorTypes::hostChanged;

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
    lastBases = List.copyOf( pluginBases );
    lastDrivers = drivers;
    ConnectorHost.addListener( HOST_CHANGED );
    registerReferenceDriver();
    Optional<ConnectorRegistry> host = ConnectorHost.registry();
    if ( host.isPresent() ) {
      registry = host.get();
      ownRegistry = false;
      LOG.logBasic( "Using the connectors of the host" );
    } else {
      registry = load( pluginBases, drivers );
      ownRegistry = true;
    }
    return registerTypes();
  }

  private static ConnectorRegistry load( List<Path> pluginBases, Path drivers ) throws IOException {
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
    ConnectorRegistry loaded = ConnectorRegistry.loadPlugins( plugins, drivers, options );
    for ( ConnectorRegistry.Problem p : loaded.problems() ) {
      LOG.logError( "The connector " + p.connectorId() + " in " + p.where() + " can't be used: " + p.message() );
    }
    for ( ConnectorRegistry.Waiting w : loaded.waiting() ) {
      LOG.logBasic( "The connector " + w.descriptor().id() + " waits for its driver files in " + w.drivers() );
    }
    return loaded;
  }

  private static Map<String, ConnectorBinding> registerTypes() {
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
    // CWBA-772: a connector waiting for its customer-installed driver still has its type, so a transformation that
    // uses it loads; on a worker the driver comes from the server when a run opens the connection
    for ( ConnectorRegistry.Waiting w : registry.waiting() ) {
      ConnectorDescriptor d = w.descriptor();
      if ( d.kind() != ConnectorDescriptor.Kind.JDBC ) {
        continue;
      }
      ConnectorBinding b = ConnectorBinding.of( d );
      if ( kettle.getPlugin( DatabasePluginType.class, b.typeId() ) != null ) {
        continue;
      }
      ConnectorDatabasePlugin plugin = new ConnectorDatabasePlugin( b, ConnectorTypes.class.getClassLoader() );
      try {
        kettle.registerPlugin( DatabasePluginType.class, plugin );
        registered.put( b.typeId(), plugin );
        waitingTypes.add( b.typeId() );
      } catch ( KettlePluginException e ) {
        LOG.logError( "The connector " + d.id() + " couldn't be registered with Kettle: " + e.getMessage() );
      }
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
    LOG.logBasic( out.isEmpty() ? "No connector types" : "Connector types: " + String.join( ", ", out.keySet() ) );
    if ( !waitingTypes.isEmpty() ) {
      LOG.logBasic( "Connector types waiting for their driver: " + String.join( ", ", waitingTypes ) );
    }
    SLF4J.info( "Helix connectors for Kettle: {} connector type(s) from {}{}", out.size(),
      ownRegistry ? "Kettle's plugin folders" : "the host's connectors",
      out.isEmpty() ? "" : ": " + String.join( ", ", out.keySet() ) );
    return out;
  }

  /** Removes the types this class registered and closes the connectors' class loaders it loaded. */
  public static synchronized void unregister() {
    ConnectorHost.removeListener( HOST_CHANGED );
    removeTypes();
    if ( registry != null && ownRegistry ) {
      registry.close();
    }
    registry = null;
    if ( referenceDriver != null ) {
      try {
        DriverManager.deregisterDriver( referenceDriver );
      } catch ( SQLException e ) {
        LOG.logError( "The connection reference driver couldn't be removed: " + e.getMessage() );
      }
      referenceDriver = null;
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
  }

  private static void removeTypes() {
    PluginRegistry kettle = PluginRegistry.getInstance();
    for ( PluginInterface p : registered.values() ) {
      kettle.removePlugin( DatabasePluginType.class, p );
    }
    registered.clear();
    waitingTypes.clear();
  }

  /** The host set new connectors or added some: the types follow. */
  private static synchronized void hostChanged() {
    try {
      Optional<ConnectorRegistry> host = ConnectorHost.registry();
      if ( host.isPresent() && host.get() == registry ) {
        removeTypes();
        registerTypes(); // connectors added to the same registry
      } else {
        register( lastBases, lastDrivers );
      }
    } catch ( IOException | RuntimeException e ) {
      LOG.logError( "The connector types couldn't follow the host's connectors: " + e.getMessage(), e );
    }
  }

  /**
   * Kettle opens connections through {@link DriverManager}, which only lets a caller use drivers its own class loader
   * can see: so the reference driver is registered wrapped in Kettle's {@link DelegatingDriver}, the same way Kettle
   * registers the drivers of database plugins.
   */
  private static void registerReferenceDriver() {
    if ( referenceDriver != null ) {
      return;
    }
    try {
      DelegatingDriver d = new DelegatingDriver( new ReferenceDriver() );
      DriverManager.registerDriver( d );
      referenceDriver = d;
    } catch ( SQLException e ) {
      LOG.logError( "The connection reference driver couldn't be registered: " + e.getMessage() );
    }
  }

  /** The descriptor of a connector that waits for its customer-installed driver here, by its id. */
  public static synchronized Optional<ConnectorDescriptor> waiting( String connectorId ) {
    if ( registry == null || !ownRegistry ) {
      return Optional.empty(); // inside the server, the server's own drivers folder is the only source
    }
    return registry.waiting().stream().map( ConnectorRegistry.Waiting::descriptor )
      .filter( d -> d.id().equals( connectorId ) ).findFirst();
  }

  /** Whether a registered type's connector waits for its customer-installed driver here. */
  public static synchronized boolean waitingType( String typeId ) {
    return waitingTypes.contains( typeId );
  }

  /** The folder customer-installed drivers are kept in here, one folder per connector id; empty if none is set. */
  public static synchronized Optional<Path> drivers() {
    return Optional.ofNullable( lastDrivers );
  }

  /**
   * Loads a waiting connector whose driver files have just been put in the drivers folder, and gives its type the
   * connector's class loader. Nothing else changes; connections already open stay open.
   */
  public static synchronized Optional<ConnectorRegistry.Connector> loadWaiting( String connectorId )
    throws IOException {
    if ( registry == null || !ownRegistry ) {
      return Optional.empty();
    }
    Optional<ConnectorRegistry.Connector> loaded = registry.loadWaiting( connectorId );
    if ( loaded.isEmpty() ) {
      return loaded;
    }
    ConnectorBinding b = ConnectorBinding.of( loaded.get().descriptor() );
    PluginRegistry kettle = PluginRegistry.getInstance();
    ConnectorDatabasePlugin before = registered.remove( b.typeId() );
    if ( before != null ) {
      kettle.removePlugin( DatabasePluginType.class, before );
    }
    waitingTypes.remove( b.typeId() );
    ConnectorDatabasePlugin plugin = new ConnectorDatabasePlugin( b, loaded.get().classLoader() );
    try {
      if ( loaded.get().classLoader() instanceof URLClassLoader u ) {
        kettle.addClassLoader( u, plugin );
      }
      kettle.registerPlugin( DatabasePluginType.class, plugin );
      registered.put( b.typeId(), plugin );
    } catch ( KettlePluginException e ) {
      throw new IOException( "the connector " + connectorId + " couldn't be registered with Kettle: "
        + e.getMessage(), e );
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
    LOG.logBasic( "The connector " + connectorId + " has its driver now; connector type " + b.typeId() + " loaded" );
    return loaded;
  }

  /** The binding of a registered connector type. */
  public static synchronized Optional<ConnectorBinding> binding( String typeId ) {
    return Optional.ofNullable( registered.get( typeId ) ).map( ConnectorDatabasePlugin::binding );
  }

  /** A loaded connector, by its id. */
  public static synchronized Optional<ConnectorRegistry.Connector> connector( String connectorId ) {
    return registry == null ? Optional.empty() : registry.connector( connectorId );
  }

  /**
   * Who supplies connections' details by name: the host's resolver, if the host set one (inside the server), else the
   * server of the repository the PDI designer is connected to (CWBA-624c).
   */
  public static Optional<ConnectionResolver> resolver() {
    return ConnectorHost.resolver().or( DesignerConnections::resolver );
  }

  /**
   * Who supplies the details of a connection opened for a run (CWBA-624d): inside the server, the server; on a worker,
   * the server through the run's grant; in the designer, the repository's server.
   */
  public static Optional<ConnectionResolver> resolver( String runId ) {
    Optional<ConnectionResolver> host = ConnectorHost.resolver();
    if ( host.isPresent() || runId == null || runId.isEmpty() ) {
      return host.or( DesignerConnections::resolver );
    }
    return WorkerGrants.client( runId ).<ConnectionResolver>map( GrantConnections::new )
      .or( DesignerConnections::resolver );
  }

  /** The connectors loaded, for the steps of native connectors and for tests. */
  public static synchronized ConnectorRegistry registry() {
    return registry;
  }
}
