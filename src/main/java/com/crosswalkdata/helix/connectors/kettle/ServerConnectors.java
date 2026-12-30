package com.crosswalkdata.helix.connectors.kettle;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.helix.plugins.pkg.InstalledFiles;

/**
 * The connectors a worker loads from its server's plugin folder (CWBA-799): the bundled Tray worker runs on the same
 * machine as the server and gets the server's installed connectors without a copy of its own.
 *
 * <p>Only {@code <system>/<plugin>/connectors/<id>/connector.json} and that connector's {@code lib/*.jar} are read,
 * never anything else under the server's folder: it holds the server's secrets and settings. A plugin the server turned
 * off or is removing (its marker files, CWBA-632) gives no connector. A connector loads only when its files match the
 * checksums its package installed ({@link InstalledFiles}); it is copied, checked, to the worker's own folder and
 * loaded from there, so a file changed after the check is never loaded. A connector that fails a check is logged and
 * left out.
 */
final class ServerConnectors {

  /**
   * The server folders whose plugins' connectors this worker loads, separated by the path separator: a Kettle variable
   * or system property, or the environment. The bundled worker gets the server's {@code pentaho-solutions/system}.
   */
  static final String FOLDERS = "HELIX_CONNECTOR_FOLDERS";
  /**
   * The plugin folder names to look at in those folders (CWDI-392), so a worker under its own account needn't be able to
   * list them: separated by commas, or {@code @<file>} with one name per line, read again at each check. Unset: every
   * plugin folder is listed, as before.
   */
  static final String PLUGINS = "HELIX_CONNECTOR_PLUGINS";
  /** How often, in seconds, those folders are checked for plugins installed, turned off or removed; 0: never. */
  static final String RESCAN_SECONDS = "HELIX_CONNECTOR_RESCAN_SECONDS";
  static final int DEFAULT_RESCAN_SECONDS = 30;

  /** The server's markers of a plugin that doesn't load: turned off, being removed, or skipped by Kettle (CWBA-632). */
  static final List<String> SKIP_MARKERS = List.of( ".helix-disabled", ".plugin-manager-delete", ".kettle-ignore" );

  private static final LogChannelInterface LOG = new LogChannel( "Helix connectors" );

  private ServerConnectors() {
  }

  /** A server plugin with connectors, as the folder listing shows it: whether it may load, and its connector folders. */
  record Seen( Path folder, boolean skipped, List<String> connectors ) { }

  /**
   * The plugins with a {@code connectors/} folder in the server folders, by plugin folder name, from directory listings
   * and marker files only: no file is read. A name found in two server folders keeps the first.
   */
  static Map<String, Seen> scan( List<Path> serverFolders ) {
    return scan( serverFolders, plugins( Const.NVL( System.getProperty( PLUGINS ), System.getenv( PLUGINS ) ) ) );
  }

  /**
   * The same, for only the named plugin folders when {@code names} isn't null (CWDI-392): the server folders themselves
   * are then never listed.
   */
  static Map<String, Seen> scan( List<Path> serverFolders, List<String> names ) {
    Map<String, Seen> out = new TreeMap<>();
    for ( Path base : serverFolders ) {
      if ( !Files.isDirectory( base ) ) {
        continue;
      }
      try {
        if ( names != null ) {
          for ( String name : names ) {
            look( base.resolve( name ), out );
          }
          continue;
        }
        try ( DirectoryStream<Path> s = Files.newDirectoryStream( base ) ) {
          for ( Path p : s ) {
            look( p, out );
          }
        }
      } catch ( IOException e ) {
        LOG.logError( "The server folder " + base + " couldn't be listed: " + e.getMessage() );
      }
    }
    return out;
  }

  private static void look( Path p, Map<String, Seen> out ) throws IOException {
    String name = p.getFileName().toString();
    Path connectors = p.resolve( ConnectorDescriptor.FOLDER );
    if ( name.startsWith( "." ) || out.containsKey( name ) || !Files.isDirectory( connectors, LinkOption.NOFOLLOW_LINKS ) ) {
      return;
    }
    boolean skipped = SKIP_MARKERS.stream().anyMatch( m -> Files.exists( p.resolve( m ), LinkOption.NOFOLLOW_LINKS ) );
    out.put( name, new Seen( p, skipped, skipped ? List.of() : folders( connectors ) ) );
  }

