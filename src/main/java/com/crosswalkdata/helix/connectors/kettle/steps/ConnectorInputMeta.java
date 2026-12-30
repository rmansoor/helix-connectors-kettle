package com.crosswalkdata.helix.connectors.kettle.steps;

import com.crosswalkdata.helix.connectors.kettle.ConnectorPushDown;
import java.util.ArrayList;
import java.util.List;
import org.pentaho.di.core.CheckResult;
import org.pentaho.di.core.CheckResultInterface;
import org.pentaho.di.core.annotations.Step;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleStepException;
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
import org.pentaho.helix.connector.spi.Column;
import org.pentaho.helix.connector.spi.ConnectorException;
import org.pentaho.helix.connector.spi.TableSchema;
import com.crosswalkdata.helix.connectors.kettle.NativeConnections;
import org.pentaho.helix.plugins.connector.runtime.NativeConnectionResolver.Access;
import org.pentaho.metastore.api.IMetaStore;
import org.w3c.dom.Node;

/**
 * "Connector input" (CWBA-624e): reads a table of a native connector connection, by the connection's name. The
 * transformation keeps the name, the table, the columns and a row limit; never a setting or a secret of the
 * connection.
 */
@Step( id = ConnectorInputMeta.ID, name = "Connector input", categoryDescription = "Input",
  description = "Reads a table through a Helix connector connection", image = "helix-connector-input.svg" )
public class ConnectorInputMeta extends BaseStepMeta implements StepMetaInterface {

  public static final String ID = "HelixConnectorInput";

  private String connection;
  private String namespace;
  private String table;
  /** The columns to read, in order; all when empty. */
  private List<String> columns = new ArrayList<>();
  /** At most this many rows (variables allowed); 0 or blank for all. */
  private String limit;
  /** A data service scan's filters and limit for this run only (CWDI-511): not saved, not in the XML. */
  private transient List<org.pentaho.helix.connector.spi.Filter> scanFilters = List.of();
  private transient long scanLimit;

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

  public List<String> getColumns() {
    return columns;
  }

  public void setColumns( List<String> columns ) {
    this.columns = columns == null ? new ArrayList<>() : new ArrayList<>( columns );
  }

  /**
   * Hands this read a Helix Data Services scan's push-down (CWDI-511): the scan's worker calls it on its own copy of
   * the transformation before the run, by name, since it can't link this plugin. Fewer columns replace the step's
   * column list; the filters and the limit apply to this run only and are never saved.
   *
   * @param json  the scan's push-down for this step
   * @param space the transformation, for the connection's name
   * @return each part not handed over, without its values; empty when every filter will be applied by the read
   */
  public List<String> applyPushDown( String json, VariableSpace space ) {
    TableSchema schema = describe( space );
    ConnectorPushDown.Result r = ConnectorPushDown.of( json, schema, columns );
    if ( r.columns() != null ) {
      columns = new ArrayList<>( r.columns() );
    }
    scanFilters = List.copyOf( r.filters() );
    scanLimit = r.limit();
    return r.leftOut();
  }

  /** The scan's filters for this run (CWDI-511); empty outside a data service scan. */
  List<org.pentaho.helix.connector.spi.Filter> scanFilters() {
    return scanFilters;
  }

  /** The scan's row limit for this run, or 0. */
  long scanLimit() {
    return scanLimit;
  }

  public String getLimit() {
    return limit;
  }

  public void setLimit( String limit ) {
    this.limit = limit;
  }

  @Override
  public void setDefault() {
    connection = null;
    namespace = null;
    table = null;
    columns = new ArrayList<>();
    limit = "0";
  }

  @Override
  public Object clone() {
    ConnectorInputMeta m = (ConnectorInputMeta) super.clone();
    m.columns = new ArrayList<>( columns );
    return m;
  }

