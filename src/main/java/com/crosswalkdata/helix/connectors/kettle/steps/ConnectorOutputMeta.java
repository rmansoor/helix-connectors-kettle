package com.crosswalkdata.helix.connectors.kettle.steps;

import java.util.ArrayList;
import java.util.List;
import org.pentaho.di.core.CheckResult;
import org.pentaho.di.core.CheckResultInterface;
import org.pentaho.di.core.annotations.Step;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleXMLException;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.repository.ObjectId;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStepMeta;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaInterface;
import org.pentaho.metastore.api.IMetaStore;
import org.w3c.dom.Node;

/**
 * "Connector output" (CWBA-624e): writes the incoming rows to a table of a native connector connection, by the
 * connection's name: appended, replacing the table's rows, or upserted on key columns, as the connector can. The rows
 * pass on unchanged. The transformation keeps the name, the table, the mode and the keys; never a setting or a secret.
 */
@Step( id = ConnectorOutputMeta.ID, name = "Connector output", categoryDescription = "Output",
  description = "Writes rows through a Helix connector connection", image = "helix-connector-output.svg" )
public class ConnectorOutputMeta extends BaseStepMeta implements StepMetaInterface {

  public static final String ID = "HelixConnectorOutput";

  private String connection;
  private String namespace;
  private String table;
  /** APPEND, REPLACE or UPSERT. */
  private String mode;
  /** The key columns an UPSERT matches rows on. */
  private List<String> columns = new ArrayList<>();

  public String getConnection() {
    return connection;
  }

  public void setConnection( String connection ) {
    this.connection = connection;
  }

  public String getNamespace() {
    return namespace;
  }

  public void setNamespace( String namespace ) {
    this.namespace = namespace;
  }

  public String getTable() {
    return table;
  }

  public void setTable( String table ) {
    this.table = table;
  }

  public List<String> getKeys() {
    return columns;
  }

  public void setKeys( List<String> keys ) {
    this.columns = keys == null ? new ArrayList<>() : new ArrayList<>( keys );
  }

  public String getMode() {
    return mode;
  }

  public void setMode( String mode ) {
    this.mode = mode;
  }

  @Override
  public void setDefault() {
    connection = null;
    namespace = null;
    table = null;
    columns = new ArrayList<>();
    mode = "APPEND";
  }

  @Override
  public Object clone() {
    ConnectorOutputMeta m = (ConnectorOutputMeta) super.clone();
    m.columns = new ArrayList<>( columns );
    return m;
  }

  @Override
  public String getXML() throws KettleException {
    StringBuilder x = new StringBuilder();
    x.append( XMLHandler.addTagValue( "connector_connection", connection ) );
    x.append( XMLHandler.addTagValue( "namespace", namespace ) );
    x.append( XMLHandler.addTagValue( "table", table ) );
    x.append( XMLHandler.addTagValue( "mode", mode ) );
    x.append( "<keys>" );
    for ( String c : columns ) {
      x.append( XMLHandler.addTagValue( "key", c ) );
    }
    x.append( "</keys>" );
    return x.toString();
  }

  @Override
  public void loadXML( Node step, List<DatabaseMeta> databases, IMetaStore metaStore ) throws KettleXMLException {
    connection = KettleValues.connectionTag( step );
    namespace = XMLHandler.getTagValue( step, "namespace" );
    table = XMLHandler.getTagValue( step, "table" );
    mode = XMLHandler.getTagValue( step, "mode" );
    columns = new ArrayList<>();
    Node cols = XMLHandler.getSubNode( step, "keys" );
    if ( cols != null ) {
      for ( Node c : XMLHandler.getNodes( cols, "key" ) ) {
        String v = XMLHandler.getNodeValue( c );
        if ( v != null && !v.isBlank() ) {
          columns.add( v );
        }
      }
    }
  }

  @Override
  public void readRep( Repository rep, IMetaStore metaStore, ObjectId step, List<DatabaseMeta> databases )
    throws KettleException {
    connection = rep.getStepAttributeString( step, "connector_connection" );
    if ( connection == null ) {
      // saved before CWBA-624f
      connection = rep.getStepAttributeString( step, "connection" );
    }
    namespace = rep.getStepAttributeString( step, "namespace" );
    table = rep.getStepAttributeString( step, "table" );
    mode = rep.getStepAttributeString( step, "mode" );
    columns = new ArrayList<>();
    int n = rep.countNrStepAttributes( step, "key" );
    for ( int i = 0; i < n; i++ ) {
      columns.add( rep.getStepAttributeString( step, i, "key" ) );
    }
  }

  @Override
  public void saveRep( Repository rep, IMetaStore metaStore, ObjectId trans, ObjectId step ) throws KettleException {
    rep.saveStepAttribute( trans, step, "connector_connection", connection );
    rep.saveStepAttribute( trans, step, "namespace", namespace );
    rep.saveStepAttribute( trans, step, "table", table );
    rep.saveStepAttribute( trans, step, "mode", mode );
    for ( int i = 0; i < columns.size(); i++ ) {
      rep.saveStepAttribute( trans, step, i, "key", columns.get( i ) );
    }
  }

  @Override
  public void check( List<CheckResultInterface> remarks, TransMeta transMeta, StepMeta stepMeta, RowMetaInterface prev,
                     String[] input, String[] output, RowMetaInterface info, VariableSpace space,
                     Repository repository, IMetaStore metaStore ) {
    if ( connection == null || connection.isBlank() ) {
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, "Choose a connector connection", stepMeta ) );
    }
    if ( DatabaseConnections.isDatabase( transMeta, connection ) ) {
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, DatabaseConnections.message( connection, true ),
        stepMeta ) );
    }
    if ( table == null || table.isBlank() ) {
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, "Choose a table", stepMeta ) );
    }
    if ( "UPSERT".equalsIgnoreCase( mode ) && columns.isEmpty() ) {
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, "Choose the key columns to upsert on",
        stepMeta ) );
    }
  }

  /**
   * The designer's dialog (CWBA-757), in helix-connectors-kettle-ui: installed in the designer only, next to this
   * plugin's jar, so this plugin stays free of kettle-ui.
   */
  @Override
  public String getDialogClassName() {
    return "com.crosswalkdata.helix.connectors.kettle.ui.ConnectorOutputDialog";
  }

  @Override
  public StepInterface getStep( StepMeta stepMeta, StepDataInterface data, int copy, TransMeta transMeta, Trans trans ) {
    return new ConnectorOutput( stepMeta, data, copy, transMeta, trans );
  }

  @Override
  public StepDataInterface getStepData() {
    return new ConnectorStepData();
  }
}
