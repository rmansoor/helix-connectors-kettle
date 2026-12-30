package com.crosswalkdata.helix.connectors.kettle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.plugins.DatabasePluginType;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.helix.plugins.pkg.InstalledFiles;
import org.pentaho.helix.plugins.pkg.PluginPackage;

/**
 * CWBA-799: a worker loads its server's installed connectors from the server's folder: only connector.json and lib/,
 * only plugins the server hasn't turned off or is removing, and only files that match what the package installed.
 */
class ServerConnectorsTest {

  @TempDir
  Path work;

  Path system;
  Path kettlePlugins;
  static Path h2;

  @BeforeAll
  static void kettle() throws Exception {
    KettleEnvironment.init( false );
    h2 = TestConnectors.driverJar( "h2-" );
  }

  @BeforeEach
  void folders() throws Exception {
    System.setProperty( "KETTLE_HOME", work.resolve( "kettle-home" ).toString() );
    system = Files.createDirectories( work.resolve( "pentaho-solutions/system" ) );
    kettlePlugins = Files.createDirectories( work.resolve( "worker-plugins" ) );
  }

  @AfterEach
  void done() {
    ConnectorTypes.unregister();
    System.clearProperty( "KETTLE_HOME" );
    System.clearProperty( ServerConnectors.PLUGINS );
  }

  /** A server plugin {@code connector-<id>} as the plugin manager installs it, with its files' checksums. */
  private Path serverPlugin( String id ) throws Exception {
    TestConnectors.jdbc( system, id, "H2", "org.h2.Driver", "jdbc:h2:{database}", "jdbc:h2:", h2 );
    return installed( system.resolve( "connector-" + id ) );
  }

  /** A native server plugin {@code connector-<id>}, as BigQuery's (CWBA-995). */
  private Path nativeServerPlugin( String id ) throws Exception {
    TestConnectors.nativeKit( system, id );
    return installed( system.resolve( "connector-" + id ) );
  }

  private static Path installed( Path folder ) throws Exception {
    Files.writeString( folder.resolve( "plugin.xml" ), "<plugin/>" );
    Map<String, String> sums = new TreeMap<>();
    try ( Stream<Path> w = Files.walk( folder ) ) {
      for ( Path p : (Iterable<Path>) w.filter( Files::isRegularFile )::iterator ) {
        sums.put( "server/" + folder.relativize( p ).toString().replace( '\\', '/' ),
          PluginPackage.sha256( Files.readAllBytes( p ) ) );
      }
    }
    InstalledFiles.write( folder, sums, "server" );
    return folder;
  }

  private static boolean registered( String typeId ) {
    return PluginRegistry.getInstance().getPlugin( DatabasePluginType.class, typeId ) != null;
  }

  private Map<String, ConnectorBinding> register() throws Exception {
    return ConnectorTypes.register( List.of( kettlePlugins ), List.of( system ), null, 0 );
  }

  private Path copies() throws Exception {
    Path root = work.resolve( "kettle-home/.kettle/helix-connectors/server-copies" );
    try ( Stream<Path> s = Files.list( root ) ) {
      return s.findFirst().orElseThrow();
    }
  }

  private static List<String> files( Path root ) throws Exception {
    try ( Stream<Path> w = Files.walk( root ) ) {
      return w.filter( Files::isRegularFile ).map( p -> root.relativize( p ).toString().replace( '\\', '/' ) )
        .sorted().toList();
    }
  }

