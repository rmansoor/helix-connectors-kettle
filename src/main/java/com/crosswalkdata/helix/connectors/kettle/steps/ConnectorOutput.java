package com.crosswalkdata.helix.connectors.kettle.steps;

import java.util.List;
import java.util.Locale;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStep;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaInterface;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.TableRef;
import org.pentaho.helix.connector.spi.WriteMode;
import org.pentaho.helix.connector.spi.WriteRequest;
import org.pentaho.helix.connector.spi.WriteResult;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver.Access;

/** Runs "Connector output": one write of all the step's rows, which pass on unchanged. */
public class ConnectorOutput extends BaseStep implements StepInterface {

  public ConnectorOutput( StepMeta stepMeta, StepDataInterface data, int copy, TransMeta transMeta, Trans trans ) {
    super( stepMeta, data, copy, transMeta, trans );
  }

  @Override
  public boolean processRow( StepMetaInterface smi, StepDataInterface sdi ) throws KettleException {
    ConnectorOutputMeta meta = (ConnectorOutputMeta) smi;
    ConnectorStepData data = (ConnectorStepData) sdi;
    Object[] row = getRow();
    try {
      if ( row == null ) {
        if ( data.writer != null ) {
          WriteResult r = data.writer.finish();
          data.writer = null;
          logBasic( "Wrote " + r.rowsWritten() + " row(s) through the connection " + meta.getConnection() );
        } else {
          logBasic( "No rows came, so nothing was written through the connection " + meta.getConnection() );
        }
        setOutputDone();
        return false;
      }
      RowMetaInterface rowMeta = getInputRowMeta();
      if ( first ) {
        first = false;
        TableRef table = KettleValues.table( environmentSubstitute( meta.getNamespace() ),
          environmentSubstitute( meta.getTable() ) );
        WriteMode mode = mode( environmentSubstitute( meta.getMode() ) );
        WriteRequest request = mode == WriteMode.UPSERT
          ? new WriteRequest( mode, meta.getKeys().stream().map( this::environmentSubstitute ).toList() )
          : WriteRequest.of( mode );
        data.schema = KettleValues.schema( table, rowMeta );
        request.checkAgainst( data.schema );
        String name = environmentSubstitute( meta.getConnection() );
        if ( DatabaseConnections.isDatabase( getTransMeta(), name ) ) {
          throw new ConnectorException( ConnectorException.Reason.CONFIG, DatabaseConnections.message( name, true ) );
        }
        try {
          data.open = NativeConnections.open( this, name, Access.WRITE );
        } catch ( ConnectorException e ) {
          throw DatabaseConnections.explain( e, getTransMeta(), name, true );
        }
        data.writer = new ConnectorWriter( data.open, table, data.schema, request,
          "Connector output " + getStepname() + "." + getCopy() );
      }
      List<Column> cols = data.schema.columns();
      Object[] out = new Object[ cols.size() ];
      for ( int i = 0; i < out.length; i++ ) {
        out[ i ] = KettleValues.toPortable( rowMeta.getValueMeta( i ), cols.get( i ), row[ i ] );
      }
      data.writer.put( out );
      putRow( rowMeta, row );
      incrementLinesOutput();
      return true;
    } catch ( ConnectorException e ) {
      throw new KettleException( "The connection " + meta.getConnection() + " can't be written: " + e.getMessage() );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new KettleException( "Stopped while writing through the connection " + meta.getConnection() );
    }
  }

  static WriteMode mode( String s ) {
    if ( s == null || s.isBlank() ) {
      return WriteMode.APPEND;
    }
    try {
      return WriteMode.valueOf( s.trim().toUpperCase( Locale.ROOT ) );
    } catch ( IllegalArgumentException e ) {
      throw new ConnectorException( ConnectorException.Reason.CONFIG, "Write mode " + s
        + " isn't APPEND, REPLACE or UPSERT" );
    }
  }

  @Override
  public void dispose( StepMetaInterface smi, StepDataInterface sdi ) {
    ConnectorStepData data = (ConnectorStepData) sdi;
    try {
      if ( data.writer != null ) {
        // stopped or failed before the end: the connector's write is cancelled, never completed with part of the rows
        data.writer.cancel();
        data.writer.await();
      }
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    } finally {
      data.writer = null;
      if ( data.open != null ) {
        try {
          data.open.close();
        } catch ( RuntimeException e ) {
          logError( "The connection couldn't be closed: " + e.getMessage() );
        }
      }
      data.open = null;
    }
    super.dispose( smi, sdi );
  }
}
