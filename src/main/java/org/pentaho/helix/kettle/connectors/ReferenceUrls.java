package org.pentaho.helix.kettle.connectors;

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
 */
public final class ReferenceUrls {

  public static final String PREFIX = "jdbc:helix-connection:";

  private ReferenceUrls() {
  }

  /**
   * A connection reference: the Kettle type, the connection's name (may be empty), and its own URL with Kettle's
   * extra options (empty when the connection has no settings of its own).
   */
  public record Ref( String typeId, String name, String own ) {
  }

  public static String of( String typeId, String name, String own ) {
    return PREFIX + enc( typeId ) + "/" + enc( name == null ? "" : name ) + "/" + enc( own == null ? "" : own );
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
    return Optional.of( new Ref( dec( rest.substring( 0, a ) ), dec( rest.substring( a + 1, b ) ), own ) );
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