  /**
   * The plugin folder names from {@value #PLUGINS}; null when it isn't set, so every plugin folder is listed. A name
   * that isn't a plain folder name is logged and left out. A list file that can't be read gives no names.
   */
  static List<String> plugins( String value ) {
    if ( value == null || value.isBlank() ) {
      return null;
    }
    List<String> raw;
    String v = value.trim();
    if ( v.startsWith( "@" ) ) {
      try {
        raw = Files.readAllLines( Path.of( v.substring( 1 ) ), java.nio.charset.StandardCharsets.UTF_8 );
      } catch ( IOException | RuntimeException e ) {
        LOG.logError( "The connector plugin list " + v.substring( 1 ) + " couldn't be read: " + e.getMessage() );
        return List.of();
      }
    } else {
      raw = List.of( v.split( "," ) );
    }
    List<String> out = new ArrayList<>();
    for ( String r : raw ) {
      String name = r.trim();
      if ( name.isEmpty() || name.startsWith( "#" ) ) {
        continue;
      }
      if ( name.startsWith( "." ) || name.contains( "/" ) || name.contains( "\\" ) || name.contains( java.io.File.separator ) ) {
        LOG.logError( "\"" + name + "\" in " + PLUGINS + " isn't a plugin folder name; it is left out" );
        continue;
      }
      if ( !out.contains( name ) ) {
        out.add( name );
      }
    }
    return List.copyOf( out );
  }

  private static List<String> folders( Path connectors ) throws IOException {
    List<String> out = new ArrayList<>();
    try ( DirectoryStream<Path> s = Files.newDirectoryStream( connectors ) ) {
      for ( Path c : s ) {
        if ( Files.isDirectory( c, LinkOption.NOFOLLOW_LINKS ) ) {
          out.add( c.getFileName().toString() );
        }
      }
    }
    Collections.sort( out );
    return List.copyOf( out );
  }

  /**
   * Copies, checked, the connectors of one server plugin to {@code copies/<plugin>/}, which is then a plugin folder for
   * the connector registry. A turned-off plugin copies nothing.
   *
   * @return the plugin folder of the copies, or null when no connector of the plugin passed its checks
   */
  static Path copy( String plugin, Seen seen, Path copies ) throws IOException {
    if ( seen.skipped() ) {
      LOG.logBasic( "The connectors of server plugin " + plugin + " don't load: it is turned off or being removed" );
      return null;
    }
    Path target = copies.resolve( plugin );
    int copied = 0;
    for ( String id : seen.connectors() ) {
      try {
        InstalledFiles.copyConnector( seen.folder(), id, target );
        copied++;
      } catch ( InstalledFiles.Mismatch e ) {
        LOG.logError( "The connector " + id + " of server plugin " + plugin + " isn't loaded: " + e.getMessage() );
      } catch ( IOException e ) {
        LOG.logError( "The connector " + id + " of server plugin " + plugin + " couldn't be copied: "
          + e.getMessage() );
      }
    }
    return copied == 0 ? null : target;
  }

  /**
   * The worker's own folder for the copies: one per process under {@code root}, so two workers sharing a Kettle home
   * don't replace each other's loaded jars. Folders left by processes that have ended are deleted.
   */
  static Path copiesFolder( Path root ) throws IOException {
    Files.createDirectories( root );
    long self = ProcessHandle.current().pid();
    try ( DirectoryStream<Path> s = Files.newDirectoryStream( root ) ) {
      for ( Path p : s ) {
        String name = p.getFileName().toString();
        if ( name.matches( "\\d+" ) && Long.parseLong( name ) != self
          && ProcessHandle.of( Long.parseLong( name ) ).isEmpty() ) {
          deleteTree( p );
        }
      }
    } catch ( IOException | RuntimeException e ) {
      LOG.logBasic( "Old connector copies couldn't all be deleted: " + e.getMessage() );
    }
    Path mine = root.resolve( Long.toString( self ) );
    deleteTree( mine );
    return Files.createDirectories( mine );
  }

  static void deleteTree( Path p ) throws IOException {
    if ( !Files.exists( p, LinkOption.NOFOLLOW_LINKS ) ) {
      return;
    }
    if ( Files.isDirectory( p, LinkOption.NOFOLLOW_LINKS ) ) {
      try ( DirectoryStream<Path> s = Files.newDirectoryStream( p ) ) {
        for ( Path c : s ) {
          deleteTree( c );
        }
      }
    }
    Files.delete( p );
  }

  /** The server folders from {@value #FOLDERS}; empty when it isn't set. */
  static List<Path> configured( String value ) {
    List<Path> out = new ArrayList<>();
    if ( value == null || value.isBlank() ) {
      return out;
    }
    for ( String part : value.split( java.io.File.pathSeparator ) ) {
      if ( !part.isBlank() ) {
        out.add( Path.of( part.trim() ).toAbsolutePath().normalize() );
      }
    }
    return out;
  }

  /** The check interval from {@value #RESCAN_SECONDS}: the default when unset or not a number, never negative. */
  static int rescanSeconds( String value ) {
    if ( value == null || value.isBlank() ) {
      return DEFAULT_RESCAN_SECONDS;
    }
    try {
      return Math.max( 0, Integer.parseInt( value.trim() ) );
    } catch ( NumberFormatException e ) {
      LOG.logError( RESCAN_SECONDS + " isn't a number of seconds; " + DEFAULT_RESCAN_SECONDS + " is used" );
      return DEFAULT_RESCAN_SECONDS;
    }
  }
}
