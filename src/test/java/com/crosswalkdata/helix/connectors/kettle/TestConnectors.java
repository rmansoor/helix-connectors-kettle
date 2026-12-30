package com.crosswalkdata.helix.connectors.kettle;

import java.nio.file.Files;
import java.nio.file.Path;

/** Connector plugin folders for the tests, laid out as a connector package's PDI part installs them. */
public final class TestConnectors {

  private TestConnectors() {
  }

  /** The connection's own URL inside the reference URL Kettle gets (CWBA-624b). */
  static String own( String url ) {
    return ReferenceUrls.parse( url ).orElseThrow( () -> new AssertionError( "not a reference: " + url ) ).own();
  }

  /** A driver jar the build copied outside the test class path. */
  static Path driverJar( String prefix ) throws Exception {
    Path dir = Path.of( System.getProperty( "test.drivers", "target/test-drivers" ) );
    try ( var s = Files.list( dir ) ) {
      return s.filter( p -> p.getFileName().toString().startsWith( prefix ) ).findFirst()
        .orElseThrow( () -> new IllegalStateException( "no " + prefix + " jar in " + dir ) );
    }
  }

  /**
   * {@code plugins/connector-<id>/connectors/<id>/connector.json} and its {@code lib/} with {@code jar}: a JDBC
   * connector reusing {@code kettleType}.
   */
  static Path jdbc( Path plugins, String id, String kettleType, String driverClass, String urlTemplate,
                    String urlPrefix, Path jar ) throws Exception {
    Path folder = Files.createDirectories( plugins.resolve( "connector-" + id ).resolve( "connectors" ).resolve( id ) );
    Files.writeString( folder.resolve( "connector.json" ), """
      {
        "descriptorVersion": 1,
        "id": "%s",
        "name": "%s (test)",
        "description": "A test connector.",
        "category": "database",
        "kind": "jdbc",
        "jdbc": {
          "driverClass": "%s",
          "urlTemplate": "%s",
          "urlPrefixes": ["%s"],
          "kettleType": "%s",
          "validationQuery": "SELECT 1"
        },
        "driver": { "source": "bundled" },
        "properties": [
          { "name": "host", "label": "Host", "type": "string", "group": "basic" },
          { "name": "port", "label": "Port", "type": "int", "group": "basic" },
          { "name": "database", "label": "Database", "type": "string", "required": true, "group": "basic" },
          { "name": "user", "label": "User", "type": "string", "group": "auth" },
          { "name": "password", "label": "Password", "type": "string", "secret": true, "group": "auth" }
        ],
        "capabilities": ["read", "write", "test"]
      }
      """.formatted( id, id, driverClass, urlTemplate, urlPrefix, kettleType ) );
    Path lib = Files.createDirectories( folder.resolve( "lib" ) );
    Files.copy( jar, lib.resolve( jar.getFileName() ) );
    return folder;
  }

  /**
   * A native connector {@code id} whose jar holds the test classes of {@code memkit} (CWBA-624e), so they load in the
   * connector's own class loader as a real connector's do.
   */
  public static Path nativeKit( Path plugins, String id ) throws Exception {
    Path folder = Files.createDirectories( plugins.resolve( "connector-" + id ).resolve( "connectors" ).resolve( id ) );
    Files.writeString( folder.resolve( "connector.json" ), """
      {
        "descriptorVersion": 1,
        "id": "%s",
        "name": "%s (test)",
        "description": "A native test connector.",
        "category": "database",
        "kind": "native",
        "native": { "factoryClass": "com.crosswalkdata.helix.connectors.kettle.memkit.MemoryConnector" },
        "properties": [
          { "name": "store", "label": "Store", "type": "string", "required": true },
          { "name": "token", "label": "Token", "type": "string", "secret": true, "group": "auth" }
        ],
        "capabilities": ["read", "write", "browse", "test"]
      }
      """.formatted( id, id ) );
    Path lib = Files.createDirectories( folder.resolve( "lib" ) );
    Path classes = Path.of( com.crosswalkdata.helix.connectors.kettle.memkit.MemoryConnector.class.getProtectionDomain()
      .getCodeSource().getLocation().toURI() );
    Path pkg = classes.resolve( "com/crosswalkdata/helix/connectors/kettle/memkit" );
    try ( java.util.jar.JarOutputStream jar = new java.util.jar.JarOutputStream(
      Files.newOutputStream( lib.resolve( "memkit.jar" ) ) ); java.util.stream.Stream<Path> files = Files.list( pkg ) ) {
      for ( Path f : files.toList() ) {
        jar.putNextEntry( new java.util.jar.JarEntry( classes.relativize( f ).toString().replace( '\\', '/' ) ) );
        jar.write( Files.readAllBytes( f ) );
        jar.closeEntry();
      }
    }
    return folder;
  }
}