  @Test
  void theServersConnectorsLoadFromCheckedCopiesWithNothingElse() throws Exception {
    Path plugin = serverPlugin( "srvpg" );
    // what the server keeps next to its plugins never reaches the worker
    Files.writeString( system.resolve( "secrets.key" ), "server only" );
    Files.createDirectories( system.resolve( "studio-secrets" ) );
    Files.writeString( system.resolve( "studio-secrets/store.json" ), "server only" );
    Files.writeString( plugin.resolve( "settings.xml" ), "server only" );
    Files.writeString( plugin.resolve( "connectors/srvpg/stray.txt" ), "next to the connector" );

    Map<String, ConnectorBinding> types = register();

    assertEquals( List.of( "CONNECTOR_SRVPG" ), List.copyOf( types.keySet() ) );
    assertEquals( List.of( "connector-srvpg/connectors/srvpg/connector.json",
      "connector-srvpg/connectors/srvpg/lib/" + h2.getFileName() ), files( copies() ) );
    // the connector's class loader is over the copy, not the server's folder
    assertTrue( ConnectorTypes.connector( "srvpg" ).orElseThrow().folder().startsWith( copies() ) );
  }

  /**
   * CWBA-995: a native connector among the server's (BigQuery) has no Kettle database type. Noting which types came
   * from the server's plugins took every connector for a JDBC one, so the start-up threw "isn't a JDBC connector":
   * the types after it weren't noted as the server's, and the look again wasn't scheduled.
   */
  @Test
  void aNativeServerConnectorDoesntStopTheStartOrTheLookAgain() throws Exception {
    nativeServerPlugin( "aaquery" );
    Path pg = serverPlugin( "zzpg" );

    Map<String, ConnectorBinding> types = register();

    assertEquals( List.of( "CONNECTOR_ZZPG" ), List.copyOf( types.keySet() ) );
    assertFalse( registered( "CONNECTOR_AAQUERY" ), "a native connector has no database type" );
    assertTrue( ConnectorTypes.registry().connectors().stream().anyMatch( c -> c.id().equals( "aaquery" ) ),
      "but it is loaded, for its own steps" );
    Files.writeString( pg.resolve( ".helix-disabled" ), "" );
    ConnectorTypes.rescan();
    assertFalse( registered( "CONNECTOR_ZZPG" ), "noted as the server's, so taken back when turned off" );
  }

  @Test
  void aPluginTheServerTurnedOffOrIsRemovingLoadsNothing() throws Exception {
    Files.writeString( serverPlugin( "offpg" ).resolve( ".helix-disabled" ), "" );
    Files.writeString( serverPlugin( "gonepg" ).resolve( ".plugin-manager-delete" ), "" );

    register();

    assertFalse( registered( "CONNECTOR_OFFPG" ) );
    assertFalse( registered( "CONNECTOR_GONEPG" ) );
  }

  @Test
  void aConnectorWhoseFilesDontMatchItsPackageIsLeftOut() throws Exception {
    Files.writeString( serverPlugin( "badpg" ).resolve( "connectors/badpg/lib/extra.jar" ), "not from the package" );
    Files.delete( serverPlugin( "nosums" ).resolve( InstalledFiles.FILE ) );
    serverPlugin( "okpg" );

    register();

    assertFalse( registered( "CONNECTOR_BADPG" ) );
    assertFalse( registered( "CONNECTOR_NOSUMS" ) );
    assertTrue( registered( "CONNECTOR_OKPG" ) );
  }

  @Test
  void aLookAgainAddsNewPluginsAndTakesBackTurnedOffOrRemovedOnes() throws Exception {
    Path kept = serverPlugin( "keptpg" );
    Path removed = serverPlugin( "rmpg" );
    register();
    assertTrue( registered( "CONNECTOR_KEPTPG" ) );
    assertTrue( registered( "CONNECTOR_RMPG" ) );

    serverPlugin( "newpg" );
    Files.writeString( kept.resolve( ".helix-disabled" ), "" );
    ServerConnectors.deleteTree( removed );
    ConnectorTypes.rescan();

    assertTrue( registered( "CONNECTOR_NEWPG" ), "installed since: added" );
    assertFalse( registered( "CONNECTOR_KEPTPG" ), "turned off since: taken back" );
    assertFalse( registered( "CONNECTOR_RMPG" ), "removed since: taken back" );
    assertTrue( ConnectorTypes.refused( "CONNECTOR_KEPTPG" ).orElseThrow().contains( "turned off" ) );
    assertTrue( ConnectorTypes.refused( "CONNECTOR_RMPG" ).orElseThrow().contains( "removed" ) );
    assertNull( ConnectorTypes.refused( "CONNECTOR_NEWPG" ).orElse( null ) );
  }

