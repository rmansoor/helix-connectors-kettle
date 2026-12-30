package com.crosswalkdata.helix.connectors.kettle;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The URL Kettle gets for every connection of a connector type (CWBA-624b):
 * {@code jdbc:helix-connection:<TYPE>/<name>/<own URL>}, each part URL-encoded so that Kettle's variable substitution
 * leaves it alone. Kettle may append the connection's extra options ({@code ?a=b}, {@code ;a=b}); they belong to the
 * own URL. {@link ReferenceDriver} opens it with that connector's driver, never another driver that accepts the same
 * URLs, and asks the host's resolver, when there is one, for the details of the connection by its name. The URL holds
 * no secret.
 *
 * <p>For runs on Tray and Carte workers (CWBA-624d) the type part is followed by {@code @${HELIX_RUN_ID}}: Kettle replaces
 * the variable with the run's id from the step's variables when it opens the connection, so the driver knows which run's
 * grant to use. The run id is not a secret. Where the variable isn't set (inside the server, in the designer), it stays
 * as it is and means "no run".
 */
public final class ReferenceUrls {

  public static final String PREFIX = "jdbc:helix-connection:";
  /** The run variable that names the run on a worker. */
  public static final String RUN_VARIABLE = "HELIX_RUN_ID";
  static final String RUN_PART = "@${" + RUN_VARIABLE + "}";

  private ReferenceUrls() {
  }

  /**
   * A connection reference: the Kettle type, the connection's name (may be empty), and its own URL with Kettle's
   * extra options (empty when the connection has no settings of its own).
   */
  public record Ref( String typeId, String name, String own, String run ) {
    public Ref( String typeId, String name, String own ) {
      this( typeId, name, own, "" );
    }
  }

  public static String of( String typeId, String name, String own ) {
    return PREFIX + enc( typeId ) + "/" + enc( name == null ? "" : name ) + "/" + enc( own == null ? "" : own );
  }

  /** The same, with the run's id taken from the step's variables when Kettle opens it. */
  public static String withRun( String typeId, String name, String own ) {
    return PREFIX + enc( typeId ) + RUN_PART + "/" + enc( name == null ? "" : name ) + "/" + enc( own == null ? "" : own );
  }

  public static boolean is( String url ) {
    return url != null && url.startsWith( PREFIX );
  }

  public static Optional<Ref> parse( String url ) {
    if ( !is( url ) ) {
      return Optional.empty();
    }
    String rest = url.substring( PREFIX.length() );
    int a = rest.indexOf( '/' );
    int b = a < 0 ? -1 : rest.indexOf( '/', a + 1 );
    if ( a <= 0 || b < 0 ) {
      return Optional.empty();
    }
    String encodedOwn = rest.substring( b + 1 );
    int extras = indexOfAny( encodedOwn, "?;&" );
    String own = dec( extras < 0 ? encodedOwn : encodedOwn.substring( 0, extras ) );
    if ( extras >= 0 && !own.isEmpty() ) {
      String suffix = encodedOwn.substring( extras );
      // Kettle starts the options with its own separator; the own URL may already have options of its own
      own = own + ( suffix.startsWith( "?" ) && own.contains( "?" ) ? "&" + suffix.substring( 1 ) : suffix );
    }
    String type = rest.substring( 0, a );
    String run = "";
    int at = type.indexOf( '@' );
    if ( at >= 0 ) {
      run = type.substring( at + 1 );
      type = type.substring( 0, at );
      // not substituted: no run
      if ( run.startsWith( "${" ) || !run.matches( "[A-Za-z0-9._:-]{1,128}" ) ) {
        run = "";
      }
    }
    return Optional.of( new Ref( dec( type ), dec( rest.substring( a + 1, b ) ), own, run ) );
  }

  private static int indexOfAny( String s, String chars ) {
    for ( int i = 0; i < s.length(); i++ ) {
      if ( chars.indexOf( s.charAt( i ) ) >= 0 ) {
        return i;
      }
    }
    return -1;
  }

  private static String enc( String s ) {
    return URLEncoder.encode( s, StandardCharsets.UTF_8 );
  }

  private static String dec( String s ) {
    return URLDecoder.decode( s, StandardCharsets.UTF_8 );
  }
}