  @Override
  public String getXML() throws KettleException {
    StringBuilder x = new StringBuilder();
    x.append( XMLHandler.addTagValue( "connector_connection", connection ) );
    x.append( XMLHandler.addTagValue( "namespace", namespace ) );
    x.append( XMLHandler.addTagValue( "table", table ) );
    x.append( XMLHandler.addTagValue( "limit", limit ) );
    x.append( "<columns>" );
    for ( String c : columns ) {
      x.append( XMLHandler.addTagValue( "column", c ) );
    }
    x.append( "</columns>" );
    return x.toString();
  }

  @Override
  public void loadXML( Node step, List<DatabaseMeta> databases, IMetaStore metaStore ) throws KettleXMLException {
    connection = KettleValues.connectionTag( step );
    namespace = XMLHandler.getTagValue( step, "namespace" );
    table = XMLHandler.getTagValue( step, "table" );
    limit = XMLHandler.getTagValue( step, "limit" );
    columns = new ArrayList<>();
    Node cols = XMLHandler.getSubNode( step, "columns" );
    if ( cols != null ) {
      for ( Node c : XMLHandler.getNodes( cols, "column" ) ) {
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
    limit = rep.getStepAttributeString( step, "limit" );
    columns = new ArrayList<>();
    int n = rep.countNrStepAttributes( step, "column" );
    for ( int i = 0; i < n; i++ ) {
      columns.add( rep.getStepAttributeString( step, i, "column" ) );
    }
  }

  @Override
  public void saveRep( Repository rep, IMetaStore metaStore, ObjectId trans, ObjectId step ) throws KettleException {
    rep.saveStepAttribute( trans, step, "connector_connection", connection );
    rep.saveStepAttribute( trans, step, "namespace", namespace );
    rep.saveStepAttribute( trans, step, "table", table );
    rep.saveStepAttribute( trans, step, "limit", limit );
    for ( int i = 0; i < columns.size(); i++ ) {
      rep.saveStepAttribute( trans, step, i, "column", columns.get( i ) );
    }
  }

  /** The table's columns, as the connection's connector describes them; opens the connection. */
  TableSchema describe( VariableSpace space ) {
    try ( NativeConnections.Open open = NativeConnections.open( space, space.environmentSubstitute( connection ),
      Access.READ ) ) {
      TableSchema all = open.call( s -> s.describe( KettleValues.table( space.environmentSubstitute( namespace ),
        space.environmentSubstitute( table ) ) ) );
      return all.project( columns );
    }
  }

  @Override
  public void getFields( Bowl bowl, RowMetaInterface row, String origin, RowMetaInterface[] info, StepMeta nextStep,
                         VariableSpace space, Repository repository, IMetaStore metaStore ) throws KettleStepException {
    row.clear();
    TableSchema schema;
    try {
      schema = describe( space );
    } catch ( ConnectorException e ) {
      throw new KettleStepException( "The table of the connection " + connection + " can't be described: "
        + e.getMessage() );
    }
    for ( Column c : schema.columns() ) {
      row.addValueMeta( KettleValues.field( c, origin ) );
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
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, DatabaseConnections.message( connection, false ),
        stepMeta ) );
    }
    if ( table == null || table.isBlank() ) {
      remarks.add( new CheckResult( CheckResultInterface.TYPE_RESULT_ERROR, "Choose a table", stepMeta ) );
    }
  }

  /**
   * The designer's dialog (CWBA-757), in helix-connectors-kettle-ui: installed in the designer only, next to this
   * plugin's jar, so this plugin stays free of kettle-ui.
   */
  @Override
  public String getDialogClassName() {
    return "com.crosswalkdata.helix.connectors.kettle.ui.ConnectorInputDialog";
  }

  @Override
  public StepInterface getStep( StepMeta stepMeta, StepDataInterface data, int copy, TransMeta transMeta, Trans trans ) {
    return new ConnectorInput( stepMeta, data, copy, transMeta, trans );
  }

  @Override
  public StepDataInterface getStepData() {
    return new ConnectorStepData();
  }
}
