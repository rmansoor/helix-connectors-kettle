package com.crosswalkdata.helix.connectors.kettle.types;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;
import org.pentaho.di.core.database.DatabaseMeta;
import com.crosswalkdata.helix.connectors.kettle.ConnectorBinding;
import com.crosswalkdata.helix.connectors.kettle.ReferenceUrls;

/** The URL a connector type gives Kettle (CWBA-624), and what access it offers. */
public final class ConnectorUrls {

  /** Connector types connect natively (JDBC); ODBC and JNDI need no connector. */
  static final int[] ACCESS = { DatabaseMeta.TYPE_ACCESS_NATIVE };

  /** The attribute prefix of a connection's other connector settings: {@code HELIX_CONNECTOR.<property>}. */
  public static final String SETTING_PREFIX = "HELIX_CONNECTOR.";

  /** Settings Kettle keeps in its own fields, or that are secrets: never passed as options. */
  static final Set<String> FIELDS = Set.of( "host", "port", "database", "user", "password" );

  private ConnectorUrls() {
  }

  /**
   * The connection's options for the driver: Kettle's own ({@code EXTRA_OPTION_<type>.<name>}) plus each of the
   * connector's settings the URL template doesn't use, so that they always reach the driver, as on the server (where
   * {@code ConnectorDialect.connectionProperties} does the same). A setting's value comes from the attribute
   * {@code HELIX_CONNECTOR.<name>}, else from {@code <name>} (how the server saves it), else from the connector's default.
   * An option the connection sets itself wins. Secrets are left out: without a server they have nowhere safe to come from.
   * Kettle passes the options to the driver as connection properties ({@code DatabaseMeta.getConnectionProperties}).
   */
  public static Map<String, String> extraOptions( ConnectorBinding b, String pluginId, Map<String, String> own,
                                                  Properties attributes ) {
    Map<String, String> out = new HashMap<>( own == null ? Map.of() : own );
    if ( b == null || pluginId == null ) {
      return out;
    }
    Set<String> inUrl = b.placeholders();
    for ( ConnectorDescriptor.Property p : b.descriptor().properties() ) {
      if ( p.secret() || FIELDS.contains( p.name() ) || inUrl.contains( p.name() ) ) {
        continue;
      }
      String key = pluginId + "." + p.name();
      if ( out.containsKey( key ) ) {
        continue;
      }
      String v = setting( attributes, p.name() );
      if ( v == null && p.defaultValue() != null ) {
        v = String.valueOf( p.defaultValue() );
      }
      if ( v != null && !v.isEmpty() ) {
        out.put( key, v );
      }
    }
    return out;
  }

  private static String setting( Properties attributes, String name ) {
    if ( attributes == null ) {
      return null;
    }
    String v = attributes.getProperty( SETTING_PREFIX + name );
    if ( v == null || v.isEmpty() ) {
      v = attributes.getProperty( name );
    }
    return v == null || v.isEmpty() ? null : v;
  }

  /**
   * Kettle's own URL for the type when the connector's driver accepts it; otherwise the connector's URL template,
   * filled from the host, port, database and the connection's other settings. A URL the driver doesn't accept is
   * refused: the driver is only ever given URLs with one of the connector's prefixes. Several of Kettle's types
   * declare no checked exception on getURL, so the refusal is an {@link IllegalStateException}; Kettle reports it
   * as the connection's error.
   */
  static String url( ConnectorBinding b, String name, String kettles, String host, String port, String database,
                     Properties attributes ) {
    if ( b == null ) {
      throw new IllegalStateException( "This connection's connector type isn't bound to a connector" );
    }
    // CWBA-624b: always through the reference driver, so the connection opens with this connector's driver and, with
    // a host's resolver, with the details the host has for it
    String own = "";
    if ( hasSettings( host, database, attributes ) ) {
      try {
        own = ownUrl( b, kettles, host, port, database, attributes );
      } catch ( IllegalStateException e ) {
        own = "";
      }
    }
    return ReferenceUrls.withRun( b.typeId(), name, own );
  }

  private static boolean hasSettings( String host, String database, Properties attributes ) {
    if ( host != null && !host.isEmpty() || database != null && !database.isEmpty() ) {
      return true;
    }
    return attributes != null && attributes.stringPropertyNames().stream()
      .anyMatch( k -> k.startsWith( SETTING_PREFIX ) && !attributes.getProperty( k ).isEmpty() );
  }

  private static String ownUrl( ConnectorBinding b, String kettles, String host, String port, String database,
                                Properties attributes ) {
    if ( b == null ) {
      throw new IllegalStateException( "This connection's connector type isn't bound to a connector" );
    }
    if ( kettles != null && b.accepts( kettles ) ) {
      return kettles;
    }
    Map<String, String> values = new HashMap<>();
    if ( attributes != null ) {
      for ( String k : attributes.stringPropertyNames() ) {
        if ( k.startsWith( SETTING_PREFIX ) ) {
          values.put( k.substring( SETTING_PREFIX.length() ), attributes.getProperty( k ) );
        }
      }
    }
    put( values, "host", host );
    put( values, "port", port );
    put( values, "database", database );
    String url = b.url( values );
    if ( !b.accepts( url ) ) {
      throw new IllegalStateException( "The connector " + b.connectorId() + " doesn't accept the URL it was given" );
    }
    return url;
  }

  /** Whether the connection uses Kettle's own URL for its type (the connector's driver accepts it). */
  public static boolean isKettles( ConnectorBinding b, String kettles ) {
    return b != null && kettles != null && b.accepts( kettles );
  }

  /** How Kettle's own type builds the URL; some of them may throw. */
  @FunctionalInterface
  interface KettleUrl {
    String get() throws Exception;
  }

  /** Kettle's own URL for the type, or null when it can't make one from these settings. */
  static String kettles( KettleUrl url ) {
    try {
      return url.get();
    } catch ( Exception e ) {
      return null;
    }
  }

  private static void put( Map<String, String> values, String name, String v ) {
    if ( v != null && !v.isEmpty() ) {
      values.put( name, v );
    }
  }
}
