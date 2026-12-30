package com.crosswalkdata.helix.connectors.kettle.steps;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.RowStream;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.TableSchema;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.spi.WriteResult;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;

/**
 * Turns the rows Kettle pushes into the stream a connector pulls: the connector's write runs on its own thread and
 * takes the rows from a bounded queue, so neither side holds more than a few thousand rows.
 */
final class ConnectorWriter {

  private static final Object[] END = new Object[ 0 ];
  static final int QUEUE = 2_000;

  private final BlockingQueue<Object[]> queue = new ArrayBlockingQueue<>( QUEUE );
  private final AtomicBoolean cancelled = new AtomicBoolean();
  private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
  private final AtomicReference<WriteResult> result = new AtomicReference<>();
  private final Thread thread;

  ConnectorWriter( NativeConnections.Open open, TableRef table, TableSchema schema, WriteRequest request,
                   String threadName ) {
    RowStream stream = new RowStream() {
      @Override
      public TableSchema schema() {
        return schema;
      }

      @Override
      public Object[] next() {
        try {
          while ( true ) {
            if ( cancelled.get() ) {
              throw new ConnectorException( ConnectorException.Reason.CANCELLED, "the transformation stopped" );
            }
            Object[] row = queue.poll( 200, TimeUnit.MILLISECONDS );
            if ( row == END ) {
              return null;
            }
            if ( row != null ) {
              return row;
            }
          }
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          throw new ConnectorException( ConnectorException.Reason.CANCELLED, "the transformation stopped" );
        }
      }

      @Override
      public void cancel() {
        cancelled.set( true );
      }

      @Override
      public void close() {
        // the rows are Kettle's
      }
    };
    thread = new Thread( () -> {
      try {
        result.set( open.call( s -> s.write( table, request, stream ) ) );
      } catch ( RuntimeException e ) {
        failure.set( e );
      } catch ( LinkageError e ) {
        failure.set( new ConnectorException( ConnectorException.Reason.OTHER, e.toString() ) );
      }
    }, threadName );
    thread.setDaemon( true );
    thread.start();
  }

  /** Hands one row to the connector; throws when its write has failed. */
  void put( Object[] row ) throws InterruptedException {
    while ( !queue.offer( row, 200, TimeUnit.MILLISECONDS ) ) {
      check();
      if ( !thread.isAlive() ) {
        throw new ConnectorException( ConnectorException.Reason.OTHER, "the connector stopped taking rows" );
      }
    }
    check();
  }

  /** No more rows: waits for the connector to finish its write. */
  WriteResult finish() throws InterruptedException {
    while ( thread.isAlive() && !queue.offer( END, 200, TimeUnit.MILLISECONDS ) ) {
      check();
    }
    thread.join();
    check();
    WriteResult r = result.get();
    if ( r == null ) {
      throw new ConnectorException( ConnectorException.Reason.OTHER, "the connector ended its write without rows written" );
    }
    return r;
  }

  void cancel() {
    cancelled.set( true );
    thread.interrupt();
  }

  void await() throws InterruptedException {
    thread.join( 60_000 );
  }

  private void check() {
    RuntimeException e = failure.get();
    if ( e != null ) {
      throw e instanceof ConnectorException ce ? ce
        : new ConnectorException( ConnectorException.Reason.OTHER, String.valueOf( e.getMessage() ) );
    }
  }
}
