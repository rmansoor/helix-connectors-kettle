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
  /** CWBA-998: Kettle's own plugins of the built-in types this class replaced, to put back. */
  private static final Map<String, PluginInterface> replacedBuiltIns = new TreeMap<>();

  /**
   * CWBA-998: the built-in Kettle types a connector replaces inside the server, by type id. The same table as the
   * platform's connections upgrade (pentaho-platform {@code ConnectionUpgrade.CONNECTOR_OF_TYPE}, CWBA-999): explicit,
   * as several connectors share a Kettle type (POSTGRESQL is postgresql's, not alloydb's or cockroachdb's).
   */
  public static final Map<String, String> REPLACED_TYPES = Map.ofEntries(
    Map.entry( "POSTGRESQL", "postgresql" ),
    Map.entry( "GREENPLUM", "greenplum" ),
    Map.entry( "REDSHIFT", "redshift" ),
    Map.entry( "MSSQLNATIVE", "sqlserver" ),
    Map.entry( "MSSQL", "sqlserver" ),
    Map.entry( "AZURESQLDB", "azuresql" ),
    Map.entry( "MYSQL", "mysql" ),
    Map.entry( "MARIADB", "mariadb" ),
    Map.entry( "SNOWFLAKEHV", "snowflake" ),
    Map.entry( "GOOGLEBIGQUERY", "bigquery-jdbc" ),
    Map.entry( "DATABRICKS", "databricks" ),
    Map.entry( "SQLITE", "sqlite" ),
    Map.entry( "EXASOL4", "exasol" ),
    Map.entry( "VERTICA", "vertica" ),
    Map.entry( "VERTICA5", "vertica" ) );
  private static List<Path> lastBases = List.of();
  private static Path lastDrivers;
  private static DelegatingDriver referenceDriver;
  private static final Runnable HOST_CHANGED = ConnectorTypes::hostChanged;
  /** CWBA-799: the server folders whose plugins' connectors load here, and what their listing showed last. */
  private static List<Path> lastServerFolders = List.of();
  private static int lastRescanSeconds;
  private static Map<String, ServerConnectors.Seen> lastSeen = Map.of();
  /** This process's checked copies of the server's connectors, while loaded from server folders. */
  private static Path copies;
  /** The registered types that came from a server plugin, with that plugin's folder name. */
  private static final Map<String, String> serverTypes = new TreeMap<>();
  /** Types taken back because the server turned their plugin off or removed it, with why. */
  private static final Map<String, String> refused = new TreeMap<>();
  private static java.util.concurrent.ScheduledExecutorService rescans;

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
    return register( pluginBases, List.of(), drivers, 0 );
  }

  /**
   * Like {@link #register(List, Path)}, and also loads the connectors of the plugins in the server folders
   * {@code serverFolders} (CWBA-799, {@link ServerConnectors}): only connectors that pass their checks, from checked
   * copies. Every {@code rescanSeconds} (0: never) the server folders' listings are looked at again: a plugin installed
   * since is added, and the types of one turned off or removed are taken back for new runs.
   */
  public static synchronized Map<String, ConnectorBinding> register( List<Path> pluginBases, List<Path> serverFolders,
                                                                     Path drivers, int rescanSeconds )
    throws IOException {
    unregister();
    lastBases = List.copyOf( pluginBases );
    lastServerFolders = List.copyOf( serverFolders );
    lastRescanSeconds = rescanSeconds;
    lastDrivers = drivers;
    ConnectorHost.addListener( HOST_CHANGED );
    registerReferenceDriver();
    Optional<ConnectorRegistry> host = ConnectorHost.registry();
    if ( host.isPresent() ) {
      registry = host.get();
      ownRegistry = false;
      LOG.logBasic( "Using the connectors of the host" );
      return registerTypes();
    }
    List<Path> bases = new ArrayList<>( pluginBases );
    if ( !serverFolders.isEmpty() ) {
      copies = ServerConnectors.copiesFolder( Path.of( org.pentaho.di.core.Const.getKettleDirectory(),
        "helix-connectors", "server-copies" ) );
      lastSeen = ServerConnectors.scan( serverFolders );
      lastSeen.forEach( ( plugin, seen ) -> {
        try {
          ServerConnectors.copy( plugin, seen, copies );
        } catch ( IOException e ) {
          LOG.logError( "The connectors of server plugin " + plugin + " couldn't be copied: " + e.getMessage() );
        }
      } );
      bases.add( copies );
    }
    registry = load( bases, drivers );
    ownRegistry = true;
    Map<String, ConnectorBinding> out = registerTypes();
    noteServerTypes( registry.connectors().stream().map( c -> new Object[] { c.folder(), c.pluginId(),
      c.descriptor() } ).toList() );
    noteServerTypes( registry.waiting().stream().map( w -> new Object[] { w.folder(), w.pluginId(),
      w.descriptor() } ).toList() );
    if ( !serverFolders.isEmpty() && rescanSeconds > 0 ) {
      rescans = java.util.concurrent.Executors.newSingleThreadScheduledExecutor( r -> {
        Thread t = new Thread( r, "helix-connectors-rescan" );
        t.setDaemon( true );
        return t;
      } );
      rescans.scheduleWithFixedDelay( ConnectorTypes::rescan, rescanSeconds, rescanSeconds,
        java.util.concurrent.TimeUnit.SECONDS );
    }
    return out;
  }

  /** Remembers which registered types came from the server's plugins (their folder is under the copies). */
  private static void noteServerTypes( List<Object[]> found ) {
    if ( copies == null ) {
      return;
    }
    for ( Object[] f : found ) {
      ConnectorDescriptor d = (ConnectorDescriptor) f[ 2 ];
      if ( d.kind() != ConnectorDescriptor.Kind.JDBC ) {
        continue; // CWBA-995: a native connector has no database type to note (its steps are its own, CWBA-624e)
      }
      String typeId = ConnectorBinding.of( d ).typeId();
      if ( ( (Path) f[ 0 ] ).startsWith( copies ) && registered.containsKey( typeId ) ) {
        serverTypes.put( typeId, (String) f[ 1 ] );
      }
    }
  }

  /**
   * Looks at the server folders again (directory listings and marker files only). A plugin installed since is copied,
   * checked and added; the types of a plugin turned off or removed since are taken back, so new runs can't use them,
   * while runs already going keep the connections they opened. A plugin turned on again, or changed in place, applies
   * at the next start.
   */
  static synchronized void rescan() {
    if ( registry == null || !ownRegistry || copies == null ) {
      return;
    }
    try {
      Map<String, ServerConnectors.Seen> now = ServerConnectors.scan( lastServerFolders );
      if ( now.equals( lastSeen ) ) {
        return;
      }
      PluginRegistry kettle = PluginRegistry.getInstance();
      for ( Map.Entry<String, ServerConnectors.Seen> was : lastSeen.entrySet() ) {
        String plugin = was.getKey();
        ServerConnectors.Seen is = now.get( plugin );
        String why = is == null ? "its plugin " + plugin + " was removed from the server"
          : is.skipped() && !was.getValue().skipped() ? "its plugin " + plugin + " was turned off on the server" : null;
        if ( why != null ) {
          takeBack( kettle, plugin, why );
        } else if ( is != null && !is.equals( was.getValue() ) ) {
          LOG.logBasic( "The server plugin " + plugin + " changed; its connectors change at this worker's next start" );
        }
      }
      for ( Map.Entry<String, ServerConnectors.Seen> e : now.entrySet() ) {
        if ( lastSeen.containsKey( e.getKey() ) ) {
          continue;
        }
        Path folder = ServerConnectors.copy( e.getKey(), e.getValue(), copies );
        if ( folder == null ) {
          continue;
        }
        ConnectorRegistry.Added added = registry.add( List.of( folder ) );
        added.problems().forEach( p -> LOG.logError( "The connector " + p.connectorId() + " in " + p.where()
          + " can't be used: " + p.message() ) );
        for ( ConnectorRegistry.Connector c : added.loaded() ) {
          registerConnector( kettle, c.descriptor(), c.classLoader(), null );
          noteServerTypes( List.<Object[]>of( new Object[] { c.folder(), c.pluginId(), c.descriptor() } ) );
          LOG.logBasic( "The connector " + c.id() + " of server plugin " + e.getKey() + " was installed; it loaded" );
        }
        for ( ConnectorRegistry.Waiting w : added.waiting() ) {
          if ( registerConnector( kettle, w.descriptor(), ConnectorTypes.class.getClassLoader(), null ) ) {
            waitingTypes.add( ConnectorBinding.of( w.descriptor() ).typeId() );
          }
          noteServerTypes( List.<Object[]>of( new Object[] { w.folder(), w.pluginId(), w.descriptor() } ) );
        }
      }
      lastSeen = now;
      DatabaseMeta.clearDatabaseInterfacesMap();
    } catch ( IOException | RuntimeException e ) {
      LOG.logError( "The server's connectors couldn't be looked at again: " + e.getMessage(), e );
    }
  }

  private static void takeBack( PluginRegistry kettle, String plugin, String why ) {
    for ( Map.Entry<String, String> t : List.copyOf( serverTypes.entrySet() ) ) {
      if ( !t.getValue().equals( plugin ) ) {
        continue;
      }
      ConnectorDatabasePlugin p = registered.remove( t.getKey() );
      if ( p != null ) {
        kettle.removePlugin( DatabasePluginType.class, p );
      }
      waitingTypes.remove( t.getKey() );
      serverTypes.remove( t.getKey() );
      refused.put( t.getKey(), why );
      LOG.logBasic( "Connector type " + t.getKey() + " is taken back for new runs: " + why
        + "; runs already going keep their connections" );
    }
  }

  /**
   * Adds the connectors of a plugin fetched from the server that sent a run (CWBA-802), each under its own class loader,
   * and registers their types with Kettle.
   *
   * @return whether connector type {@code typeId} is registered now
   */
  public static synchronized boolean addFetched( Path pluginFolder, String typeId, String server ) throws IOException {
    if ( registered.containsKey( typeId ) ) {
      return true;
    }
    if ( registry == null || !ownRegistry ) {
      return false;
    }
    PluginRegistry kettle = PluginRegistry.getInstance();
    ConnectorRegistry.Added added = registry.add( List.of( pluginFolder ) );
    added.problems().forEach( p -> LOG.logError( "The connector " + p.connectorId() + " fetched from " + server
      + " can't be used: " + p.message() ) );
    for ( ConnectorRegistry.Connector c : added.loaded() ) {
      if ( registerConnector( kettle, c.descriptor(), c.classLoader(), null ) ) {
        LOG.logBasic( "The connector " + c.id() + " of plugin " + c.pluginId() + " was fetched from " + server
          + " for a run; it loaded" );
      }
    }
    DatabaseMeta.clearDatabaseInterfacesMap();
    return registered.containsKey( typeId );
  }

  /** Why a connector type that came from the server can no longer be used here, if it was taken back. */
  public static synchronized Optional<String> refused( String typeId ) {
    return Optional.ofNullable( refused.get( typeId ) );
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
      registerConnector( kettle, c.descriptor(), c.classLoader(), out );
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
    replaceBuiltIns( kettle );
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

  /**
   * Registers the type of one loaded JDBC connector with Kettle.
   *
   * @param out where the binding goes when registered, or null
   * @return whether it was registered
   */
  private static boolean registerConnector( PluginRegistry kettle, ConnectorDescriptor d, ClassLoader loader,
                                            Map<String, ConnectorBinding> out ) {
    if ( d.kind() != ConnectorDescriptor.Kind.JDBC ) {
      return false; // native connectors get steps of their own (CWBA-624e)
    }
    ConnectorBinding b = ConnectorBinding.of( d );
    if ( kettle.getPlugin( DatabasePluginType.class, b.typeId() ) != null ) {
      LOG.logError( "The connector type " + b.typeId() + " is already registered; the connector " + d.id()
        + " is left out" );
      return false;
    }
    if ( !KettleTypes.known( b.kettleType() ) ) {
      LOG.logBasic( "The connector " + d.id() + " names Kettle type " + b.kettleType()
        + ", which has no SQL of its own here; it uses Kettle's generic SQL" );
    }
    ConnectorDatabasePlugin plugin = new ConnectorDatabasePlugin( b, loader );
    try {
      if ( loader instanceof URLClassLoader u ) {
        kettle.addClassLoader( u, plugin );
      }
      kettle.registerPlugin( DatabasePluginType.class, plugin );
      registered.put( b.typeId(), plugin );
      if ( out != null ) {
        out.put( b.typeId(), b );
      }
      return true;
    } catch ( KettlePluginException e ) {
      LOG.logError( "The connector " + d.id() + " couldn't be registered with Kettle: " + e.getMessage() );
      return false;
    }
  }

  /** Removes the types this class registered and closes the connectors' class loaders it loaded. */
  public static synchronized void unregister() {
    ConnectorHost.removeListener( HOST_CHANGED );
    if ( rescans != null ) {
      rescans.shutdownNow();
      rescans = null;
    }
    removeTypes();
    if ( registry != null && ownRegistry ) {
      registry.close();
    }
    registry = null;
    serverTypes.clear();
    refused.clear();
    lastSeen = Map.of();
    if ( copies != null ) {
      try {
        ServerConnectors.deleteTree( copies );
      } catch ( IOException e ) {
        LOG.logBasic( "The connector copies in " + copies + " couldn't all be deleted: " + e.getMessage() );
      }
      copies = null;
    }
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
    // CWBA-998: Kettle's own built-in types come back
    for ( PluginInterface own : replacedBuiltIns.values() ) {
      try {
        kettle.registerPlugin( DatabasePluginType.class, own );
      } catch ( KettlePluginException e ) {
        LOG.logError( "Kettle's own type " + own.getIds()[ 0 ] + " couldn't be put back: " + e.getMessage() );
      }
    }
    replacedBuiltIns.clear();
  }

  /**
   * CWBA-998: inside the server (the host's connectors), a connection of a built-in type a connector replaces
   * ({@link #REPLACED_TYPES}) uses that connector: its driver, from the connector's class loader, and Kettle's own SQL
   * for the type, under the type's own id, so a transformation and its XML don't change. When that connector isn't
   * installed, such a connection fails with a message that names the connector to install, instead of finding a driver
   * the server keeps for its own databases (PostgreSQL in tomcat/lib). The PDI designer and Carte keep Kettle's types
   * and their own lib/ (CWDI-348). Other built-in types are left as they are.
   */
  private static void replaceBuiltIns( PluginRegistry kettle ) {
    if ( ownRegistry || registry == null ) {
      return;
    }
    List<String> used = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    for ( Map.Entry<String, String> e : REPLACED_TYPES.entrySet() ) {
      String type = e.getKey();
      PluginInterface own = kettle.getPlugin( DatabasePluginType.class, type );
      if ( own == null || own instanceof ConnectorDatabasePlugin ) {
        continue;
      }
      Optional<ConnectorRegistry.Connector> c = registry.connector( e.getValue() )
        .filter( k -> k.descriptor().kind() == ConnectorDescriptor.Kind.JDBC );
      ConnectorDatabasePlugin plugin;
      if ( c.isPresent() ) {
        plugin = new ConnectorDatabasePlugin( new ConnectorBinding( type, c.get().descriptor() ),
          c.get().classLoader() );
      } else {
        plugin = new ConnectorDatabasePlugin( new ConnectorBinding( type, missingConnector( e.getValue(), type ) ),
          ConnectorTypes.class.getClassLoader() );
      }
      try {
        kettle.removePlugin( DatabasePluginType.class, own );
        if ( plugin.getClassLoader() instanceof URLClassLoader u ) {
          kettle.addClassLoader( u, plugin );
        }
        kettle.registerPlugin( DatabasePluginType.class, plugin );
        replacedBuiltIns.put( type, own );
        registered.put( type, plugin );
        if ( c.isPresent() ) {
          used.add( type + " -> " + e.getValue() );
        } else {
          waitingTypes.add( type );
          missing.add( type + " (" + e.getValue() + ")" );
        }
      } catch ( KettlePluginException ex ) {
        LOG.logError( "Kettle's type " + type + " couldn't be given the connector " + e.getValue() + ": "
          + ex.getMessage() );
        try {
          kettle.registerPlugin( DatabasePluginType.class, own );
        } catch ( KettlePluginException again ) {
          LOG.logError( "Kettle's own type " + type + " couldn't be put back: " + again.getMessage() );
        }
      }
    }
    if ( !used.isEmpty() ) {
      LOG.logBasic( "Built-in types served by connectors: " + String.join( ", ", used ) );
    }
    if ( !missing.isEmpty() ) {
      LOG.logBasic( "Built-in types whose connector isn't installed: " + String.join( ", ", missing ) );
    }
  }

  /** Whether {@code typeId} is a built-in type this class gave a connector that isn't installed. */
  public static synchronized Optional<String> missingConnectorOf( String typeId ) {
    return replacedBuiltIns.containsKey( typeId ) && waitingTypes.contains( typeId )
      ? Optional.ofNullable( REPLACED_TYPES.get( typeId ) ) : Optional.empty();
  }

  /** A stand-in descriptor for a connector that isn't installed: Kettle keeps the type's SQL; connecting is refused. */
  private static ConnectorDescriptor missingConnector( String connectorId, String kettleType ) {
    String json = """
      {"descriptorVersion":1,"id":"%s","name":"%s (connector not installed)","category":"database","kind":"jdbc",
       "jdbc":{"driverClass":"org.pentaho.helix.kettle.connectors.NotInstalled","urlTemplate":"jdbc:helix-not-installed:{database}",
               "urlPrefixes":["jdbc:helix-not-installed:"],"kettleType":"%s"},
       "properties":[{"name":"database","label":"Database","type":"string"}],
       "capabilities":["read"]}
      """.formatted( connectorId, connectorId, kettleType );
    try {
      return org.pentaho.helix.plugins.connector.ConnectorReader.read(
        new com.fasterxml.jackson.databind.ObjectMapper().readTree( json ), "connector-not-installed" );
    } catch ( Exception e ) {
      throw new IllegalStateException( "the stand-in for connector " + connectorId + " couldn't be made", e );
    }
  }

  /** The host set new connectors or added some: the types follow. */
  private static synchronized void hostChanged() {
    try {
      Optional<ConnectorRegistry> host = ConnectorHost.registry();
      if ( host.isPresent() && host.get() == registry ) {
        removeTypes();
        registerTypes(); // connectors added to the same registry
      } else {
        register( lastBases, lastServerFolders, lastDrivers, lastRescanSeconds );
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
    if ( loaded.isEmpty() || loaded.get().descriptor().kind() != ConnectorDescriptor.Kind.JDBC ) {
      return loaded; // a native connector has no database type to swap (CWBA-995)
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