  @Test
  void theLookAgainReadsListingsOnly() throws Exception {
    serverPlugin( "listpg" );
    Map<String, ServerConnectors.Seen> first = ServerConnectors.scan( List.of( system ) );
    // a changed file is a change of content, not of the listing: nothing to do until the next start
    Files.writeString( system.resolve( "connector-listpg/connectors/listpg/connector.json" ), "{}" );
    assertEquals( first, ServerConnectors.scan( List.of( system ) ) );
    assertNotNull( first.get( "connector-listpg" ) );
    assertEquals( List.of( "listpg" ), first.get( "connector-listpg" ).connectors() );
  }

  @Test
  void settings() {
    assertEquals( List.of(), ServerConnectors.configured( null ) );
    assertEquals( 2, ServerConnectors.configured( "/a" + java.io.File.pathSeparator + "/b" ).size() );
    assertEquals( 30, ServerConnectors.rescanSeconds( null ) );
    assertEquals( 0, ServerConnectors.rescanSeconds( "0" ) );
    assertEquals( 0, ServerConnectors.rescanSeconds( "-5" ) );
    assertEquals( 30, ServerConnectors.rescanSeconds( "soon" ) );
  }

  /** CWDI-392: a worker under its own account is told which plugins to look at, and never lists the server folder. */
  @Test
  void onlyTheNamedPluginsLoad() throws Exception {
    serverPlugin( "onepg" );
    serverPlugin( "twopg" );
    System.setProperty( ServerConnectors.PLUGINS, "connector-onepg, connector-nopg" );

    register();

    assertTrue( registered( "CONNECTOR_ONEPG" ) );
    assertFalse( registered( "CONNECTOR_TWOPG" ) );
  }

  @Test
  void namedPluginsAreFoundInAFolderThatCantBeListed() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue( java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains( "posix" ) );
    serverPlugin( "onepg" );
    serverPlugin( "twopg" );
    Files.setPosixFilePermissions( system, java.nio.file.attribute.PosixFilePermissions.fromString( "-wx------" ) );
    try {
      assertEquals( List.of( "connector-onepg" ), List.copyOf( ServerConnectors.scan( List.of( system ), List.of( "connector-onepg" ) ).keySet() ) );
      assertTrue( ServerConnectors.scan( List.of( system ), null ).isEmpty(), "listing it is refused" );
    } finally {
      Files.setPosixFilePermissions( system, java.nio.file.attribute.PosixFilePermissions.fromString( "rwx------" ) );
    }
  }

  @Test
  void aListFileIsReadAgainAtEachLook() throws Exception {
    serverPlugin( "onepg" );
    serverPlugin( "twopg" );
    Path list = Files.writeString( work.resolve( "connector-plugins.txt" ), "# written by the launcher\nconnector-onepg\n" );
    assertEquals( List.of( "connector-onepg" ), List.copyOf( ServerConnectors.scan( List.of( system ), ServerConnectors.plugins( "@" + list ) ).keySet() ) );
    Files.writeString( list, "connector-onepg\nconnector-twopg\n" );
    assertEquals( List.of( "connector-onepg", "connector-twopg" ),
      List.copyOf( ServerConnectors.scan( List.of( system ), ServerConnectors.plugins( "@" + list ) ).keySet() ) );
  }

  @Test
  void pluginSettings() {
    assertNull( ServerConnectors.plugins( null ) );
    assertNull( ServerConnectors.plugins( " " ) );
    assertEquals( List.of( "a", "b" ), ServerConnectors.plugins( "a, b,a," ) );
    assertEquals( List.of( "ok" ), ServerConnectors.plugins( "../up,.hidden,ok,a/b,c\\d" ) );
    assertEquals( List.of(), ServerConnectors.plugins( "@" + work.resolve( "missing.txt" ) ), "an unreadable list names nothing" );
  }
}
