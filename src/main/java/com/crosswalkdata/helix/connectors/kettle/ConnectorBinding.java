package com.crosswalkdata.helix.connectors.kettle;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.pentaho.helix.plugins.connector.ConnectorDescriptor;

/**
 * One JDBC connector as Kettle sees it (CWBA-624): its Kettle type id, which is also the platform's connection type
 * ({@code CONNECTOR_<ID>}), and what its descriptor says about the driver and the URL.
 */
public record ConnectorBinding( String typeId, ConnectorDescriptor descriptor ) {

  private static final Pattern PLACEHOLDER = Pattern.compile( "\\{([A-Za-z0-9_.-]+)}" );

  /** The Kettle and platform type id of a connector: {@code CONNECTOR_POSTGRESQL}. */
  public static String typeId( String connectorId ) {
    return "CONNECTOR_" + connectorId.toUpperCase( Locale.ROOT ).replace( '-', '_' );
  }

  public ConnectorBinding {
    Objects.requireNonNull( typeId, "typeId" );
    Objects.requireNonNull( descriptor, "descriptor" );
    if ( descriptor.jdbc() == null ) {
      throw new IllegalArgumentException( "the connector " + descriptor.id() + " isn't a JDBC connector" );
    }
  }

  public static ConnectorBinding of( ConnectorDescriptor d ) {
    return new ConnectorBinding( typeId( d.id() ), d );
  }

  public String connectorId() {
    return descriptor.id();
  }

  public String driverClass() {
    // CWBA-772: while the connector waits for its driver, Kettle loads the reference driver, which is here; opening the
    // connection then brings the connector's driver from the run's server
    return ConnectorTypes.waitingType( typeId ) ? ReferenceDriver.class.getName() : descriptor.jdbc().driverClass();
  }

  /** The Kettle type whose SQL this connector reuses, or {@code GENERIC}. */
  public String kettleType() {
    String t = descriptor.jdbc().kettleType();
    return t == null || t.isBlank() ? "GENERIC" : t.trim().toUpperCase( Locale.ROOT );
  }

  /** The type's name in Kettle's lists: the connector's name. */
  public String name() {
    return descriptor.name();
  }

  /**
   * The connector's URL from its template: {@code values} first (host, port, database and the connection's other
   * settings), then each property's default. A placeholder with neither stays empty.
   */
  public String url( Map<String, String> values ) {
    Matcher m = PLACEHOLDER.matcher( descriptor.jdbc().urlTemplate() );
    StringBuilder out = new StringBuilder();
    while ( m.find() ) {
      String name = m.group( 1 );
      String v = values.get( name );
      if ( v == null || v.isEmpty() ) {
        v = descriptor.property( name ).map( ConnectorDescriptor.Property::defaultValue ).map( String::valueOf ).orElse( "" );
      }
      m.appendReplacement( out, Matcher.quoteReplacement( v ) );
    }
    m.appendTail( out );
    return out.toString();
  }

  /** The names of the settings the URL template uses. */
  public Set<String> placeholders() {
    Set<String> names = new LinkedHashSet<>();
    Matcher m = PLACEHOLDER.matcher( descriptor.jdbc().urlTemplate() );
    while ( m.find() ) {
      names.add( m.group( 1 ) );
    }
    return names;
  }

  /** Whether the driver may be given {@code url}: it starts with one of the connector's URL prefixes. */
  public boolean accepts( String url ) {
    return descriptor.jdbc().accepts( url );
  }
}
