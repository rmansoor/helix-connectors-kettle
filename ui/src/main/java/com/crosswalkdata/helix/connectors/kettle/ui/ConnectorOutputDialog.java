package com.crosswalkdata.helix.connectors.kettle.ui;

import java.util.Locale;
import java.util.Set;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CCombo;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.helix.connector.spi.WriteMode;
import com.crosswalkdata.helix.connectors.kettle.ConnectorCatalog;
import com.crosswalkdata.helix.connectors.kettle.steps.ConnectorOutputMeta;

/**
 * The designer's dialog for "Connector output" (CWBA-757): the connection (shared with you for writing), the table,
 * the write mode the connector supports (APPEND, REPLACE, UPSERT) and, for UPSERT, the key columns.
 */
public class ConnectorOutputDialog extends ConnectorStepDialog {

  private final ConnectorOutputMeta output;
  private CCombo wMode;
  private Text wKeys;
  private Button wGetKeys;

  public ConnectorOutputDialog( Shell parent, Object in, TransMeta transMeta, String stepname ) {
    super( parent, in, transMeta, stepname );
    this.output = (ConnectorOutputMeta) in;
  }

  ConnectorOutputDialog( Shell parent, Object in, TransMeta transMeta, String stepname,
         java.util.function.Supplier<java.util.Optional<ConnectorCatalog>> catalog ) {
    super( parent, in, transMeta, stepname, catalog );
    this.output = (ConnectorOutputMeta) in;
  }

  @Override
  protected boolean writes() {
    return true;
  }

  @Override
  public String open() {
    openShell( "Connector output" );
    var last = tableLine( connectionLine( stepNameLine() ) );
    Label wlMode = label( "Write mode", last );
    wMode = new CCombo( shell, SWT.BORDER | SWT.READ_ONLY );
    props.setLook( wMode );
    wMode.setToolTipText( "APPEND adds the rows; REPLACE replaces the table's rows; UPSERT updates the rows whose key "
      + "columns match and adds the others. Only the modes the connection's connector supports are offered." );
    wMode.addListener( SWT.Selection, e -> {
      output.setChanged();
      keysEnabled();
    } );
    place( wlMode, wMode, null, last );
    Label wlKeys = label( "Key columns (UPSERT)", wMode );
    wGetKeys = button( "Get columns...", e -> pickColumns( "Key columns", split( wKeys.getText() ) )
      .ifPresent( c -> wKeys.setText( String.join( ", ", c ) ) ) );
    wKeys = new Text( shell, SWT.SINGLE | SWT.LEFT | SWT.BORDER );
    props.setLook( wKeys );
    wKeys.addModifyListener( e -> output.setChanged() );
    place( wlKeys, wKeys, wGetKeys, wMode );
    buttons( wKeys );
    getData();
    return loop();
  }

  @Override
  protected void connectionChanged() {
    if ( wMode != null ) {
      offerModes( wMode.getText() );
    }
  }

  /** The modes of the chosen connection's connector; every mode while it isn't known. */
  private void offerModes( String keep ) {
    Set<WriteMode> modes = connectorOfChoice().map( ConnectorCatalog::modes ).orElse( Set.of( WriteMode.values() ) );
    String[] items = modes.stream().map( Enum::name ).toArray( String[]::new );
    wMode.setItems( items );
    String want = keep == null || keep.isBlank() ? WriteMode.APPEND.name() : keep.trim().toUpperCase( Locale.ROOT );
    if ( modes.stream().anyMatch( m -> m.name().equals( want ) ) ) {
      wMode.setText( want );
    } else if ( items.length > 0 ) {
      wMode.setText( items[ 0 ] );
    }
    keysEnabled();
  }

  private void keysEnabled() {
    boolean upsert = WriteMode.UPSERT.name().equals( wMode.getText() );
    wKeys.setEnabled( upsert );
    wGetKeys.setEnabled( upsert );
  }

  private void getData() {
    wConnection.setText( ConnectorInputDialog.nz( output.getConnection() ) );
    wTable.setText( ConnectorInputDialog.nz( output.getTable() ) );
    wNamespace.setText( ConnectorInputDialog.nz( output.getNamespace() ) );
    offerModes( output.getMode() );
    wKeys.setText( String.join( ", ", output.getKeys() ) );
    keysEnabled();
    wStepname.selectAll();
    wStepname.setFocus();
  }

  @Override
  protected void loadConnections( boolean tell ) {
    super.loadConnections( tell );
    offerModes( wMode.getText() );
  }

  @Override
  protected void save() {
    output.setConnection( wConnection.getText().trim() );
    output.setTable( wTable.getText().trim() );
    output.setNamespace( wNamespace.getText().trim() );
    output.setMode( wMode.getText() );
    output.setKeys( WriteMode.UPSERT.name().equals( wMode.getText() ) ? split( wKeys.getText() ) : java.util.List.of() );
    output.setChanged();
  }
}
