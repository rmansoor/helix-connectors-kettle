package com.crosswalkdata.helix.connectors.kettle.steps;

import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.helix.connector.spi.ConnectorException;

/**
 * Connector input and Connector output are for native connectors (CWBA-730). A database connector's connection is a
 * Kettle database connection, read and written with Kettle's own database steps, which handle each database's SQL.
 */
final class DatabaseConnections {

  /** What to use instead, for writing. */
  static final String WRITE_HINT = "use Table output, Insert/Update or Synchronize after merge for database connections";
  /** What to use instead, for reading. */
  static final String READ_HINT = "use Table input for database connections";

  private DatabaseConnections() {
  }

  /** Whether {@code name} is one of the transformation's database connections. */
  static boolean isDatabase( TransMeta trans, String name ) {
    if ( trans == null || name == null || name.isBlank() ) {
      return false;
    }
    DatabaseMeta db = trans.findDatabase( name );
    return db != null;
  }

  /** The message for a database connection chosen in a connector step. */
  static String message( String name, boolean write ) {
    return "The connection " + name + " is a database connection, not a native connector's: "
      + ( write ? WRITE_HINT : READ_HINT );
  }

  /**
   * The step's connection failed to open: when it is a database connection, say what to use instead; otherwise add the
   * hint to the message, since the server answers "no such connection" for a database connection too.
   */
  static ConnectorException explain( ConnectorException e, TransMeta trans, String name, boolean write ) {
    if ( isDatabase( trans, name ) ) {
      return new ConnectorException( ConnectorException.Reason.CONFIG, message( name, write ) );
    }
    if ( e.reason() == ConnectorException.Reason.AUTH && e.getMessage() != null
      && e.getMessage().startsWith( "There is no connector connection named" ) ) {
      return new ConnectorException( e.reason(), e.getMessage() + " (" + ( write ? WRITE_HINT : READ_HINT ) + ")" );
    }
    return e;
  }
}
