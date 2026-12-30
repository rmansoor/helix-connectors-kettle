package com.crosswalkdata.helix.connectors.kettle.steps;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.row.RowDataUtil;
import org.pentaho.di.core.row.RowMeta;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStep;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaInterface;
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.ReadRequest;
import org.pentaho.helix.connector.spi.TableRef;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver.Access;

/** Runs "Connector input": one read of the table, its rows passed on as they come. */
public class ConnectorInput extends BaseStep implements StepInterface {

  public ConnectorInput( StepMeta stepMeta, StepDataInterface data, int copy, TransMeta transMeta, Trans trans ) {
    super( stepMeta, data, copy, transMeta, trans );
  }

  @Override
  public boolean processRow( StepMetaInterface smi, StepDataInterface sdi ) throws KettleException {
    ConnectorInputMeta meta = (ConnectorInputMeta) smi;
    ConnectorStepData data = (ConnectorStepData) sdi;
    try {
      if ( first ) {
        first = false;
        TableRef table = KettleValues.table( environmentSubstitute( meta.getNamespace() ),
          environmentSubstitute( meta.getTable() ) );
        long limit = Const.toLong( environmentSubstitute( meta.getLimit() ), 0L );
        String name = environmentSubstitute( meta.getConnection() );
        if ( DatabaseConnections.isDatabase( getTransMeta(), name ) ) {
          throw new ConnectorException( ConnectorException.Reason.CONFIG, DatabaseConnections.message( name, false ) );
        }
        try {
          data.open = NativeConnections.open( this, name, Access.READ );
        } catch ( ConnectorException e ) {
          throw DatabaseConnections.explain( e, getTransMeta(), name, false );
        }
        // A data service scan's push-down (CWDI-511) adds its filters and may lower the limit, for this run only.
        long own = Math.max( 0, limit );
        long scan = meta.scanLimit();
        long most = own == 0 ? scan : scan == 0 ? own : Math.min( own, scan );
        data.rows = data.open.call( s -> s.read( table, new ReadRequest( meta.getColumns(), meta.scanFilters(),
          most ) ) );
        data.schema = data.rows.schema();
        data.outputRowMeta = new RowMeta();
        for ( Column c : data.schema.columns() ) {
          data.outputRowMeta.addValueMeta( KettleValues.field( c, getStepname() ) );
        }
      }
      Object[] in = data.open.call( s -> data.rows.next() );
      if ( in == null ) {
        setOutputDone();
        return false;
      }
      Object[] out = RowDataUtil.allocateRowData( data.outputRowMeta.size() );
      for ( int i = 0; i < in.length && i < data.schema.columns().size(); i++ ) {
        out[ i ] = KettleValues.toKettle( data.schema.columns().get( i ).type(), in[ i ] );
      }
      putRow( data.outputRowMeta, out );
      incrementLinesInput();
      return !isStopped();
    } catch ( ConnectorException e ) {
      throw new KettleException( "The connection " + meta.getConnection() + " can't be read: " + e.getMessage() );
    }
  }

  @Override
  public void stopRunning( StepMetaInterface smi, StepDataInterface sdi ) throws KettleException {
    ConnectorStepData data = (ConnectorStepData) sdi;
    if ( data.rows != null ) {
      data.rows.cancel();
    }
    super.stopRunning( smi, sdi );
  }

  @Override
  public void dispose( StepMetaInterface smi, StepDataInterface sdi ) {
    ConnectorStepData data = (ConnectorStepData) sdi;
    try {
      if ( data.rows != null ) {
        NativeConnections.Open o = data.open;
        o.call( s -> {
          data.rows.close();
          return null;
        } );
      }
    } catch ( RuntimeException e ) {
      logError( "The connection's rows couldn't be closed: " + e.getMessage() );
    } finally {
      if ( data.open != null ) {
        try {
          data.open.close();
        } catch ( RuntimeException e ) {
          logError( "The connection couldn't be closed: " + e.getMessage() );
        }
      }
      data.rows = null;
      data.open = null;
    }
    super.dispose( smi, sdi );
  }
}
