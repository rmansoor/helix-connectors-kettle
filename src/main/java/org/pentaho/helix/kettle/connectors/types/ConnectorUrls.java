package org.pentaho.helix.kettle.connectors.types;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.helix.kettle.connectors.ConnectorBinding;
import org.pentaho.helix.kettle.connectors.ReferenceUrls;

/** The URL a connector type gives Kettle (CWBA-624), and what access it offers. */
public final class ConnectorUrls {

  /** Connector types connect natively (JDBC); ODBC and JNDI need no connector. */
  static final int[] ACCESS = { DatabaseMeta.TYPE_ACCESS_NATIVE };

  /** The attribute prefix of a connection's other connector settings: {@code HELIX_CONNECTOR.<property>}. */
  public static final String SETTING_PREFIX = "HELIX_CONNECTOR.";

  private ConnectorUrls() {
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
