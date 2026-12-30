package com.crosswalkdata.helix.connectors.kettle.ui;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.pentaho.di.core.row.RowMeta;
import org.pentaho.di.core.row.value.ValueMetaString;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.ui.core.dialog.PreviewRowsDialog;
import com.crosswalkdata.helix.connectors.kettle.ConnectorCatalog;
import com.crosswalkdata.helix.connectors.kettle.steps.ConnectorInputMeta;

/**
 * The designer's dialog for "Connector input" (CWBA-757): the connection (shared with you for reading), the table from
 * its browse, the columns (all when none are named), a row limit, and a preview of the first rows from the server.
 */
public class ConnectorInputDialog extends ConnectorStepDialog {

  static final int PREVIEW_ROWS = 100;

  private final ConnectorInputMeta input;
  private Text wColumns;
  private Text wLimit;

  public ConnectorInputDialog( Shell parent, Object in, TransMeta transMeta, String stepname ) {
    super( parent, in, transMeta, stepname );
    this.input = (ConnectorInputMeta) in;
  }

  ConnectorInputDialog( Shell parent, Object in, TransMeta transMeta, String stepname,
         java.util.function.Supplier<java.util.Optional<ConnectorCatalog>> catalog ) {
    super( parent, in, transMeta, stepname, catalog );
    this.input = (ConnectorInputMeta) in;
  }

  @Override
  protected boolean writes() {
    return false;
  }

  @Override
  public String open() {
    openShell( "Connector input" );
    var last = tableLine( connectionLine( stepNameLine() ) );
    Label wlColumns = label( "Columns (all when empty)", last );
    Button wGetColumns = button( "Get columns...", e -> pickColumns( "Columns to read", split( wColumns.getText() ) )
      .ifPresent( c -> wColumns.setText( String.join( ", ", c ) ) ) );
    wColumns = new Text( shell, SWT.SINGLE | SWT.LEFT | SWT.BORDER );
    props.setLook( wColumns );
    wColumns.addModifyListener( e -> input.setChanged() );
    place( wlColumns, wColumns, wGetColumns, last );
    Label wlLimit = label( "Row limit (0 or empty: all)", wColumns );
    wLimit = new Text( shell, SWT.SINGLE | SWT.LEFT | SWT.BORDER );
    props.setLook( wLimit );
    wLimit.addModifyListener( e -> input.setChanged() );
    place( wlLimit, wLimit, null, wColumns );
    wPreview = new Button( shell, SWT.PUSH );
    wPreview.setText( "Preview" );
    wPreview.addListener( SWT.Selection, e -> preview() );
    buttons( wLimit, wPreview );
    getData();
    return loop();
  }

  private void getData() {
    wConnection.setText( nz( input.getConnection() ) );
    wTable.setText( nz( input.getTable() ) );
    wNamespace.setText( nz( input.getNamespace() ) );
    wColumns.setText( String.join( ", ", input.getColumns() ) );
    wLimit.setText( nz( input.getLimit() ) );
    wStepname.selectAll();
    wStepname.setFocus();
  }

  @Override
  protected void save() {
    input.setConnection( wConnection.getText().trim() );
    input.setTable( wTable.getText().trim() );
    input.setNamespace( wNamespace.getText().trim() );
    input.setColumns( split( wColumns.getText() ) );
    input.setLimit( wLimit.getText().trim() );
    input.setChanged();
  }

  private void preview() {
    String name = transMeta.environmentSubstitute( wConnection.getText() );
    if ( catalog.isEmpty() || name == null || name.isBlank() || wTable.getText().isBlank() ) {
      info( "Choose a table", "Choose the connection and the table first (the preview comes from the Helix server)." );
      return;
    }
    int limit = PREVIEW_ROWS;
    try {
      int l = Integer.parseInt( transMeta.environmentSubstitute( wLimit.getText() ).trim() );
      if ( l > 0 && l < limit ) {
        limit = l;
      }
    } catch ( RuntimeException e ) {
      // no limit: the first rows
    }
    List<ConnectorCatalog.Preview> got = new ArrayList<>();
    int n = limit;
    run( "The preview can't be read", () -> got.add( catalog.get().preview( name, currentTable(),
      split( transMeta.environmentSubstitute( wColumns.getText() ) ), n ) ) );
    if ( got.isEmpty() ) {
      return;
    }
    ConnectorCatalog.Preview p = got.get( 0 );
    RowMeta meta = new RowMeta();
    p.columns().forEach( c -> meta.addValueMeta( new ValueMetaString( c ) ) );
    List<Object[]> rows = new ArrayList<>();
    for ( List<Object> r : p.rows() ) {
      Object[] row = new Object[ meta.size() ];
      for ( int i = 0; i < row.length && i < r.size(); i++ ) {
        row[ i ] = r.get( i ) == null ? null : r.get( i ).toString();
      }
      rows.add( row );
    }
    new PreviewRowsDialog( shell, transMeta, SWT.NONE, wStepname.getText(), meta, rows ).open();
  }

  static String nz( String s ) {
    return s == null ? "" : s;
  }
}
