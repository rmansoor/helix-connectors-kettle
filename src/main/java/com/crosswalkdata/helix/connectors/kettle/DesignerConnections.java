package com.crosswalkdata.helix.connectors.kettle;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import org.json.simple.JSONObject;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.repository.IUser;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.repository.RepositoryMeta;
import org.pentaho.helix.plugins.connector.runtime.ConnectionResolver;

/**
 * In the PDI designer, connects connector-type connections to the Helix server whose repository the designer is
 * signed in to (CWBA-624c). Spoon calls this when it connects to a repository or disconnects from it.
 *
 * <p>The designer only lists and picks connections: the list is the repository's own, and the details of a
 * connection of a connector's type come from the server when a transformation opens it, as the signed-in user (see
 * {@link ServerConnections}). With no repository, or a repository that isn't a Helix server's, nothing changes and
 * connections use their own settings. Inside the server the server's own resolver is used and this one never is.
 */
@ExtensionPoint( id = "HelixConnectorsRepositoryChanging", extensionPointId = "RepositoryChanging",
  description = "Helix connectors: connections by name from the server of the connected repository" )
public class DesignerConnections implements ExtensionPointInterface {

  /** The id of the Pentaho/Helix server repository type. */
  static final String SERVER_REPOSITORY = "PentahoEnterpriseRepository";
  /** The password Spoon's repository login uses for "signed in through the browser". */
  static final String SESSION_AUTH = "_SESSION_AUTH_";

  private static volatile ConnectionResolver current;

  /** The resolver of the connected server's repository, if the designer is connected to one. */
  public static Optional<ConnectionResolver> resolver() {
    return Optional.ofNullable( current );
  }

  static void use( ConnectionResolver resolver ) {
    current = resolver;
  }

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    current = null;
    if ( !( object instanceof Repository repository ) ) {
      return;
    }
    try {
      Optional<ServerConnections> server = forRepository( repository );
      server.ifPresent( s -> {
        current = s;
        if ( log != null ) {
          log.logBasic( "Helix connectors: connections of connector types are opened with their details from "
            + s.endpoint().getHost() );
        }
      } );
    } catch ( RuntimeException e ) {
      if ( log != null ) {
        log.logError( "Helix connectors: the repository's server can't supply connections: " + e.getMessage() );
      }
    }
  }

  /** A resolver for a Helix server's repository; empty for any other kind of repository. */
  static Optional<ServerConnections> forRepository( Repository repository ) {
    RepositoryMeta meta = repository.getRepositoryMeta();
    if ( meta == null || !SERVER_REPOSITORY.equals( meta.getId() ) ) {
      return Optional.empty();
    }
    JSONObject json = meta.toJSONObject();
    Object url = json == null ? null : json.get( "url" );
    if ( !( url instanceof String server ) || server.isBlank() ) {
      return Optional.empty();
    }
    return Optional.of( new ServerConnections( server,
      () -> basic( repository.getUserInfo() ),
      () -> browserSession( repository.getUserInfo(), server ) ) );
  }

  /** {@code Basic} for a user who signed in with a password, read at each call; empty for a browser sign-in. */
  static Optional<String> basic( IUser user ) {
    if ( user == null || user.getLogin() == null || user.getPassword() == null
      || user.getPassword().isEmpty() || SESSION_AUTH.equals( user.getPassword() ) ) {
      return Optional.empty();
    }
    String password = Encr.decryptPasswordOptionallyEncrypted( user.getPassword() );
    String pair = user.getLogin() + ":" + password;
    return Optional.of( "Basic " + Base64.getEncoder().encodeToString( pair.getBytes( StandardCharsets.UTF_8 ) ) );
  }

  /**
   * The browser sign-in's session cookie, from Spoon's session manager (in Kettle's UI, so looked up by name: Pan,
   * Kitchen and Carte don't have it).
   */
  static Optional<String> browserSession( IUser user, String server ) {
    if ( user != null && user.getPassword() != null && !user.getPassword().isEmpty()
      && !SESSION_AUTH.equals( user.getPassword() ) ) {
      return Optional.empty();
    }
    try {
      Class<?> managerType = Class.forName( "org.pentaho.di.ui.spoon.session.SpoonSessionManager", true,
        Repository.class.getClassLoader() );
      Object manager = managerType.getMethod( "getInstance" ).invoke( null );
      Object context = managerType.getMethod( "getAuthenticationContext", String.class ).invoke( manager, server );
      if ( context == null ) {
        return Optional.empty();
      }
      Method authenticated = context.getClass().getMethod( "isAuthenticated" );
      Object id = context.getClass().getMethod( "getJSessionId" ).invoke( context );
      if ( Boolean.TRUE.equals( authenticated.invoke( context ) ) && id instanceof String s && !s.isBlank() ) {
        return Optional.of( "JSESSIONID=" + s );
      }
    } catch ( ReflectiveOperationException | LinkageError | RuntimeException e ) {
      // not in Spoon, or another Spoon: no browser sign-in to use
    }
    return Optional.empty();
  }
}
